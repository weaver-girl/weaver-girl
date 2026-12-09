package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Reports the outcome of every conditional branch a selected method executes.
 *
 * <p>A method-level hook sees a method enter and leave; it cannot see which way an individual
 * {@code if} went. This weaver rewrites each conditional jump into a two-way report: the fall-through
 * path and the taken path each call the same hook with a site number, the opcode, and whether the
 * branch was taken. The original control flow resumes unchanged — the taken path jumps to the
 * original target after reporting. This is a pure bytecode capability (jvm-sandbox and Byte Buddy
 * have no equivalent), and it is the primitive behind branch coverage, "why did this method take
 * that path", and a decision trace.
 *
 * <p>Only the conditional opcodes are rewritten ({@code IFEQ} … {@code IF_ACMPNE}, {@code IFNULL},
 * {@code IFNONNULL}); an unconditional {@code GOTO} has no outcome to report. The inserted code is
 * stack-neutral: at the branch point the operands have already been popped by the rewritten jump,
 * so both report paths start from the same stack the original target expects.
 *
 * <p>{@code <clinit>} is skipped: a static initializer runs during class linkage, and a hook there
 * could turn a linkage error into an {@code ExceptionInInitializerError}.
 *
 * @since 1.0.0
 */
public final class BranchWeaver {

  /**
   * One method whose conditional branches are reported.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param branchHook the hook called for each branch, descriptor {@code
   *     (Ljava/lang/String;III)V}: the method name, the site number in instruction order, the JVM
   *     opcode, and 1 when the branch was taken or 0 for the fall-through path
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String branchHook;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param branchHook the hook name
     */
    public Plan(
        String methodName, String methodDescriptor, String hookOwner, String branchHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.branchHook = branchHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private BranchWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose branches are reported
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
    // EXPAND_FRAMES so the writer rebuilds a consistent StackMapTable after the two-way split.
    reader.accept(adapter, ClassReader.EXPAND_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Splits each conditional jump into a reported fall-through and a reported taken path. */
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
      final String methodName = name;
      return new MethodVisitor(Opcodes.ASM9, next) {
        private int sites;

        @Override
        public void visitJumpInsn(int opcode, Label target) {
          if (!isConditional(opcode)) {
            super.visitJumpInsn(opcode, target);
            return;
          }
          // The original jump becomes a jump to a local trampoline, so the taken path can report
          // before resuming. The operands were on the stack; this jump consumes them exactly as the
          // original would, leaving the fall-through stack equal to the one `target` expects.
          final int site = sites++;
          Label trampoline = new Label();
          Label after = new Label();
          super.visitJumpInsn(opcode, trampoline);

          // Fall-through: the branch was not taken.
          report(site, opcode, 0);
          super.visitJumpInsn(Opcodes.GOTO, after);

          // Taken: report, then resume the original destination.
          super.visitLabel(trampoline);
          report(site, opcode, 1);
          super.visitJumpInsn(Opcodes.GOTO, target);

          super.visitLabel(after);
        }

        private void report(int site, int opcode, int taken) {
          super.visitLdcInsn(methodName);
          super.visitLdcInsn(site);
          super.visitLdcInsn(opcode);
          super.visitLdcInsn(taken);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.branchHook,
              "(Ljava/lang/String;III)V",
              false);
        }
      };
    }
  }

  /** Whether the opcode is a conditional branch (a jump with two outcomes). */
  static boolean isConditional(int opcode) {
    switch (opcode) {
      case Opcodes.IFEQ:
      case Opcodes.IFNE:
      case Opcodes.IFLT:
      case Opcodes.IFGE:
      case Opcodes.IFGT:
      case Opcodes.IFLE:
      case Opcodes.IF_ICMPEQ:
      case Opcodes.IF_ICMPNE:
      case Opcodes.IF_ICMPLT:
      case Opcodes.IF_ICMPGE:
      case Opcodes.IF_ICMPGT:
      case Opcodes.IF_ICMPLE:
      case Opcodes.IF_ACMPEQ:
      case Opcodes.IF_ACMPNE:
      case Opcodes.IFNULL:
      case Opcodes.IFNONNULL:
        return true;
      default:
        return false;
    }
  }
}
