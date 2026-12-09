package com.github.cc11001100.weavergirl.weave;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Observes a caught exception <em>inside</em> its own {@code catch} block.
 *
 * <p>This is the capability a method-exit hook cannot provide. An exit hook sees an exception only
 * when it leaves the method; a caught-and-handled exception never leaves, so it is invisible there.
 * Bytecode is the only layer that can see it: the JVM enters a handler with the caught exception on
 * the operand stack, and a pure-ASM pass can insert a report at that exactly-known point.
 *
 * <p>Each exception-table entry with a non-null type ({@code catch (SomeType e)}) is instrumented
 * once at its handler label. The hook receives the actual caught throwable and the declared type
 * (an internal name; for a multi-catch the entry's own type). A {@code finally} handler (null type)
 * is left alone: the same label can be reached by the normal-completion path, where no exception is
 * on the stack.
 *
 * <p>The injected sequence is stack-neutral: the handler's exception reference is duplicated for
 * the report and the original is left for the handler body.
 *
 * @since 1.0.0
 */
public final class CatchWeaver {

  /**
   * One method whose catch handlers are reported.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param catchHook the hook called at handler entry, descriptor {@code
   *     (Ljava/lang/Object;Ljava/lang/String;)V}: the caught exception and the handler's declared
   *     type's internal name. The first parameter is {@code Object}, not {@code Throwable}: a
   *     multi-catch shares one handler between unrelated catch types, and the frame ASM computes at
   *     that shared label is {@code Object}.
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String catchHook;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param catchHook the hook name
     */
    public Plan(
        String methodName, String methodDescriptor, String hookOwner, String catchHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.catchHook = catchHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private CatchWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose catch handlers are reported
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

  /** Reports every typed handler entry of a selected method once. */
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
      return new MethodVisitor(Opcodes.ASM9, next) {
        /** A handler label to the declared type its entry catches (null type = finally, skipped). */
        private final Map<Label, String> handlerTypes = new IdentityHashMap<>();

        private final Set<Label> reported =
            Collections.newSetFromMap(new IdentityHashMap<Label, Boolean>());

        @Override
        public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
          if (type != null && !handlerTypes.containsKey(handler)) {
            handlerTypes.put(handler, type);
          }
          super.visitTryCatchBlock(start, end, handler, type);
        }

        @Override
        public void visitLabel(Label label) {
          super.visitLabel(label);
          String declaredType = handlerTypes.get(label);
          if (declaredType == null || !reported.add(label)) {
            return;
          }
          // Handler entry leaves exactly one reference (the caught exception) on the stack. Duplicate
          // it for the report and leave the original for the handler body.
          super.visitInsn(Opcodes.DUP);
          super.visitLdcInsn(declaredType);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.catchHook,
              "(Ljava/lang/Object;Ljava/lang/String;)V",
              false);
        }
      };
    }
  }
}
