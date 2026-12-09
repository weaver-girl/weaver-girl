package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Observes the {@code ldc} class constants a selected method loads.
 *
 * <p>{@link ConstantWeaver} routes string literals through a hook and deliberately leaves a class
 * constant alone: a {@code ldc java/lang/String.class} is a {@code Type} constant, not a string, and
 * rewriting it would change linkage semantics. But that instruction is exactly how a method says "I
 * touch this class" — a class literal for reflection, an annotation value, a bootstrap argument.
 * This weaver reports it read-only: the method name and the constant's JVM descriptor ({@code
 * Ljava/lang/String;} for a class, {@code [I} for an array, {@code ()V} for a {@code MethodType}
 * constant).
 *
 * <p>The report runs before the original {@code ldc}, so the constant still lands on the stack and
 * the caller sees the same {@code Class} object. The hook cannot replace it.
 *
 * @since 1.0.0
 */
public final class ClassConstantWeaver {

  /**
   * One method whose class constants are reported.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param classHook the hook called before each class constant is pushed, descriptor {@code
   *     (Ljava/lang/String;Ljava/lang/String;)V}: the method name and the constant's descriptor
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String classHook;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param classHook the hook name
     */
    public Plan(String methodName, String methodDescriptor, String hookOwner, String classHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.classHook = classHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private ClassConstantWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose class constants are reported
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
    // EXPAND_FRAMES so the writer rebuilds a consistent StackMapTable after the report call.
    reader.accept(adapter, ClassReader.EXPAND_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Reports each class constant a selected method loads. */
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
        @Override
        public void visitLdcInsn(Object value) {
          if (value instanceof Type) {
            wovenAnything = true;
            super.visitLdcInsn(methodName);
            super.visitLdcInsn(((Type) value).getDescriptor());
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                plan.hookOwner,
                plan.classHook,
                "(Ljava/lang/String;Ljava/lang/String;)V",
                false);
          }
          // The report is stack-neutral; the original constant is still pushed.
          super.visitLdcInsn(value);
        }
      };
    }
  }
}
