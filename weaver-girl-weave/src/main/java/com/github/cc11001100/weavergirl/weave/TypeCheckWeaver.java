package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Observes {@code instanceof} checks and {@code checkcast} conversions in a selected method.
 *
 * <p>Type checks are single instructions, not method calls: a framework probing a class with
 * {@code x instanceof SomeInterface} or casting a value is invisible to any call-site hook. A pure
 * ASM pass can report each check with the value and the target type, and for {@code instanceof} also
 * the result the JVM computed. That makes "which types did this code test against?" an observable
 * fact — useful for framework-detection probes and for explaining a {@code ClassCastException}
 * path.
 *
 * <p>The report is emitted after the check, with the operand duplicated: the original value is left
 * on the stack exactly as the following instruction expects. The {@code instanceof} result is parked
 * in a scratch local past the method's parameters and restored after the report.
 *
 * @since 1.0.0
 */
public final class TypeCheckWeaver {

  /**
   * One method whose type checks are reported.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param instanceOfHook the hook for {@code instanceof}, descriptor {@code
   *     (Ljava/lang/Object;ILjava/lang/String;)V}: value, result (1/0), target internal name
   * @param castHook the hook for {@code checkcast}, descriptor {@code
   *     (Ljava/lang/Object;Ljava/lang/String;)V}: value, target internal name
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String instanceOfHook;
    private final String castHook;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param instanceOfHook the instanceof hook name
     * @param castHook the checkcast hook name
     */
    public Plan(
        String methodName,
        String methodDescriptor,
        String hookOwner,
        String instanceOfHook,
        String castHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.instanceOfHook = instanceOfHook;
      this.castHook = castHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private TypeCheckWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose type checks are reported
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
    // Pre-read each method's local count, so the instanceof result is parked past every body
    // local. The first slot after the parameters is where javac puts the first body local.
    final java.util.Map<String, Integer> maxLocals = new java.util.HashMap<>();
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public MethodVisitor visitMethod(
              int access, String name, String descriptor, String signature, String[] exceptions) {
            final String key = name + descriptor;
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

  /** Reports every instanceof/checkcast of a selected method. */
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
      if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
          || "<clinit>".equals(name)) {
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
      // A scratch local past every body local; each check reuses it (reports do not nest).
      final int temp;
      if (maxLocals.containsKey(name + descriptor)) {
        temp = maxLocals.get(name + descriptor);
      } else {
        int fallback = (access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (Type argument : Type.getArgumentTypes(descriptor)) {
          fallback += argument.getSize();
        }
        temp = fallback;
      }
      return new MethodVisitor(Opcodes.ASM9, next) {
        @Override
        public void visitTypeInsn(int opcode, String type) {
          if (opcode == Opcodes.INSTANCEOF) {
            wovenAnything = true;
            // [value] -> [value, value] -> [value, result] -> park result -> report -> [result].
            super.visitInsn(Opcodes.DUP);
            super.visitTypeInsn(opcode, type);
            super.visitVarInsn(Opcodes.ISTORE, temp);
            super.visitVarInsn(Opcodes.ILOAD, temp);
            super.visitLdcInsn(type);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                plan.hookOwner,
                plan.instanceOfHook,
                "(Ljava/lang/Object;ILjava/lang/String;)V",
                false);
            super.visitVarInsn(Opcodes.ILOAD, temp);
            return;
          }
          if (opcode == Opcodes.CHECKCAST) {
            wovenAnything = true;
            // The check runs first; then report the now-typed value and leave it on the stack.
            super.visitTypeInsn(opcode, type);
            super.visitInsn(Opcodes.DUP);
            super.visitLdcInsn(type);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                plan.hookOwner,
                plan.castHook,
                "(Ljava/lang/Object;Ljava/lang/String;)V",
                false);
            return;
          }
          super.visitTypeInsn(opcode, type);
        }
      };
    }
  }
}
