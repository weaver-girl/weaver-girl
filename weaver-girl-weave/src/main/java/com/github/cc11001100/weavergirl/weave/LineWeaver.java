package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Reports every source line a selected method executes.
 *
 * <p>This is jvm-sandbox's {@code LINE} event: a hook fires each time control reaches a new source
 * line inside the method. It is the primitive behind code coverage, dead-code detection, and a
 * trace that shows which branch actually ran.
 *
 * <p>The line number comes from the class file's {@code LineNumberTable}, so a class compiled
 * without debug information produces no events — there is nothing to report but an unknown number,
 * and silently inventing one would make every consumer wrong in the same way.
 *
 * <p>The hook receives the line number and is expected to be cheap: it runs once per distinct line
 * reached, which for a loop body is once per iteration.
 *
 * @since 1.0.0
 */
public final class LineWeaver {

  /**
   * One method to report lines for.
   *
   * @param methodName the method's name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param lineHook the hook method's name, taking an {@code int} line number
   * @param hookAcceptsMethodName whether the hook is {@code (String,int)V} (the method's name, then
   *     the line) rather than {@code (int)V}
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String lineHook;
    private final boolean hookAcceptsMethodName;

    /**
     * Creates a plan whose hook is {@code (int)V}.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param lineHook the line hook name
     */
    public Plan(
        String methodName, String methodDescriptor, String hookOwner, String lineHook) {
      this(methodName, methodDescriptor, hookOwner, lineHook, false);
    }

    /**
     * Creates a plan with an explicit hook signature.
     *
     * <p>A consumer that also needs the method — an instruction probe, which receives one flat
     * event stream for a whole class — asks for the {@code (String,int)V} form; the line number
     * alone says where in the class but not in which method.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param lineHook the line hook name
     * @param hookAcceptsMethodName whether the hook takes the method name before the line
     * @since 1.1.0
     */
    public Plan(
        String methodName,
        String methodDescriptor,
        String hookOwner,
        String lineHook,
        boolean hookAcceptsMethodName) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.lineHook = lineHook;
      this.hookAcceptsMethodName = hookAcceptsMethodName;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private LineWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods to report lines for
   * @return the rewritten bytes; unchanged when nothing matched or no line table exists
   */
  public static byte[] weave(byte[] classFile, List<Plan> plans) {
    if (plans == null || plans.isEmpty()) {
      return classFile;
    }
    // Expanded frames so the writer can rebuild a consistent StackMapTable after the inserted
    // calls, which are not represented in the original frames.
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

  /** Emits the hook call at each line-table entry of a selected method. */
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
      final Plan selected;
      Plan found = null;
      for (int i = 0; i < plans.size(); i++) {
        if (plans.get(i).selects(name, descriptor)) {
          found = plans.get(i);
          break;
        }
      }
      selected = found;
      if (selected == null) {
        return next;
      }
      wovenAnything = true;
      final boolean withMethod = selected.hookAcceptsMethodName;
      final String methodName = name;
      return new MethodVisitor(Opcodes.ASM9, next) {
        /** The line the previous hook call was emitted for, so a repeated line is not re-reported. */
        private int lastReportedLine = -1;

        @Override
        public void visitLineNumber(int line, Label start) {
          super.visitLineNumber(line, start);
          // A line whose number the compiler repeats (a loop, a ternary) would otherwise report
          // once per bytecode offset that maps to it; one report per distinct line keeps the
          // event meaningful.
          if (line == lastReportedLine) {
            return;
          }
          lastReportedLine = line;
          if (withMethod) {
            super.visitLdcInsn(methodName);
          }
          super.visitLdcInsn(line);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              selected.hookOwner,
              selected.lineHook,
              withMethod ? "(Ljava/lang/String;I)V" : "(I)V",
              false);
        }
      };
    }
  }
}
