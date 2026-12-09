package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Observes the numeric constants a selected method loads.
 *
 * <p>The last instruction family next to string/class/method-handle constants: an {@code int},
 * {@code long}, {@code float} or {@code double} literal reaches the operand stack through {@code
 * iconst_*}/{@code lconst_*}/{@code fconst_*}/{@code dconst_*}, {@code bipush}, {@code sipush}, or
 * {@code ldc}. Neither a method hook nor a call-site hook can see a literal. This weaver reports
 * each one — the method name, the JVM opcode that loaded it, and the value — by pushing a second
 * copy, boxing it, and calling a read-only hook before the original instruction runs. The
 * instruction sequence itself is unchanged, and nothing can be replaced (unlike {@code
 * ConstantWeaver}, a literal has no linkage identity to preserve, but rewriting it silently would
 * change program behaviour, which is not a hook's job).
 *
 * <p>The opcode tells a consumer how the literal was encoded ({@code iconst_0} for 0 versus {@code
 * ldc} for 100000), which a value-only report would erase. {@code <clinit>} is included, matching
 * {@code ConstantWeaver}: numeric literals are most common in static initializers.
 *
 * @since 1.0.0
 */
public final class NumericConstantWeaver {

  /**
   * One method whose numeric constants are reported.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param constantHook the hook called before the constant loads, descriptor {@code
   *     (Ljava/lang/String;ILjava/lang/Object;)V}: the method name, the JVM opcode, and the boxed
   *     value
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String constantHook;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param constantHook the hook name
     */
    public Plan(
        String methodName, String methodDescriptor, String hookOwner, String constantHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.constantHook = constantHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private NumericConstantWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose numeric constants are reported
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
    Adapter adapter = new Adapter(writer, plans);
    // EXPAND_FRAMES so the writer rebuilds a consistent StackMapTable after the inserted calls.
    reader.accept(adapter, ClassReader.EXPAND_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Reports each numeric constant a selected method loads. */
  private static final class Adapter extends ClassVisitor {
    private final List<Plan> plans;
    boolean wovenAnything;

    Adapter(ClassVisitor next, List<Plan> plans) {
      super(Opcodes.ASM9, next);
      this.plans = plans;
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
      final String methodName = name;
      return new MethodVisitor(Opcodes.ASM9, next) {
        @Override
        public void visitInsn(int opcode) {
          Object value = constValue(opcode);
          if (value == null) {
            super.visitInsn(opcode);
            return;
          }
          report(plan, methodName, opcode, value);
          super.visitInsn(opcode);
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
          if (opcode != Opcodes.BIPUSH && opcode != Opcodes.SIPUSH) {
            super.visitIntInsn(opcode, operand);
            return;
          }
          report(plan, methodName, opcode, operand);
          super.visitIntInsn(opcode, operand);
        }

        @Override
        public void visitLdcInsn(Object value) {
          if (!(value instanceof Integer)
              && !(value instanceof Long)
              && !(value instanceof Float)
              && !(value instanceof Double)) {
            // A string, Class, MethodHandle or ConstantDynamic is another weaver's constant.
            super.visitLdcInsn(value);
            return;
          }
          report(plan, methodName, Opcodes.LDC, value);
          super.visitLdcInsn(value);
        }

        /** Pushes [method, opcode, boxedValue] and calls the read-only hook. */
        private void report(Plan plan, String methodName, int opcode, Object value) {
          wovenAnything = true;
          super.visitLdcInsn(methodName);
          super.visitLdcInsn(opcode);
          super.visitLdcInsn(value);
          if (value instanceof Integer) {
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/Integer",
                "valueOf",
                "(I)Ljava/lang/Integer;",
                false);
          } else if (value instanceof Long) {
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/Long",
                "valueOf",
                "(J)Ljava/lang/Long;",
                false);
          } else if (value instanceof Float) {
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/Float",
                "valueOf",
                "(F)Ljava/lang/Float;",
                false);
          } else {
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/Double",
                "valueOf",
                "(D)Ljava/lang/Double;",
                false);
          }
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.constantHook,
              "(Ljava/lang/String;ILjava/lang/Object;)V",
              false);
        }
      };
    }
  }

  /** The value of a constant-push opcode, or null when the opcode is not one. */
  static Object constValue(int opcode) {
    switch (opcode) {
      case Opcodes.ICONST_M1:
        return -1;
      case Opcodes.ICONST_0:
        return 0;
      case Opcodes.ICONST_1:
        return 1;
      case Opcodes.ICONST_2:
        return 2;
      case Opcodes.ICONST_3:
        return 3;
      case Opcodes.ICONST_4:
        return 4;
      case Opcodes.ICONST_5:
        return 5;
      case Opcodes.LCONST_0:
        return 0L;
      case Opcodes.LCONST_1:
        return 1L;
      case Opcodes.FCONST_0:
        return 0f;
      case Opcodes.FCONST_1:
        return 1f;
      case Opcodes.FCONST_2:
        return 2f;
      case Opcodes.DCONST_0:
        return 0d;
      case Opcodes.DCONST_1:
        return 1d;
      default:
        return null;
    }
  }
}
