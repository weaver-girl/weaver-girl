package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Observes the key a {@code tableswitch} / {@code lookupswitch} dispatches on.
 *
 * <p>A switch is a single instruction with many successors; it is where an enum dispatch, a
 * string hash switch, or a state machine decides its next path. Neither a method hook nor a
 * call-site hook can see the decision. A pure-ASM pass can: the key is on the operand stack before
 * the instruction. This weaver parks the key, reports it, restores it, then lets the original switch
 * run unchanged.
 *
 * <p>The site index distinguishes multiple switches in one method, so a consumer can tell a nested
 * dispatch apart from a retried one.
 *
 * <p>An optional second hook reports which arm actually ran. After the key report the switch is
 * rewritten so each case (and the default) jumps to a local trampoline that reports the arm's index
 * and then {@code GOTO}s the original target. The trampoline is stack-neutral and the switch has no
 * fall-through, so control flow is unchanged. The arm index is the position in the switch's jump
 * table (0-based; the key is already known from the first hook), and {@code -1} means the default
 * arm. This is the multi-way counterpart of {@code BranchWeaver}'s taken/not-taken report.
 *
 * @since 1.0.0
 */
public final class SwitchWeaver {

  /**
   * One method whose switch keys are reported.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param switchHook the hook called before the switch, descriptor {@code
   *     (Ljava/lang/String;II)V}: the method name, the per-method switch site index, and the key
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String switchHook;
    private final String caseHook;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param switchHook the hook name
     */
    public Plan(String methodName, String methodDescriptor, String hookOwner, String switchHook) {
      this(methodName, methodDescriptor, hookOwner, switchHook, null);
    }

    /**
     * Creates a plan, optionally reporting which switch arm ran.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param switchHook the hook name
     * @param caseHook the hook called after the dispatch, or null. Descriptor {@code
     *     (Ljava/lang/String;II)V}: the method name, the per-method switch site index, and the arm
     *     index (0-based position in the switch's jump table; {@code -1} for the default arm)
     */
    public Plan(
        String methodName,
        String methodDescriptor,
        String hookOwner,
        String switchHook,
        String caseHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.switchHook = switchHook;
      this.caseHook = caseHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private SwitchWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose switches are reported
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
    // Pre-read each method's local count, so the switch key is parked past every body local. The
    // first slot after the parameters is where javac puts the first body local.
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

  /** Reports every switch dispatch of a selected method. */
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
      final String methodName = name;
      // A scratch local past every body local; each switch reuses it (reports do not nest).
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
        private int sites;

        @Override
        public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
          int site = emitReport();
          if (plan.caseHook == null || dflt == null || hasNullLabel(labels)) {
            super.visitTableSwitchInsn(min, max, dflt, labels);
            return;
          }
          Label caseDefault = new Label();
          Label[] cases = new Label[labels.length];
          for (int i = 0; i < cases.length; i++) {
            cases[i] = new Label();
          }
          super.visitTableSwitchInsn(min, max, caseDefault, cases);
          emitTrampoline(caseDefault, site, -1, dflt);
          for (int i = 0; i < cases.length; i++) {
            emitTrampoline(cases[i], site, i, labels[i]);
          }
        }

        @Override
        public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
          int site = emitReport();
          if (plan.caseHook == null || dflt == null || hasNullLabel(labels)) {
            super.visitLookupSwitchInsn(dflt, keys, labels);
            return;
          }
          Label caseDefault = new Label();
          Label[] cases = new Label[labels.length];
          for (int i = 0; i < cases.length; i++) {
            cases[i] = new Label();
          }
          super.visitLookupSwitchInsn(caseDefault, keys, cases);
          emitTrampoline(caseDefault, site, -1, dflt);
          for (int i = 0; i < cases.length; i++) {
            emitTrampoline(cases[i], site, i, labels[i]);
          }
        }

        /** [key] -> park -> [method, site, key] report -> [key]. Returns the site index. */
        private int emitReport() {
          wovenAnything = true;
          int site = sites++;
          super.visitVarInsn(Opcodes.ISTORE, temp);
          super.visitLdcInsn(methodName);
          super.visitLdcInsn(site);
          super.visitVarInsn(Opcodes.ILOAD, temp);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.switchHook,
              "(Ljava/lang/String;II)V",
              false);
          super.visitVarInsn(Opcodes.ILOAD, temp);
          return site;
        }

        /** [arm index, then jump to the original target] — stack-neutral, reached from the switch. */
        private void emitTrampoline(Label arm, int site, int index, Label target) {
          super.visitLabel(arm);
          super.visitLdcInsn(methodName);
          super.visitLdcInsn(site);
          super.visitLdcInsn(index);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.caseHook,
              "(Ljava/lang/String;II)V",
              false);
          super.visitJumpInsn(Opcodes.GOTO, target);
        }

        private boolean hasNullLabel(Label[] labels) {
          for (Label label : labels) {
            if (label == null) {
              return true;
            }
          }
          return false;
        }
      };
    }
  }
}
