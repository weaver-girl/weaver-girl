package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Observes array element reads, writes, and lengths inside a selected method.
 *
 * <p>Array accesses are invisible to a call-site hook: {@code iaload}/{@code aastore}/{@code
 * arraylength} are single instructions, not invocations. A pure-ASM pass can report them at the
 * exact point of use, which is what a taint engine needs to follow data through an array. The
 * primitive value is boxed for the hook, so a single hook signature serves every array kind; the
 * object array case passes the element reference unchanged.
 *
 * <p>Each sequence duplicates the array and index before the instruction so the original operation
 * still runs with its own copies, parks the produced or stored value in a scratch local past the
 * method's parameters, reports, and restores the value. The hook is void and never changes what the
 * program computes.
 *
 * @since 1.0.0
 */
public final class ArrayAccessWeaver {

  /**
   * One method whose array accesses are reported.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param loadHook the hook for an element read, descriptor {@code
   *     (Ljava/lang/Object;ILjava/lang/Object;)V}: array, index, boxed value
   * @param storeHook the hook for an element write, same descriptor
   * @param lengthHook the hook for {@code arraylength}, descriptor {@code (Ljava/lang/Object;I)V}:
   *     array and length
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String loadHook;
    private final String storeHook;
    private final String lengthHook;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param loadHook the element-read hook name
     * @param storeHook the element-write hook name
     * @param lengthHook the arraylength hook name
     */
    public Plan(
        String methodName,
        String methodDescriptor,
        String hookOwner,
        String loadHook,
        String storeHook,
        String lengthHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.loadHook = loadHook;
      this.storeHook = storeHook;
      this.lengthHook = lengthHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private ArrayAccessWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose array accesses are reported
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
    // Pre-read each method's local count, so the parked element starts past every body local.
    // The first slot after the parameters is not free: it is where javac puts the first body local.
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

  /** Reports every array access of a selected method. */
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
      // A scratch local past every body local; each access reuses it (reports do not nest).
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
        public void visitInsn(int opcode) {
          if (opcode == Opcodes.ARRAYLENGTH) {
            wovenAnything = true;
            // [array] -> [array, array] -> [array, length] -> park -> report -> restore.
            super.visitInsn(Opcodes.DUP);
            super.visitInsn(Opcodes.ARRAYLENGTH);
            super.visitVarInsn(Opcodes.ISTORE, temp);
            super.visitVarInsn(Opcodes.ILOAD, temp);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                plan.hookOwner,
                plan.lengthHook,
                "(Ljava/lang/Object;I)V",
                false);
            super.visitVarInsn(Opcodes.ILOAD, temp);
            return;
          }
          String load = loadKind(opcode);
          if (load != null) {
            wovenAnything = true;
            // [array, index] -> duplicate -> load -> park value -> report -> restore value.
            super.visitInsn(Opcodes.DUP2);
            super.visitInsn(opcode);
            super.visitVarInsn(storeOpcode(load), temp);
            super.visitVarInsn(loadOpcode(load), temp);
            box(load);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                plan.hookOwner,
                plan.loadHook,
                "(Ljava/lang/Object;ILjava/lang/Object;)V",
                false);
            super.visitVarInsn(loadOpcode(load), temp);
            return;
          }
          String store = storeKind(opcode);
          if (store != null) {
            wovenAnything = true;
            // [array, index, value] -> park -> duplicate array/index -> store -> report value.
            super.visitVarInsn(storeOpcode(store), temp);
            super.visitInsn(Opcodes.DUP2);
            super.visitVarInsn(loadOpcode(store), temp);
            super.visitInsn(opcode);
            super.visitVarInsn(loadOpcode(store), temp);
            box(store);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                plan.hookOwner,
                plan.storeHook,
                "(Ljava/lang/Object;ILjava/lang/Object;)V",
                false);
            return;
          }
          super.visitInsn(opcode);
        }

        /** Boxes the value kind named by {@link #loadKind} if it is a primitive. */
        private void box(String kind) {
          switch (kind) {
            case "I":
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC,
                  "java/lang/Integer",
                  "valueOf",
                  "(I)Ljava/lang/Integer;",
                  false);
              return;
            case "J":
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false);
              return;
            case "F":
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC,
                  "java/lang/Float",
                  "valueOf",
                  "(F)Ljava/lang/Float;",
                  false);
              return;
            case "D":
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC,
                  "java/lang/Double",
                  "valueOf",
                  "(D)Ljava/lang/Double;",
                  false);
              return;
            default:
              // An object element is already a reference.
          }
        }
      };
    }
  }

  /** The value kind ("I", "J", "F", "D", "A") of an array load opcode, or null. */
  private static String loadKind(int opcode) {
    switch (opcode) {
      case Opcodes.IALOAD:
      case Opcodes.BALOAD:
      case Opcodes.CALOAD:
      case Opcodes.SALOAD:
        return "I";
      case Opcodes.LALOAD:
        return "J";
      case Opcodes.FALOAD:
        return "F";
      case Opcodes.DALOAD:
        return "D";
      case Opcodes.AALOAD:
        return "A";
      default:
        return null;
    }
  }

  /** The value kind ("I", "J", "F", "D", "A") of an array store opcode, or null. */
  private static String storeKind(int opcode) {
    switch (opcode) {
      case Opcodes.IASTORE:
      case Opcodes.BASTORE:
      case Opcodes.CASTORE:
      case Opcodes.SASTORE:
        return "I";
      case Opcodes.LASTORE:
        return "J";
      case Opcodes.FASTORE:
        return "F";
      case Opcodes.DASTORE:
        return "D";
      case Opcodes.AASTORE:
        return "A";
      default:
        return null;
    }
  }

  /** The local-store opcode for a value kind. */
  private static int storeOpcode(String kind) {
    switch (kind) {
      case "J":
        return Opcodes.LSTORE;
      case "F":
        return Opcodes.FSTORE;
      case "D":
        return Opcodes.DSTORE;
      case "A":
        return Opcodes.ASTORE;
      default:
        return Opcodes.ISTORE;
    }
  }

  /** The local-load opcode for a value kind. */
  private static int loadOpcode(String kind) {
    switch (kind) {
      case "J":
        return Opcodes.LLOAD;
      case "F":
        return Opcodes.FLOAD;
      case "D":
        return Opcodes.DLOAD;
      case "A":
        return Opcodes.ALOAD;
      default:
        return Opcodes.ILOAD;
    }
  }
}
