package com.github.cc11001100.weavergirl.weave;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Observes reads and writes of a method's numeric local-variable slots.
 *
 * <p>A method-level hook sees parameters and the result; it cannot see the intermediate variables a
 * method keeps its working state in. This weaver reports every {@code ILOAD}/{@code LLOAD}/{@code
 * FLOAD}/{@code DLOAD} and the matching stores, plus every {@code IINC}, with the method name, the
 * slot index, the opcode, and the value read or written. It is the primitive behind a "where did
 * this counter go" trace and the last uncovered instruction family next to fields, arrays, calls and
 * branches.
 *
 * <p>A load is reported by pushing the report arguments first, loading the slot, boxing, calling the
 * hook, then loading the slot again — the value was never consumed, so the method's own instruction
 * sequence is unchanged. A store is parked in a scratch slot past every body local, reported, then
 * replayed: the variable is assigned only after the hook ran, so the hook observes the new value
 * before it is visible.
 *
 * <p>Reference loads and stores ({@code ALOAD}/{@code ASTORE}) are deliberately not touched. The
 * window between a {@code NEW} and its {@code <init>} holds an uninitialized reference; passing it
 * to a hook is a verification error, and distinguishing that window reliably needs an uninitialized
 * type analysis this weaver does not carry. Reference data flow is already observable at the field,
 * array, call-site and return-site weavers.
 *
 * <p>{@code <clinit>} is skipped: a static initializer runs during class linkage, where a hook could
 * turn a linkage error into an {@code ExceptionInInitializerError}.
 *
 * @since 1.0.0
 */
public final class LocalWeaver {

  /**
   * One method whose numeric local slots are reported.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param localHook the hook called for each read and write, descriptor {@code
   *     (Ljava/lang/String;IILjava/lang/Object;)V}: the method name, the slot index, the JVM opcode,
   *     and the boxed value (an {@code Integer} for byte/short/char/boolean/int)
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String localHook;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param localHook the hook name
     */
    public Plan(String methodName, String methodDescriptor, String hookOwner, String localHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.localHook = localHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private LocalWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose local slots are reported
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
            if (typeA.equals(typeB)) {
              return typeA;
            }
            return "java/lang/Object";
          }
        };
    // Pre-read each method's local count, so a stored value can be parked past every body local.
    final Map<String, Integer> maxLocals = new HashMap<>();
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
    // EXPAND_FRAMES so the writer rebuilds a consistent StackMapTable after the inserted calls.
    reader.accept(adapter, ClassReader.EXPAND_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Reports each numeric local read, write and increment of a selected method. */
  private static final class Adapter extends ClassVisitor {
    private final List<Plan> plans;
    private final Map<String, Integer> maxLocals;
    boolean wovenAnything;

    Adapter(ClassVisitor next, List<Plan> plans, Map<String, Integer> maxLocals) {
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
      final String methodName = name;
      final int firstFree = maxLocals.containsKey(name + descriptor) ? maxLocals.get(name + descriptor) : -1;
      return new MethodVisitor(Opcodes.ASM9, next) {
        @Override
        public void visitVarInsn(int opcode, int var) {
          int sort = primitiveSort(opcode);
          if (sort == 0) {
            // ALOAD/ASTORE/RET: see the class javadoc for why references are left alone.
            super.visitVarInsn(opcode, var);
            return;
          }
          if (isLoad(opcode)) {
            wovenAnything = true;
            pushReport(opcode, var);
            super.visitVarInsn(opcode, var);
            box(sort);
            invokeHook();
            // Replay the load: the caller's instruction sequence needs its value on the stack.
            super.visitVarInsn(opcode, var);
            return;
          }
          if (firstFree < 0) {
            // No known free slot; leave the store alone rather than clobber a body local.
            super.visitVarInsn(opcode, var);
            return;
          }
          wovenAnything = true;
          // Park the value, report it, then perform the original assignment.
          super.visitVarInsn(opcode, firstFree);
          pushReport(opcode, var);
          super.visitVarInsn(loadOpcode(sort), firstFree);
          box(sort);
          invokeHook();
          super.visitVarInsn(loadOpcode(sort), firstFree);
          super.visitVarInsn(opcode, var);
        }

        @Override
        public void visitIincInsn(int var, int increment) {
          wovenAnything = true;
          super.visitIincInsn(var, increment);
          pushReport(Opcodes.IINC, var);
          super.visitVarInsn(Opcodes.ILOAD, var);
          box(SORT_INT);
          invokeHook();
        }

        private void pushReport(int opcode, int var) {
          super.visitLdcInsn(methodName);
          super.visitLdcInsn(var);
          super.visitLdcInsn(opcode);
        }

        private void invokeHook() {
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.localHook,
              "(Ljava/lang/String;IILjava/lang/Object;)V",
              false);
        }

        private void box(int sort) {
          switch (sort) {
            case SORT_INT:
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC,
                  "java/lang/Integer",
                  "valueOf",
                  "(I)Ljava/lang/Integer;",
                  false);
              return;
            case SORT_LONG:
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC,
                  "java/lang/Long",
                  "valueOf",
                  "(J)Ljava/lang/Long;",
                  false);
              return;
            case SORT_FLOAT:
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC,
                  "java/lang/Float",
                  "valueOf",
                  "(F)Ljava/lang/Float;",
                  false);
              return;
            default:
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC,
                  "java/lang/Double",
                  "valueOf",
                  "(D)Ljava/lang/Double;",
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

  /** The primitive sort of a numeric load/store opcode, or 0 when the opcode is not numeric. */
  static int primitiveSort(int opcode) {
    switch (opcode) {
      case Opcodes.ILOAD:
      case Opcodes.ISTORE:
        return SORT_INT;
      case Opcodes.LLOAD:
      case Opcodes.LSTORE:
        return SORT_LONG;
      case Opcodes.FLOAD:
      case Opcodes.FSTORE:
        return SORT_FLOAT;
      case Opcodes.DLOAD:
      case Opcodes.DSTORE:
        return SORT_DOUBLE;
      default:
        return 0;
    }
  }

  private static boolean isLoad(int opcode) {
    return opcode == Opcodes.ILOAD
        || opcode == Opcodes.LLOAD
        || opcode == Opcodes.FLOAD
        || opcode == Opcodes.DLOAD;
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
}
