package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Observes the numeric arithmetic a selected method performs: the value an operator produces.
 *
 * <p>Every other weaver reports a value that crossed a boundary — a field write, a local store, an
 * array element, a call argument. Arithmetic is where a value is <em>computed</em>: a checksum, a
 * hash, an offset, a length, the number a sink finally receives. No method or call-site hook can
 * see it, because the operands and the result never leave the operand stack.
 *
 * <p>Each selected arithmetic instruction runs unchanged and its result is then reported: an
 * integer-family result is duplicated (it is category-1 twice) before boxing, and a wide result is
 * parked in a scratch slot past every body local and reloaded, because a category-2 value cannot be
 * duplicated. The report carries the method name, the JVM opcode and the result; the operands are
 * not reported (the same opcode's input is the previous instruction's output, which the hook stream
 * already contains).
 *
 * <p>{@code <clinit>} is skipped: a static initializer runs during linkage, where a hook throw would
 * become an {@code ExceptionInInitializerError}.
 *
 * @since 1.0.0
 */
public final class ArithmeticWeaver {

  /**
   * One method whose arithmetic results are reported.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param resultHook the hook called after each arithmetic instruction, descriptor {@code
   *     (Ljava/lang/String;Ljava/lang/String;ILjava/lang/Object;)V}: the class's internal name, the
   *     method name, the JVM opcode, and the boxed result
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String resultHook;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param resultHook the hook name
     */
    public Plan(String methodName, String methodDescriptor, String hookOwner, String resultHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.resultHook = resultHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private ArithmeticWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose arithmetic is reported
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
    // Pre-read each method's local count so a wide result can be parked past every body local.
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

  /** Reports the result of each selected arithmetic instruction. */
  private static final class Adapter extends ClassVisitor {
    private final List<Plan> plans;
    private final java.util.Map<String, Integer> maxLocals;
    /** The class being woven, reported alongside each event. */
    private String className = "";
    boolean wovenAnything;

    Adapter(ClassVisitor next, List<Plan> plans, java.util.Map<String, Integer> maxLocals) {
      super(Opcodes.ASM9, next);
      this.plans = plans;
      this.maxLocals = maxLocals;
    }

    @Override
    public void visit(
        int version, int access, String name, String signature, String superName, String[] itf) {
      this.className = name;
      super.visit(version, access, name, signature, superName, itf);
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
      final String methodName = name;
      final String classBeingWoven = className;
      final int base =
          maxLocals.containsKey(name + descriptor) ? maxLocals.get(name + descriptor) : -1;
      return new MethodVisitor(Opcodes.ASM9, next) {
        /**
         * Next free slot. Each site takes its own slot rather than sharing one: two sites of
         * different numeric categories in one method would otherwise make the verifier merge two
         * unrelated local types ("Bad local variable type").
         */
        private int scratch = base;

        @Override
        public void visitInsn(int opcode) {
          int sort = resultSort(opcode);
          if (sort == 0) {
            super.visitInsn(opcode);
            return;
          }
          wovenAnything = true;
          int slot = nextSlot(sort);
          if (slot < 0) {
            super.visitInsn(opcode);
            return;
          }
          // [result] -> park -> [method, opcode, boxedResult] -> hook -> [result].
          super.visitInsn(opcode);
          super.visitVarInsn(storeOpcode(sort), slot);
          super.visitLdcInsn(classBeingWoven);
          super.visitLdcInsn(methodName);
          super.visitLdcInsn(opcode);
          super.visitVarInsn(loadOpcode(sort), slot);
          box(sort);
          invokeHook();
          super.visitVarInsn(loadOpcode(sort), slot);
        }

        private int nextSlot(int sort) {
          if (scratch < 0) {
            return -1;
          }
          int slot = scratch;
          scratch += sort == SORT_LONG || sort == SORT_DOUBLE ? 2 : 1;
          return slot;
        }

        private void box(int sort) {
          switch (sort) {
            case SORT_INT:
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;",
                  false);
              return;
            case SORT_LONG:
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;",
                  false);
              return;
            case SORT_FLOAT:
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;",
                  false);
              return;
            default:
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;",
                  false);
          }
        }

        private void invokeHook() {
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.resultHook,
              "(Ljava/lang/String;Ljava/lang/String;ILjava/lang/Object;)V",
              false);
        }
      };
    }
  }

  private static final int SORT_INT = 'I';
  private static final int SORT_LONG = 'J';
  private static final int SORT_FLOAT = 'F';
  private static final int SORT_DOUBLE = 'D';

  private static int storeOpcode(int sort) {
    switch (sort) {
      case SORT_INT:
        return Opcodes.ISTORE;
      case SORT_LONG:
        return Opcodes.LSTORE;
      case SORT_FLOAT:
        return Opcodes.FSTORE;
      default:
        return Opcodes.DSTORE;
    }
  }

  private static int loadOpcode(int sort) {
    switch (sort) {
      case SORT_INT:
        return Opcodes.ILOAD;
      case SORT_LONG:
        return Opcodes.LLOAD;
      case SORT_FLOAT:
        return Opcodes.FLOAD;
      default:
        return Opcodes.DLOAD;
    }
  }

  /**
   * The category of an arithmetic instruction's result, or 0 when the opcode is not arithmetic.
   *
   * @param opcode the JVM opcode
   * @return {@code 'I'} (also byte/short/char/boolean results), {@code 'J'}, {@code 'F'},
   *     {@code 'D'}, or 0
   */
  static int resultSort(int opcode) {
    switch (opcode) {
      case Opcodes.IADD:
      case Opcodes.ISUB:
      case Opcodes.IMUL:
      case Opcodes.IDIV:
      case Opcodes.IREM:
      case Opcodes.INEG:
      case Opcodes.ISHL:
      case Opcodes.ISHR:
      case Opcodes.IUSHR:
      case Opcodes.IAND:
      case Opcodes.IOR:
      case Opcodes.IXOR:
        return SORT_INT;
      case Opcodes.LADD:
      case Opcodes.LSUB:
      case Opcodes.LMUL:
      case Opcodes.LDIV:
      case Opcodes.LREM:
      case Opcodes.LNEG:
      case Opcodes.LSHL:
      case Opcodes.LSHR:
      case Opcodes.LUSHR:
      case Opcodes.LAND:
      case Opcodes.LOR:
      case Opcodes.LXOR:
        return SORT_LONG;
      case Opcodes.FADD:
      case Opcodes.FSUB:
      case Opcodes.FMUL:
      case Opcodes.FDIV:
      case Opcodes.FREM:
      case Opcodes.FNEG:
        return SORT_FLOAT;
      case Opcodes.DADD:
      case Opcodes.DSUB:
      case Opcodes.DMUL:
      case Opcodes.DDIV:
      case Opcodes.DREM:
      case Opcodes.DNEG:
        return SORT_DOUBLE;
      default:
        return 0;
    }
  }
}
