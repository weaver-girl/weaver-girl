package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Rewrites every string constant a selected method loads, routing it through a hook that may
 * return a replacement.
 *
 * <p>This is the primitive behind debugging hints and a plain "what constants does this method
 * use" product: at compile time, each string literal is a single {@code LDC} instruction, and
 * nothing else reads it. Intercepting that instruction is a pure bytecode capability — it works
 * with no debug information, no reflection, and no framework cooperation. jvm-sandbox has no
 * equivalent (it watches method events, not constants).
 *
 * <p>Two shapes are handled:
 *
 * <ul>
 *   <li>{@code ldc "text"} — the literal is handed to {@code hook(String)String}; a non-null answer
 *       replaces it.
 *   <li>{@code ldc classConstant} (a {@code Class} or {@code MethodType} constant) is left alone:
 *       rewriting it would change linkage semantics, which is not a hook's job.
 * </ul>
 *
 * <p>A method that declares an inline constant with {@code LDC} for a {@code long}/{@code
 * double}/{@code float}/{@code int} is not a string and is untouched; a switch table's keys are
 * not string constants either.
 *
 * @since 1.0.0
 */
public final class ConstantWeaver {

  /**
   * One method whose string constants are routed through a hook.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param stringHook the hook called for each string literal, descriptor {@code
   *     (Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;}
   *     where the arguments are owner, method, descriptor, literal, in that order
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String stringHook;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param stringHook the hook name
     */
    public Plan(String methodName, String methodDescriptor, String hookOwner, String stringHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.stringHook = stringHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private ConstantWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose string constants are routed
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
    // EXPAND_FRAMES so the writer rebuilds a consistent StackMapTable after the inserted call;
    // the replacement is stack-neutral (one String popped, one String pushed).
    reader.accept(adapter, ClassReader.EXPAND_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Replaces each string LDC of a selected method with a hook call. */
  private static final class Adapter extends ClassVisitor {
    private final List<Plan> plans;
    private String owner = "";
    boolean wovenAnything;

    Adapter(ClassVisitor next, List<Plan> plans) {
      super(Opcodes.ASM9, next);
      this.plans = plans;
    }

    @Override
    public void visit(
        int version, int access, String name, String signature, String superName, String[] itf) {
      this.owner = name;
      super.visit(version, access, name, signature, superName, itf);
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);
      if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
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
      final String methodDescriptor = descriptor;
      final String classInternalName = owner;
      return new MethodVisitor(Opcodes.ASM9, next) {
        @Override
        public void visitLdcInsn(Object value) {
          if (!(value instanceof String)) {
            // A long/double/float/int literal or a Class/MethodType constant is not rewritten:
            // the first is not a string, the second would change linkage semantics.
            super.visitLdcInsn(value);
            return;
          }
          // readonly handler(owner, method, descriptor, literal) -> replacement
          super.visitLdcInsn(classInternalName);
          super.visitLdcInsn(methodName);
          super.visitLdcInsn(methodDescriptor);
          super.visitLdcInsn(value);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.stringHook,
              "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)"
                  + "Ljava/lang/String;",
              false);
          // The hook answers the literal it wants in place; the contract is total — it must not
          // answer null, because a null where a literal was would change the caller's semantics.
          // See the hook's javadoc in the hook holder.
        }
      };
    }
  }
}
