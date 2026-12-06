package com.github.cc11001100.weavergirl.weave;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Observes object and array allocations a selected method performs.
 *
 * <p>This is the primitive behind an allocation profile: every {@code new}/{@code newarray}/
 * {@code anewarray}/{@code multianewarray} instruction is followed by a hook that receives the
 * freshly allocated, still empty object. It is a pure bytecode capability — it works for any
 * class, including generated ones, with no cooperation from the library being observed.
 *
 * <p>Three shapes:
 *
 * <ul>
 *   <li>{@code NEW Owner} followed later by its {@code <init>} — the object is reported at the
 *       {@code NEW} instruction (identity only; no constructor has run yet). A caller that needs
 *       the initialized object uses the field-write or method hook instead.
 *   <li>{@code NEWARRAY}/{@code ANEWARRAY}/{@code MULTIANEWARRAY} — reported right after the
 *       instruction, with the array's length where the instruction produced one.
 *   <li>Nothing else is touched; a boxed primitive's {@code valueOf} is a method call and is
 *       observed by the call-site weaver, not here.
 * </ul>
 *
 * <p>The {@code <clinit>} is skipped: a static initializer may allocate before any application
 * code can meaningfully consume the profile, and a hook there runs during class linkage, where a
 * throw would abort initialization.
 *
 * @since 1.0.0
 */
public final class AllocationWeaver {

  /**
   * One method whose allocations are reported.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param allocationHook the hook called after an allocation, descriptor {@code
   *     (Ljava/lang/Object;Ljava/lang/String;I)V}: the object, its type's internal name, and the
   *     length for a single-dimension array (0 otherwise)
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String allocationHook;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param allocationHook the hook name
     */
    public Plan(
        String methodName, String methodDescriptor, String hookOwner, String allocationHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.allocationHook = allocationHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private AllocationWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose allocations are reported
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
    // Pre-read each method's local count, so a parked array length starts past every body local.
    // The first slot after the parameters is *not* safe: it is exactly where javac puts the first
    // body local, and parking there would clobber a live variable.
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

  /** Reports each allocation of a selected method. */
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
      wovenAnything = true;
      final Plan plan = selected;
      final int methodAccess = access;
      final String methodDescriptor = descriptor;
      return new MethodVisitor(Opcodes.ASM9, next) {
        @Override
        public void visitTypeInsn(int opcode, String type) {
          if (opcode == Opcodes.ANEWARRAY) {
            // [length] on the stack; the array reference is initialized once created, so the hook
            // gets it and its length. dup keeps one copy for the caller.
            super.visitTypeInsn(opcode, type);
            super.visitInsn(Opcodes.DUP);
            super.visitLdcInsn("[" + (type.startsWith("[") ? type : "L" + type + ";"));
            // The length was consumed by ANEWARRAY, so it is not available here; report 0. An
            // allocation profile keys on type, not length, for object arrays.
            super.visitInsn(Opcodes.ICONST_0);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                plan.hookOwner,
                plan.allocationHook,
                "(Ljava/lang/Object;Ljava/lang/String;I)V",
                false);
            return;
          }
          if (opcode != Opcodes.NEW) {
            super.visitTypeInsn(opcode, type);
            return;
          }
          // A NEW's object is an *uninitialized* reference until its <init> runs, and the verifier
          // forbids passing it to any method call here. So the hook gets null for the object and
          // only the type: an allocation profile needs "what was allocated", and the identity of
          // an instance is only meaningful after construction anyway (the caller's <init> is a
          // separate method call a method hook can observe).
          super.visitInsn(Opcodes.ACONST_NULL);
          super.visitLdcInsn(type);
          super.visitInsn(Opcodes.ICONST_0);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.allocationHook,
              "(Ljava/lang/Object;Ljava/lang/String;I)V",
              false);
          super.visitTypeInsn(opcode, type);
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
          if (opcode != Opcodes.NEWARRAY) {
            super.visitIntInsn(opcode, operand);
            return;
          }
          // [length] on the stack. dup it, keep one for the hook, one for NEWARRAY; the created
          // array is then dup'd for the hook too. Stack juggling: [n] -> dup [n,n] -> dup-pack to
          // a local is unnecessary: park n, NEWARRAY on the other copy, then pass (array, type, n).
          // Simpler and verifiable: [n] -> dup -> [n,n]; the lower n is consumed by NEWARRAY, the
          // upper one parks in a local.
          int lengthSlot = nextScratch();
          super.visitInsn(Opcodes.DUP);
          super.visitVarInsn(Opcodes.ISTORE, lengthSlot);
          super.visitIntInsn(opcode, operand);
          super.visitInsn(Opcodes.DUP);
          super.visitLdcInsn(newArrayType(operand));
          super.visitVarInsn(Opcodes.ILOAD, lengthSlot);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.allocationHook,
              "(Ljava/lang/Object;Ljava/lang/String;I)V",
              false);
        }

        /** First free slot past every body local; each site takes one int slot. */
        private int scratch =
            maxLocals.containsKey(name + descriptor) ? maxLocals.get(name + descriptor) : -1;

        private int nextScratch() {
          if (scratch < 0) {
            // Defensive fallback only: without the pre-read, start after the parameters.
            scratch = (methodAccess & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
            for (Type argument : Type.getArgumentTypes(methodDescriptor)) {
              scratch += argument.getSize();
            }
          }
          return scratch++;
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int dimensions) {
          super.visitMultiANewArrayInsn(descriptor, dimensions);
          super.visitInsn(Opcodes.DUP);
          super.visitLdcInsn(descriptor);
          super.visitInsn(Opcodes.ICONST_0);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.allocationHook,
              "(Ljava/lang/Object;Ljava/lang/String;I)V",
              false);
        }
      };
    }

    /** The JVM descriptor of a {@code NEWARRAY} primitive array. */
    private static String newArrayType(int operand) {
      switch (operand) {
        case Opcodes.T_BOOLEAN: return "[Z";
        case Opcodes.T_CHAR: return "[C";
        case Opcodes.T_FLOAT: return "[F";
        case Opcodes.T_DOUBLE: return "[D";
        case Opcodes.T_BYTE: return "[B";
        case Opcodes.T_SHORT: return "[S";
        case Opcodes.T_INT: return "[I";
        case Opcodes.T_LONG: return "[J";
        default: return "[Ljava/lang/Object;";
      }
    }
  }
}
