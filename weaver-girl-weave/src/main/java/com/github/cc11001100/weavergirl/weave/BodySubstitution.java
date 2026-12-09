package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Replaces a method's body with one of a few fixed implementations.
 *
 * <p>Byte Buddy's {@code FixedValue} and {@code FieldAccessor} are implementation-shaping tools: a
 * generated or woven method answers a constant, or reads/writes a field, without a delegation hop.
 * This is the engine's small version of the same, for the cases a hook base actually needs — a
 * probe class in a test, a stub a plugin substitutes, a generated accessor.
 *
 * <p>Only methods the class already declares can be replaced; adding a method is
 * {@link IntroductionWeaver}'s job. A plan that selects a method the class does not declare is
 * ignored, never guessed at.
 *
 * @since 1.0.0
 */
public final class BodySubstitution {

  /**
   * One method to replace and what its body should become.
   *
   * @param methodName the method to replace
   * @param methodDescriptor the method's JVM descriptor, or null for any signature of that name
   * @param body what the body should do
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final Body body;
    /** The constant for RETURN_VALUE, or the field name for READ_FIELD/WRITE_FIELD. */
    private final Object extra;

    Plan(String methodName, String methodDescriptor, Body body, Object extra) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.body = body;
      this.extra = extra;
    }

    Object extra() {
      return extra;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }

    String methodName() {
      return methodName;
    }

    String methodDescriptor() {
      return methodDescriptor;
    }

    Body body() {
      return body;
    }
  }

  /** What a replaced body does. */
  public enum Body {
    /** Return the value given to {@link #returning}. */
    RETURN_VALUE,
    /** Return the method's own type default (null, 0, false). */
    RETURN_DEFAULT,
    /** Return {@code this}. */
    RETURN_THIS,
    /** Do nothing (only valid for a void method). */
    NO_OP,
    /** Read a field and return it. */
    READ_FIELD,
    /** Write the sole argument to a field. */
    WRITE_FIELD
  }

  private BodySubstitution() {}

  /**
   * A body that returns {@code value}.
   *
   * @param methodName the method to replace
   * @param value the value to return, boxed as the method's returned wrapper type
   * @return the plan
   */
  public static Plan returning(String methodName, Object value) {
    return new Plan(methodName, null, Body.RETURN_VALUE, value);
  }

  /** A body that returns {@code value} for the given exact descriptor. */
  public static Plan returning(String methodName, String methodDescriptor, Object value) {
    return new Plan(methodName, methodDescriptor, Body.RETURN_VALUE, value);
  }

  /**
   * A body that returns the method's type default.
   *
   * @param methodName the method to replace
   * @return the plan
   */
  public static Plan returningDefault(String methodName) {
    return new Plan(methodName, null, Body.RETURN_DEFAULT, null);
  }

  /**
   * A body that returns {@code this}.
   *
   * @param methodName the method to replace
   * @return the plan
   */
  public static Plan returningThis(String methodName) {
    return new Plan(methodName, null, Body.RETURN_THIS, null);
  }

  /**
   * A body that does nothing.
   *
   * @param methodName the method to replace
   * @return the plan
   */
  public static Plan noOp(String methodName) {
    return new Plan(methodName, null, Body.NO_OP, null);
  }

  /**
   * A body that reads {@code fieldName} and returns it.
   *
   * @param methodName the accessor to replace
   * @param fieldName the field to read
   * @return the plan
   */
  public static Plan readingField(String methodName, String fieldName) {
    return new Plan(methodName, null, Body.READ_FIELD, fieldName);
  }

  /**
   * A body that stores its first argument into {@code fieldName}.
   *
   * @param methodName the accessor to replace
   * @param fieldName the field to write
   * @return the plan
   */
  public static Plan writingField(String methodName, String fieldName) {
    return new Plan(methodName, null, Body.WRITE_FIELD, fieldName);
  }

  /** A plan carrying its extra value (the constant, or the field name). */

  /**
   * Replace the planned bodies.
   *
   * @param classFile the original bytes
   * @param plans the methods to replace; an empty list returns the bytes unchanged
   * @return the rewritten bytes
   */
  public static byte[] substitute(byte[] classFile, List<Plan> plans) {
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
    reader.accept(adapter, ClassReader.SKIP_FRAMES);
    return adapter.substitutedAnything ? writer.toByteArray() : classFile;
  }

  /** Replaces the matching methods' bodies. */
  private static final class Adapter extends ClassVisitor {
    private final List<Plan> plans;
    private final java.util.List<Replacement> pending = new java.util.ArrayList<>();
    private String owner;
    boolean substitutedAnything;

    Adapter(ClassVisitor next, List<Plan> plans) {
      super(Opcodes.ASM9, next);
      this.plans = plans;
    }

    @Override
    public void visit(
        int version, int access, String name, String sig, String sup, String[] itf) {
      this.owner = name;
      super.visit(version, access, name, sig, sup, itf);
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      Plan plan = null;
      for (int i = 0; i < plans.size(); i++) {
        if (plans.get(i).selects(name, descriptor)) {
          plan = plans.get(i);
          break;
        }
      }
      MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);
      if (plan == null || (access & Opcodes.ACC_ABSTRACT) != 0) {
        return next;
      }
      substitutedAnything = true;
      pending.add(new Replacement(access, name, descriptor, plan, next));
      // A method visitor that swallows the original body: the class writer has already been told
      // this method exists, so returning null would leave it with no Code attribute at all.
      return new MethodVisitor(Opcodes.ASM9) {
        @Override
        public void visitCode() {}

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {}
      };
    }

    @Override
    public void visitEnd() {
      for (Replacement replacement : pending) {
        emit(replacement);
      }
      super.visitEnd();
    }

    /** Emits the substituted body for one method. */
    private void emit(Replacement replacement) {
      // `next` is the writer already bound to this method; emit the substituted body into it.
      MethodVisitor mv = replacement.original;
      mv.visitCode();
      Type returnType = Type.getReturnType(replacement.descriptor);
      switch (replacement.plan.body()) {
        case RETURN_VALUE:
          emitValue(mv, returnType, replacement.plan.extra());
          break;
        case RETURN_DEFAULT:
          emitDefault(mv, returnType);
          break;
        case RETURN_THIS:
          mv.visitVarInsn(Opcodes.ALOAD, 0);
          mv.visitInsn(Opcodes.ARETURN);
          break;
        case NO_OP:
          emitDefault(mv, returnType);
          break;
        case READ_FIELD:
          // The field's own descriptor, not the return type: reading an int field into a long-returning
          // accessor would have failed verification with the wrong descriptor.
          String fieldDescriptor = returnType.getDescriptor();
          mv.visitVarInsn(Opcodes.ALOAD, 0);
          mv.visitFieldInsn(
              Opcodes.GETFIELD, owner, (String) replacement.plan.extra(), fieldDescriptor);
          mv.visitInsn(returnType.getOpcode(Opcodes.IRETURN));
          break;
        case WRITE_FIELD:
          Type argumentType = Type.getArgumentTypes(replacement.descriptor)[0];
          mv.visitVarInsn(Opcodes.ALOAD, 0);
          mv.visitVarInsn(argumentType.getOpcode(Opcodes.ILOAD), 1);
          mv.visitFieldInsn(
              Opcodes.PUTFIELD, owner, (String) replacement.plan.extra(),
              argumentType.getDescriptor());
          mv.visitInsn(Opcodes.RETURN);
          break;
        default:
          emitDefault(mv, returnType);
      }
      mv.visitMaxs(0, 0);
      mv.visitEnd();
    }

    /** Pushes {@code value}, converted to the method's return type. */
    private void emitValue(MethodVisitor mv, Type returnType, Object value) {
      if (value == null) {
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);
        return;
      }
      // The constant is boxed as its own wrapper; unboxing to the declared primitive keeps a
      // substituted int-returning method returning an int rather than failing verification.
      if (value instanceof Integer) {
        mv.visitLdcInsn(value);
        if (returnType.getSort() == Type.LONG) {
          mv.visitInsn(Opcodes.I2L);
        }
      } else if (value instanceof Long) {
        mv.visitLdcInsn(value);
        if (returnType.getSort() == Type.INT) {
          mv.visitInsn(Opcodes.L2I);
        }
      } else if (value instanceof Float) {
        mv.visitLdcInsn(value);
      } else if (value instanceof Double) {
        mv.visitLdcInsn(value);
      } else if (value instanceof Boolean) {
        mv.visitInsn(((Boolean) value) ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
      } else {
        mv.visitLdcInsn(value.toString());
      }
      mv.visitInsn(returnType.getOpcode(Opcodes.IRETURN));
    }

    /** Pushes the type's zero/null and returns. */
    private void emitDefault(MethodVisitor mv, Type returnType) {
      switch (returnType.getSort()) {
        case Type.VOID:
          mv.visitInsn(Opcodes.RETURN);
          return;
        case Type.LONG:
          mv.visitInsn(Opcodes.LCONST_0);
          break;
        case Type.FLOAT:
          mv.visitInsn(Opcodes.FCONST_0);
          break;
        case Type.DOUBLE:
          mv.visitInsn(Opcodes.DCONST_0);
          break;
        case Type.OBJECT:
        case Type.ARRAY:
          mv.visitInsn(Opcodes.ACONST_NULL);
          break;
        default:
          mv.visitInsn(Opcodes.ICONST_0);
      }
      mv.visitInsn(returnType.getOpcode(Opcodes.IRETURN));
    }
  }

  /** One method waiting to have its replacement emitted after the class is visited. */
  private static final class Replacement {
    final int access;
    final String name;
    final String descriptor;
    final Plan plan;
    final MethodVisitor original;

    Replacement(int access, String name, String descriptor, Plan plan, MethodVisitor original) {
      this.access = access;
      this.name = name;
      this.descriptor = descriptor;
      this.plan = plan;
      this.original = original;
    }
  }
}
