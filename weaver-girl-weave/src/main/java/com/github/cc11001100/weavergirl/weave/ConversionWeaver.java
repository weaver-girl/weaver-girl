package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Observes numeric conversions: the value going into a conversion and the value coming out.
 *
 * <p>{@code i2l}, {@code l2i}, {@code d2i}, {@code i2b}… are where a computation silently loses
 * information. A {@code long} byte count narrowed to an {@code int} length, a {@code double} amount
 * truncated to a {@code double}->{@code int} amount of cents, a {@code char} squeezed into a
 * {@code byte} — the operands and the result never leave the operand stack, so neither a method nor
 * a call-site hook can see the truncation. This weaver reports both values, so a consumer can tell a
 * conversion was lossy in a concrete call, not just that the opcode appears in the class.
 *
 * <p>Both the source and the result are reported: a conversion whose output differs from its input
 * <em>by type</em> is the interesting event, and the input is gone once the instruction runs. The
 * hook receives {@code (method, opcode, source, converted)}, both boxed by their own type. Each
 * conversion is parked in scratch slots past every body local — the source because the instruction
 * consumes it, the result because both are needed for the report — and each site owns its slots, so
 * two sites of different categories never share a local type.
 *
 * <p>{@code <clinit>} is skipped, as in the other instruction weavers: a hook throw during linkage
 * would become an {@code ExceptionInInitializerError}.
 *
 * @since 1.0.0
 */
public final class ConversionWeaver {

  /**
   * One method whose numeric conversions are reported.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param conversionHook the hook called after each conversion, descriptor {@code
   *     (Ljava/lang/String;Ljava/lang/String;ILjava/lang/Object;Ljava/lang/Object;)V}: the class's
   *     internal name, the method name, the JVM opcode, the boxed source value and the boxed
   *     converted value
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String conversionHook;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param conversionHook the hook name
     */
    public Plan(
        String methodName, String methodDescriptor, String hookOwner, String conversionHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.conversionHook = conversionHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private ConversionWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose conversions are reported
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
    // Pre-read each method's local count so parked values start past every body local.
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

  /** Reports the source and result of each selected conversion. */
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
        /** Next free slot; each conversion owns its two slots (source, result). */
        private int scratch = base;

        @Override
        public void visitInsn(int opcode) {
          int srcSort = sourceSort(opcode);
          if (srcSort == 0) {
            super.visitInsn(opcode);
            return;
          }
          int dstSort = resultSort(opcode);
          int sourceSlot = reserve(srcSort);
          int resultSlot = reserve(dstSort);
          if (sourceSlot < 0 || resultSlot < 0) {
            super.visitInsn(opcode);
            return;
          }
          wovenAnything = true;
          // [src] -> [method, opcode, boxedSrc] -> convert -> [method, opcode, boxedSrc, boxedDst]
          super.visitVarInsn(storeOpcode(srcSort), sourceSlot);
          super.visitLdcInsn(classBeingWoven);
          super.visitLdcInsn(methodName);
          super.visitLdcInsn(opcode);
          super.visitVarInsn(loadOpcode(srcSort), sourceSlot);
          box(srcSort);
          super.visitVarInsn(loadOpcode(srcSort), sourceSlot);
          super.visitInsn(opcode);
          super.visitVarInsn(storeOpcode(dstSort), resultSlot);
          super.visitVarInsn(loadOpcode(dstSort), resultSlot);
          box(dstSort);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.conversionHook,
              "(Ljava/lang/String;Ljava/lang/String;ILjava/lang/Object;Ljava/lang/Object;)V",
              false);
          super.visitVarInsn(loadOpcode(dstSort), resultSlot);
        }

        private int reserve(int sort) {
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

  /** The category of a conversion's input, or 0 when the opcode is not a numeric conversion. */
  static int sourceSort(int opcode) {
    switch (opcode) {
      case Opcodes.I2L:
      case Opcodes.I2F:
      case Opcodes.I2D:
      case Opcodes.I2B:
      case Opcodes.I2C:
      case Opcodes.I2S:
        return SORT_INT;
      case Opcodes.L2I:
      case Opcodes.L2F:
      case Opcodes.L2D:
        return SORT_LONG;
      case Opcodes.F2I:
      case Opcodes.F2L:
      case Opcodes.F2D:
        return SORT_FLOAT;
      case Opcodes.D2I:
      case Opcodes.D2L:
      case Opcodes.D2F:
        return SORT_DOUBLE;
      default:
        return 0;
    }
  }

  /** The category of a conversion's result. Only called for opcodes {@link #sourceSort} accepts. */
  static int resultSort(int opcode) {
    switch (opcode) {
      case Opcodes.I2B:
      case Opcodes.I2C:
      case Opcodes.I2S:
      case Opcodes.L2I:
      case Opcodes.F2I:
      case Opcodes.D2I:
        return SORT_INT;
      case Opcodes.I2L:
      case Opcodes.F2L:
      case Opcodes.D2L:
        return SORT_LONG;
      case Opcodes.I2F:
      case Opcodes.L2F:
      case Opcodes.D2F:
        return SORT_FLOAT;
      default:
        return SORT_DOUBLE;
    }
  }
}
