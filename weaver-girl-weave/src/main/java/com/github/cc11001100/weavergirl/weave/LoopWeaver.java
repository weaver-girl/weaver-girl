package com.github.cc11001100.weavergirl.weave;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Observes the back-edges of a selected method — the jumps that close a loop.
 *
 * <p>A loop is not a declared construct in bytecode; it is a jump whose target label has already
 * been passed. A pure-ASM pass knows exactly that: it records every label it visits and, at each
 * jump whose target is a visited label, reports the loop's re-entry. The report is stack-neutral
 * and sits immediately before the jump, so the branch itself is unchanged.
 *
 * <p>This is the primitive behind loop-profiling, iteration counting, and an "is this what is
 * spinning?" diagnostic: a method that reports no back-edges cannot loop. It sees {@code for},
 * {@code while}, {@code do/while}, a labeled {@code continue}, and a hand-written {@code goto}
 * alike, because it keys on the instruction, not on source syntax.
 *
 * <p>{@code <clinit>} is skipped: reporting during class linkage is neither useful nor safe. Switch
 * tables are not treated as loops here; a jump through {@code tableswitch}/{@code lookupswitch} is a
 * multi-target dispatch whose backward edges are already visible at the labels it re-enters.
 *
 * @since 1.0.0
 */
public final class LoopWeaver {

  /**
   * One method whose loop back-edges are reported.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param loopHook the hook called before a back-edge, descriptor {@code (Ljava/lang/String;I)V}:
   *     the method name and a per-method back-edge site index
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String loopHook;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param loopHook the hook name
     */
    public Plan(String methodName, String methodDescriptor, String hookOwner, String loopHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.loopHook = loopHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private LoopWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose back-edges are reported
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
    reader.accept(adapter, ClassReader.EXPAND_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Reports each backward jump of a selected method. */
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
      final Plan plan = selected;
      final String methodName = name;
      return new MethodVisitor(Opcodes.ASM9, next) {
        /** Labels already passed in bytecode order; a jump to one of them goes backwards. */
        private final Set<Label> visited =
            Collections.newSetFromMap(new IdentityHashMap<Label, Boolean>());

        private int sites;

        @Override
        public void visitLabel(Label label) {
          visited.add(label);
          super.visitLabel(label);
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
          if (visited.contains(label)) {
            wovenAnything = true;
            super.visitLdcInsn(methodName);
            super.visitLdcInsn(sites++);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                plan.hookOwner,
                plan.loopHook,
                "(Ljava/lang/String;I)V",
                false);
          }
          super.visitJumpInsn(opcode, label);
        }
      };
    }
  }
}
