package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Reports the value a selected call returns, captured at the <em>call site</em>.
 *
 * <p>Companion to {@link CallArgsWeaver}: together they observe a JDK call's data flow through the
 * caller's stack, without weaving the (unweavable) {@code java.*} callee. Before the call the
 * arguments are visible ({@code CallArgsWeaver}); after it the returned value is. For a taint engine
 * this is the propagation edge from {@code String.substring}/{@code StringBuilder.toString}/a
 * collection getter back into the calling method.
 *
 * <p>The returned value is parked past the method's own locals while the hook runs, then restored,
 * so the caller's instruction stream sees exactly what the callee returned. Primitive returns are
 * boxed by declared type; a {@code void} call reports {@code null}. Constructor invocations are
 * skipped for the same reason as in {@code CallArgsWeaver}.
 *
 * @since 1.0.0
 */
public final class CallReturnWeaver {

  /**
   * One callee whose return values are reported.
   *
   * @param calleeOwner the callee's internal name, or null for any
   * @param calleeName the callee's method name, or null for any
   * @param calleeDescriptor the callee's JVM descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param hookName the hook called after the invocation, descriptor {@code
   *     (Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V}: callee owner,
   *     name, descriptor, and the boxed return value (null for void)
   */
  public static final class Plan {
    private final String calleeOwner;
    private final String calleeName;
    private final String calleeDescriptor;
    private final String hookOwner;
    private final String hookName;

    /**
     * Creates a plan.
     *
     * @param calleeOwner the callee owner, or null for any
     * @param calleeName the callee name, or null for any
     * @param calleeDescriptor the callee descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param hookName the hook name
     */
    public Plan(
        String calleeOwner,
        String calleeName,
        String calleeDescriptor,
        String hookOwner,
        String hookName) {
      this.calleeOwner = calleeOwner;
      this.calleeName = calleeName;
      this.calleeDescriptor = calleeDescriptor;
      this.hookOwner = hookOwner;
      this.hookName = hookName;
    }

    boolean selects(String owner, String name, String descriptor) {
      if (calleeOwner != null && !calleeOwner.equals(owner)) {
        return false;
      }
      if (calleeName != null && !calleeName.equals(name)) {
        return false;
      }
      return calleeDescriptor == null || calleeDescriptor.equals(descriptor);
    }
  }

  /**
   * One method whose call-site return values are reported.
   *
   * @param methodName the woven method's name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   */
  public static final class Target {
    private final String methodName;
    private final String methodDescriptor;

    /**
     * Creates a target.
     *
     * @param methodName the method name, or null
     * @param methodDescriptor the descriptor, or null
     */
    public Target(String methodName, String methodDescriptor) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private CallReturnWeaver() {}

  /**
   * Instruments the target methods to report the planned calls' return values.
   *
   * @param classFile the original bytes
   * @param targets the methods whose call sites are reported
   * @param plans the callees to report
   * @return the rewritten bytes; unchanged when nothing matched
   */
  public static byte[] weave(byte[] classFile, List<Target> targets, List<Plan> plans) {
    if (targets == null || targets.isEmpty() || plans == null || plans.isEmpty()) {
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
    // Pre-read each method's local count so the parked value starts past every body local.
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
    Adapter adapter = new Adapter(writer, targets, plans, maxLocals);
    reader.accept(adapter, ClassReader.EXPAND_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Wraps each selected invocation with a return-value report. */
  private static final class Adapter extends ClassVisitor {
    private final List<Target> targets;
    private final List<Plan> plans;
    private final java.util.Map<String, Integer> maxLocals;
    boolean wovenAnything;

    Adapter(
        ClassVisitor next,
        List<Target> targets,
        List<Plan> plans,
        java.util.Map<String, Integer> maxLocals) {
      super(Opcodes.ASM9, next);
      this.targets = targets;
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
      if ("<init>".equals(name) || "<clinit>".equals(name)) {
        return next;
      }
      boolean selected = false;
      for (int i = 0; i < targets.size(); i++) {
        if (targets.get(i).selects(name, descriptor)) {
          selected = true;
          break;
        }
      }
      if (!selected) {
        return next;
      }
      wovenAnything = true;
      final int fallbackBase = parameterSlots(access, descriptor);
      final String methodKey = name + descriptor;
      return new MethodVisitor(Opcodes.ASM9, next) {
        /** True while emitting our own instructions, so the hook call is not itself reported. */
        private boolean emitting;

        @Override
        public void visitMethodInsn(
            int opcode, String owner, String callee, String calleeDesc, boolean isInterface) {
          if (emitting
              || (opcode == Opcodes.INVOKESPECIAL && "<init>".equals(callee))) {
            super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
            return;
          }
          Plan plan = null;
          for (int i = 0; i < plans.size(); i++) {
            if (plans.get(i).selects(owner, callee, calleeDesc)) {
              plan = plans.get(i);
              break;
            }
          }
          if (plan == null) {
            super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
            return;
          }
          emitting = true;
          try {
            emitReport(plan, opcode, owner, callee, calleeDesc, isInterface);
          } finally {
            emitting = false;
          }
        }

        /** Runs the call, parks its value, reports it, then restores the value. */
        private void emitReport(
            Plan plan, int opcode, String owner, String callee, String calleeDesc,
            boolean isInterface) {
          super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
          Type returnType = Type.getReturnType(calleeDesc);
          int base = maxLocals.containsKey(methodKey) ? maxLocals.get(methodKey) : fallbackBase;
          boolean value = returnType.getSort() != Type.VOID;
          if (value) {
            super.visitVarInsn(storeOpcode(returnType), base);
          }
          super.visitLdcInsn(owner);
          super.visitLdcInsn(callee);
          super.visitLdcInsn(calleeDesc);
          if (value) {
            super.visitVarInsn(loadOpcode(returnType), base);
            box(returnType);
          } else {
            super.visitInsn(Opcodes.ACONST_NULL);
          }
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.hookName,
              "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V",
              false);
          if (value) {
            super.visitVarInsn(loadOpcode(returnType), base);
          }
        }

        /** Boxes a primitive return value; a reference value is already an Object. */
        private void box(Type type) {
          String owner;
          String descriptor;
          switch (type.getSort()) {
            case Type.BOOLEAN:
              owner = "java/lang/Boolean";
              descriptor = "(Z)Ljava/lang/Boolean;";
              break;
            case Type.CHAR:
              owner = "java/lang/Character";
              descriptor = "(C)Ljava/lang/Character;";
              break;
            case Type.BYTE:
              owner = "java/lang/Byte";
              descriptor = "(B)Ljava/lang/Byte;";
              break;
            case Type.SHORT:
              owner = "java/lang/Short";
              descriptor = "(S)Ljava/lang/Short;";
              break;
            case Type.INT:
              owner = "java/lang/Integer";
              descriptor = "(I)Ljava/lang/Integer;";
              break;
            case Type.FLOAT:
              owner = "java/lang/Float";
              descriptor = "(F)Ljava/lang/Float;";
              break;
            case Type.LONG:
              owner = "java/lang/Long";
              descriptor = "(J)Ljava/lang/Long;";
              break;
            case Type.DOUBLE:
              owner = "java/lang/Double";
              descriptor = "(D)Ljava/lang/Double;";
              break;
            default:
              return;
          }
          super.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "valueOf", descriptor, false);
        }
      };
    }
  }

  private static int storeOpcode(Type type) {
    switch (type.getSort()) {
      case Type.LONG:
        return Opcodes.LSTORE;
      case Type.FLOAT:
        return Opcodes.FSTORE;
      case Type.DOUBLE:
        return Opcodes.DSTORE;
      case Type.OBJECT:
      case Type.ARRAY:
        return Opcodes.ASTORE;
      default:
        return Opcodes.ISTORE;
    }
  }

  private static int loadOpcode(Type type) {
    switch (type.getSort()) {
      case Type.LONG:
        return Opcodes.LLOAD;
      case Type.FLOAT:
        return Opcodes.FLOAD;
      case Type.DOUBLE:
        return Opcodes.DLOAD;
      case Type.OBJECT:
      case Type.ARRAY:
        return Opcodes.ALOAD;
      default:
        return Opcodes.ILOAD;
    }
  }

  /** Slots taken by the enclosing method's parameters, receiver included. */
  private static int parameterSlots(int access, String descriptor) {
    int slots = (access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
    for (Type argument : Type.getArgumentTypes(descriptor)) {
      slots += argument.getSize();
    }
    return slots;
  }
}
