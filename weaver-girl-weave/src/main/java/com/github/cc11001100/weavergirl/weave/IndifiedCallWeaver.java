package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Observes {@code invokedynamic} call sites — the invisible method calls of modern Java.
 *
 * <p>Since Java 7 the JVM dispatches a lambda body, a string concatenation (Java 9's {@code
 * StringConcatFactory}), a record's {@code hashCode}/{@code equals}/{@code toString}, and a
 * pattern-matching switch through an {@code invokedynamic} instruction. There is no {@code
 * invokevirtual}/{@code invokestatic} to hook: the call is a bootstrap-method lookup plus a
 * call-site. A bytecode-level {@code invokedynamic} hook is the only way to see it.
 *
 * <p>The hook fires <em>after</em> the call site linked and the result is on the stack. It reports
 * the call site's identity: the bootstrap owner and name (a lambda's {@code LambdaMetafactory}, a
 * string concat's {@code StringConcatFactory}…), and the site's own name and descriptor.
 *
 * <p>An optional second hook reports each bootstrap argument. For a lambda that is the missing
 * piece: the bootstrap is always {@code LambdaMetafactory}, and the <em>implementation method</em>
 * the lambda body dispatches to is one of the arguments (a {@code Handle}), so this is the only
 * place its identity is visible. Arguments are reported as a kind ({@code H} handle, {@code T}
 * type, {@code S} string, {@code N} number), an owner, a name and a descriptor.
 *
 * <p>The result of a value-returning site is parked past the method's parameters while the report
 * runs, then restored, so the site's result reaches the caller unchanged.
 *
 * @since 1.0.0
 */
public final class IndifiedCallWeaver {

  /**
   * One method whose {@code invokedynamic} sites are reported.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param bootstrapHook the hook called after the call site linked, descriptor {@code
   *     (Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V}: bootstrap
   *     owner, bootstrap name, call-site name, call-site descriptor
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String bootstrapHook;
    private final String argumentHook;

    /**
     * Creates a plan without bootstrap-argument reporting.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param bootstrapHook the hook name
     */
    public Plan(
        String methodName, String methodDescriptor, String hookOwner, String bootstrapHook) {
      this(methodName, methodDescriptor, hookOwner, bootstrapHook, null);
    }

    /**
     * Creates a plan, optionally reporting each bootstrap argument.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param bootstrapHook the hook name
     * @param argumentHook the hook for each bootstrap argument, or null. Descriptor {@code
     *     (Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;Ljava/lang/String;
     *     Ljava/lang/String;)V}: call-site name, argument index, kind ({@code H} handle, {@code T}
     *     type, {@code S} string, {@code N} number), owner, name, descriptor
     */
    public Plan(
        String methodName,
        String methodDescriptor,
        String hookOwner,
        String bootstrapHook,
        String argumentHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.bootstrapHook = bootstrapHook;
      this.argumentHook = argumentHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private IndifiedCallWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose {@code invokedynamic} sites are reported
   * @return the rewritten bytes; unchanged when nothing matched
   */
  public static byte[] weave(byte[] classFile, List<Plan> plans) {
    if (plans == null || plans.isEmpty()) {
      return classFile;
    }
    ClassReader reader = new ClassReader(classFile);
    ClassWriter writer =
        new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES) {
          @Override
          protected String getCommonSuperClass(String typeA, String typeB) {
            // Read the hierarchy from class files, never load: a related pair (a Throwable and its
            // subclass) merged to Object is rejected by the verifier where the code relies on the
            // narrower type, and a class being defined cannot be looked up at all.
            return ClassFileMetadata.commonSuperType(
                typeA, typeB, Thread.currentThread().getContextClassLoader());
          }
        };
    // Pre-read each method's local count, so parked values start past every body local.
    final java.util.Map<String, Integer> maxLocals = new java.util.HashMap<>();
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public MethodVisitor visitMethod(
              int a, String n, String d, String s2, String[] e) {
            final String key = n + d;
            return new MethodVisitor(Opcodes.ASM9) {
              @Override
              public void visitMaxs(int maxStack, int maxLocalsCount) {
                maxLocals.put(key, maxLocalsCount);
              }
            };
          }
        },
        ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
    Adapter adapter = new Adapter(writer, plans, maxLocals);
    reader.accept(adapter, ClassReader.EXPAND_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Reports each {@code invokedynamic} site of a selected method. */
  private static final class Adapter extends ClassVisitor {
    private final List<Plan> plans;
    private final java.util.Map<String, Integer> maxLocals;
    boolean wovenAnything;

    Adapter(ClassVisitor next, List<Plan> plans, java.util.Map<String, Integer> maxLocals) {
      super(Opcodes.ASM9, next);
      this.plans = plans;
      this.maxLocals = maxLocals;
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);
      if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
        return next;
      }
      Plan selected = null;
      for (int i = 0; i < plans.size(); i++) {
        if (plans.get(i).selects(name, descriptor)) {
          selected = plans.get(i);
          break;
        }
      }
      if (selected == null) {
        return next;
      }
      final Plan plan = selected;
      final int base = maxLocals.containsKey(name + descriptor) ? maxLocals.get(name + descriptor) : -1;
      return new MethodVisitor(Opcodes.ASM9, next) {
        /** First free slot past every body local; each site reuses it (reports do not nest). */
        private final int slot = base;

        @Override
        public void visitInvokeDynamicInsn(
            String name, String descriptor, Handle bootstrap, Object... arguments) {
          super.visitInvokeDynamicInsn(name, descriptor, bootstrap, arguments);
          wovenAnything = true;
          Type returnType = Type.getReturnType(descriptor);
          int parked = -1;
          if (returnType.getSort() != Type.VOID && slot >= 0) {
            parked = slot;
            super.visitVarInsn(returnType.getOpcode(Opcodes.ISTORE), parked);
          }
          super.visitLdcInsn(bootstrap.getOwner());
          super.visitLdcInsn(bootstrap.getName());
          super.visitLdcInsn(name);
          super.visitLdcInsn(descriptor);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.bootstrapHook,
              "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
              false);
          if (plan.argumentHook != null) {
            for (int i = 0; i < arguments.length; i++) {
              reportArgument(name, i, arguments[i]);
            }
          }
          if (parked >= 0) {
            super.visitVarInsn(returnType.getOpcode(Opcodes.ILOAD), parked);
          }
        }

        /** [call-site name, index, kind, owner, name, descriptor] before the actual call. */
        private void reportArgument(String siteName, int index, Object argument) {
          final String kind;
          final String owner;
          final String argumentName;
          final String argumentDescriptor;
          if (argument instanceof Handle) {
            Handle handle = (Handle) argument;
            kind = "H";
            owner = handle.getOwner();
            argumentName = handle.getName();
            argumentDescriptor = handle.getDesc();
          } else if (argument instanceof Type) {
            kind = "T";
            owner = "";
            argumentName = "";
            argumentDescriptor = ((Type) argument).getDescriptor();
          } else if (argument instanceof String) {
            kind = "S";
            owner = "";
            argumentName = "";
            argumentDescriptor = (String) argument;
          } else if (argument instanceof Integer
              || argument instanceof Long
              || argument instanceof Float
              || argument instanceof Double) {
            kind = "N";
            owner = "";
            argumentName = "";
            argumentDescriptor = String.valueOf(argument);
          } else {
            return;
          }
          wovenAnything = true;
          super.visitLdcInsn(siteName);
          super.visitLdcInsn(index);
          super.visitLdcInsn(kind);
          super.visitLdcInsn(owner);
          super.visitLdcInsn(argumentName);
          super.visitLdcInsn(argumentDescriptor);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.argumentHook,
              "(Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;Ljava/lang/String;"
                  + "Ljava/lang/String;)V",
              false);
        }
      };
    }
  }
}
