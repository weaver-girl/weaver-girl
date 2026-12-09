package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Adds fields and methods to an existing class, the way Byte Buddy's {@code defineField} and
 * {@code defineMethod} do.
 *
 * <p>This is the engine's structural counterpart to {@link IntroductionWeaver}: that one adds an
 * interface and its delegating methods, this one adds a member of the caller's choosing. Together
 * they cover the two reasons a weaving library has to change a class's shape.
 *
 * <p><strong>Only a class being defined can gain members.</strong> The JVM fixes a class's shape
 * when it is loaded, so a member cannot be added to a loaded class by retransform — the definition
 * path in {@link SelfTransformer} is the only place these apply.
 *
 * <p>A member the class already declares is left alone: redefining it would be a semantic change,
 * not an addition, and the engine does not silently overwrite what a class already has.
 *
 * @since 1.0.0
 */
public final class MemberAddition {

  /**
   * One field to add.
   *
   * @param name the field's name
   * @param fieldType the field's type
   * @param isStatic whether the field is static
   * @param initialValue a boxed value to store into the field's constant attribute, or null to
   *     leave it at the type's default
   */
  public static final class FieldPlan {
    private final String name;
    private final Class<?> fieldType;
    private final boolean isStatic;
    private final Object initialValue;

    /**
     * Creates a field plan.
     *
     * @param name the field name
     * @param fieldType the field type
     * @param isStatic whether it is static
     * @param initialValue a constant to initialise it with, or null
     */
    public FieldPlan(String name, Class<?> fieldType, boolean isStatic, Object initialValue) {
      this.name = name;
      this.fieldType = fieldType;
      this.isStatic = isStatic;
      this.initialValue = initialValue;
    }
  }

  /**
   * One method to add: its name, descriptor and a body that returns a constant or the type default.
   *
   * <p>A general bytecode body is out of scope here — a caller that needs one weaves a real method
   * through the advice path instead. What this covers is the shape most generated methods take:
   * a field holder, a stub, a marker.
   *
   * @param name the method's name
   * @param returnType the method's return type
   * @param parameterTypes the method's parameter types
   * @param isStatic whether the method is static
   * @param returnedValue a boxed constant to return, or null for the type's default
   */
  public static final class MethodPlan {
    private final String name;
    private final Class<?> returnType;
    private final Class<?>[] parameterTypes;
    private final boolean isStatic;
    private final Object returnedValue;

    /**
     * Creates a method plan.
     *
     * @param name the method name
     * @param returnType the return type
     * @param parameterTypes the parameter types, or null for none
     * @param isStatic whether it is static
     * @param returnedValue a constant to return, or null
     */
    public MethodPlan(
        String name,
        Class<?> returnType,
        Class<?>[] parameterTypes,
        boolean isStatic,
        Object returnedValue) {
      this.name = name;
      this.returnType = returnType;
      this.parameterTypes = parameterTypes == null ? new Class<?>[0] : parameterTypes;
      this.isStatic = isStatic;
      this.returnedValue = returnedValue;
    }
  }

  private MemberAddition() {}

  /**
   * Adds the planned members to {@code classFile}.
   *
   * @param classFile the original bytes
   * @param fields fields to add
   * @param methods methods to add
   * @return the rewritten bytes
   */
  public static byte[] add(
      byte[] classFile, List<FieldPlan> fields, List<MethodPlan> methods) {
    boolean noFields = fields == null || fields.isEmpty();
    boolean noMethods = methods == null || methods.isEmpty();
    if (noFields && noMethods) {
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
    Adapter adapter =
        new Adapter(writer, noFields ? java.util.Collections.emptyList() : fields,
            noMethods ? java.util.Collections.emptyList() : methods);
    reader.accept(adapter, ClassReader.SKIP_FRAMES);
    return adapter.addedAnything ? writer.toByteArray() : classFile;
  }

  /** Records what the class already has, then adds the planned members in {@code visitEnd}. */
  private static final class Adapter extends ClassVisitor {
    private final List<FieldPlan> fields;
    private final List<MethodPlan> methods;
    private final java.util.Set<String> existingFields = new java.util.HashSet<>();
    private final java.util.Set<String> existingMethods = new java.util.HashSet<>();
    private String owner;
    boolean addedAnything;

    Adapter(ClassVisitor next, List<FieldPlan> fields, List<MethodPlan> methods) {
      super(Opcodes.ASM9, next);
      this.fields = fields;
      this.methods = methods;
    }

    @Override
    public void visit(
        int version, int access, String name, String sig, String sup, String[] itf) {
      this.owner = name;
      super.visit(version, access, name, sig, sup, itf);
    }

    @Override
    public FieldVisitor visitField(
        int access, String name, String descriptor, String signature, Object value) {
      existingFields.add(name);
      return super.visitField(access, name, descriptor, signature, value);
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      existingMethods.add(name + descriptor);
      return super.visitMethod(access, name, descriptor, signature, exceptions);
    }

    @Override
    public void visitEnd() {
      for (FieldPlan plan : fields) {
        if (existingFields.contains(plan.name)) {
          continue;
        }
        int access = Opcodes.ACC_PUBLIC | (plan.isStatic ? Opcodes.ACC_STATIC : 0);
        // The ConstantValue attribute only applies to a static field; an instance field's initial
        // value would need a constructor prologue, which is a different (and much more invasive)
        // rewrite than adding a member. An instance field is therefore added at its default.
        Object constant = plan.isStatic ? plan.initialValue : null;
        FieldVisitor fieldVisitor =
            super.visitField(access, plan.name, Type.getDescriptor(plan.fieldType), null, constant);
        if (fieldVisitor != null) {
          fieldVisitor.visitEnd();
        }
        addedAnything = true;
      }
      for (MethodPlan plan : methods) {
        String descriptor = descriptorOf(plan);
        if (existingMethods.contains(plan.name + descriptor)) {
          continue;
        }
        emitMethod(plan, descriptor);
        addedAnything = true;
      }
      super.visitEnd();
    }

    /** Emits one added method whose body returns the planned constant or the type default. */
    private void emitMethod(MethodPlan plan, String descriptor) {
      int access =
          Opcodes.ACC_PUBLIC
              | (plan.isStatic ? Opcodes.ACC_STATIC : 0)
              | (Type.getArgumentTypes(descriptor).length == 0 ? 0 : 0);
      MethodVisitor mv = super.visitMethod(access, plan.name, descriptor, null, null);
      if (mv == null) {
        return;
      }
      mv.visitCode();
      Type returnType = Type.getReturnType(descriptor);
      if (returnType.getSort() == Type.VOID) {
        mv.visitInsn(Opcodes.RETURN);
      } else if (plan.returnedValue == null) {
        pushDefault(mv, returnType);
        mv.visitInsn(returnType.getOpcode(Opcodes.IRETURN));
      } else {
        pushConstant(mv, returnType, plan.returnedValue);
        mv.visitInsn(returnType.getOpcode(Opcodes.IRETURN));
      }
      mv.visitMaxs(0, 0);
      mv.visitEnd();
    }

    private static String descriptorOf(MethodPlan plan) {
      StringBuilder out = new StringBuilder("(");
      for (Class<?> parameter : plan.parameterTypes) {
        out.append(Type.getDescriptor(parameter));
      }
      return out.append(')').append(Type.getDescriptor(plan.returnType)).toString();
    }

    /** Pushes the type's zero/null. */
    private static void pushDefault(MethodVisitor mv, Type returnType) {
      switch (returnType.getSort()) {
        case Type.LONG:
          mv.visitInsn(Opcodes.LCONST_0);
          return;
        case Type.FLOAT:
          mv.visitInsn(Opcodes.FCONST_0);
          return;
        case Type.DOUBLE:
          mv.visitInsn(Opcodes.DCONST_0);
          return;
        case Type.OBJECT:
        case Type.ARRAY:
          mv.visitInsn(Opcodes.ACONST_NULL);
          return;
        default:
          mv.visitInsn(Opcodes.ICONST_0);
      }
    }

    /** Pushes the constant, narrowed to the declared return type. */
    private static void pushConstant(MethodVisitor mv, Type returnType, Object value) {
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
      } else if (value instanceof Float || value instanceof Double) {
        mv.visitLdcInsn(value);
      } else if (value instanceof Boolean) {
        mv.visitInsn(((Boolean) value) ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
      } else {
        mv.visitLdcInsn(value.toString());
      }
    }
  }
}
