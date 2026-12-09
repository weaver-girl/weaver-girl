package com.github.cc11001100.weavergirl.weave;

import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Adds interfaces to an existing class and generates a delegating method for each interface method.
 *
 * <p>This is the engine's introduction (mixin) support: a target class gains the interface and,
 * for every method that interface declares, a body that forwards to a delegate looked up per
 * instance. Written against ASM directly, for the same reason the rest of the engine is — the
 * emitter owns every instruction, including the interface addition that a weaving library's
 * plain-transform path forbids.
 *
 * <p><strong>Interfaces cannot be added to a class the JVM has already loaded.</strong> The
 * verifier's class hierarchy is fixed at definition time, so this only applies to a class as it is
 * being defined. The transformer therefore calls it from the definition path, never from
 * retransform.
 *
 * @since 1.0.0
 */
public final class IntroductionWeaver {

  /** The internal name of the runtime that resolves a target's delegate and forwards the call. */
  public static final String DELEGATE_HOLDER =
      "com/github/cc11001100/weavergirl/core/introduction/IntroductionDelegate";

  /** The delegating method's runtime entry point on {@link #DELEGATE_HOLDER}. */
  public static final String DELEGATE_METHOD = "intercept";

  /**
   * One interface to add, plus what the generated methods forward to.
   *
   * @param interfaceType the interface to add to the target class
   */
  public static final class Plan {
    private final Class<?> interfaceType;

    /**
     * Creates a plan.
     *
     * @param interfaceType the interface to add to the target class
     */
    public Plan(Class<?> interfaceType) {
      if (interfaceType == null || !interfaceType.isInterface()) {
        throw new IllegalArgumentException("introduction type must be an interface");
      }
      this.interfaceType = interfaceType;
    }

    /**
     * The interface this plan adds.
     *
     * @return the interface type
     */
    public Class<?> interfaceType() {
      return interfaceType;
    }
  }

  private IntroductionWeaver() {}

  /**
   * Adds the planned interfaces to {@code classFile}, together with a delegating method for every
   * method each interface declares.
   *
   * <p>A method the class already declares is left untouched: its own implementation wins, which is
   * what an interface the class happens to implement already means.
   *
   * @param classFile the original bytes
   * @param plans the interfaces to add; an empty list returns the bytes unchanged
   * @return the rewritten bytes
   */
  public static byte[] introduce(byte[] classFile, List<Plan> plans) {
    if (plans == null || plans.isEmpty()) {
      return classFile;
    }
    ClassReader reader = new ClassReader(classFile);
    ClassWriter writer =
        new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES) {
          @Override
          protected String getCommonSuperClass(String typeA, String typeB) {
            // Never load the classes being rewritten: ClassFileMetadata reads the hierarchy from
            // the class files instead, which keeps related types precise without defining anything.
            return ClassFileMetadata.commonSuperType(
                typeA, typeB, Thread.currentThread().getContextClassLoader());
          }
        };
    Adapter adapter = new Adapter(writer, plans);
    reader.accept(adapter, ClassReader.SKIP_FRAMES);
    if (!adapter.introducedAnything) {
      return classFile;
    }
    return writer.toByteArray();
  }

  /** Adds the interfaces in {@code visit}, then emits the delegating methods. */
  private static final class Adapter extends ClassVisitor {
    private final List<Plan> plans;
    private final List<Class<?>> addedInterfaces = new ArrayList<>();
    private final List<String> existingMethods = new ArrayList<>();
    private String owner;
    private boolean isInterface;
    private boolean introducedAnything;

    Adapter(ClassVisitor next, List<Plan> plans) {
      super(Opcodes.ASM9, next);
      this.plans = plans;
    }

    @Override
    public void visit(
        int version,
        int access,
        String name,
        String signature,
        String superName,
        String[] interfaces) {
      this.owner = name;
      this.isInterface = (access & Opcodes.ACC_INTERFACE) != 0;
      // An interface cannot implement another interface by delegation, and an abstract class has
      // no body to run; both would produce methods the JVM rejects or the class never calls.
      if (isInterface || (access & Opcodes.ACC_ABSTRACT) != 0) {
        super.visit(version, access, name, signature, superName, interfaces);
        return;
      }
      List<String> merged = new ArrayList<>();
      if (interfaces != null) {
        java.util.Collections.addAll(merged, interfaces);
      }
      for (Plan plan : plans) {
        String internal = Type.getInternalName(plan.interfaceType());
        if (!merged.contains(internal)) {
          merged.add(internal);
          addedInterfaces.add(plan.interfaceType());
          introducedAnything = true;
        }
      }
      super.visit(version, access, name, signature, superName, merged.toArray(new String[0]));
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      // Remember what the class already declares; those implementations take precedence over the
      // delegating ones.
      existingMethods.add(name + descriptor);
      return super.visitMethod(access, name, descriptor, signature, exceptions);
    }

    @Override
    public void visitEnd() {
      for (Class<?> introduced : addedInterfaces) {
        for (java.lang.reflect.Method interfaceMethod : allInterfaceMethods(introduced)) {
          String descriptor = descriptorOf(interfaceMethod);
          String key = interfaceMethod.getName() + descriptor;
          if (existingMethods.contains(key)
              || java.lang.reflect.Modifier.isStatic(interfaceMethod.getModifiers())
              || java.lang.reflect.Modifier.isPrivate(interfaceMethod.getModifiers())) {
            continue;
          }
          emitDelegatingMethod(interfaceMethod, descriptor);
        }
      }
      super.visitEnd();
    }

    /** Every method an interface declares, including the ones from its super-interfaces. */
    private List<java.lang.reflect.Method> allInterfaceMethods(Class<?> type) {
      List<java.lang.reflect.Method> methods = new ArrayList<>();
      java.util.Set<String> seen = new java.util.HashSet<>();
      collectInterfaceMethods(type, methods, seen);
      return methods;
    }

    private void collectInterfaceMethods(
        Class<?> type, List<java.lang.reflect.Method> out, java.util.Set<String> seen) {
      for (java.lang.reflect.Method method : type.getDeclaredMethods()) {
        String key = method.getName() + descriptorOf(method);
        if (seen.add(key)) {
          out.add(method);
        }
      }
      for (Class<?> parent : type.getInterfaces()) {
        collectInterfaceMethods(parent, out, seen);
      }
    }

    /**
     * Emits one method that forwards to the delegate runtime.
     *
     * <p>The body is the same for every interface method: collect the arguments into an
     * {@code Object[]} (returning null when the method is void), load {@code this}, and call the
     * runtime with {@code (this, declaringInterface, methodName, descriptor, args)}. The runtime
     * resolves the per-instance delegate and reflects the call, which is the only way to reach an
     * arbitrary delegate without generating a call site per interface.
     */
    private void emitDelegatingMethod(java.lang.reflect.Method interfaceMethod, String descriptor) {
      String name = interfaceMethod.getName();
      int access = Opcodes.ACC_PUBLIC;
      String[] exceptions = exceptionNames(interfaceMethod);
      MethodVisitor methodVisitor =
          super.visitMethod(access, name, descriptor, null, exceptions);
      methodVisitor.visitCode();

      // Push the call's arguments in signature order — this, interface, name, descriptor — and
      // build the Object[] last, so it lands on top as the fifth parameter.
      methodVisitor.visitVarInsn(Opcodes.ALOAD, 0);
      methodVisitor.visitLdcInsn(Type.getInternalName(interfaceMethod.getDeclaringClass()));
      methodVisitor.visitLdcInsn(name);
      methodVisitor.visitLdcInsn(descriptor);
      // Object[] args = new Object[arity]
      Type[] argumentTypes = Type.getArgumentTypes(descriptor);
      methodVisitor.visitIntInsn(Opcodes.BIPUSH, argumentTypes.length);
      methodVisitor.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
      int localSlot = 1; // slot 0 holds `this`
      for (int i = 0; i < argumentTypes.length; i++) {
        methodVisitor.visitInsn(Opcodes.DUP);
        methodVisitor.visitIntInsn(Opcodes.BIPUSH, i);
        methodVisitor.visitVarInsn(argumentTypes[i].getOpcode(Opcodes.ILOAD), localSlot);
        box(methodVisitor, argumentTypes[i]);
        methodVisitor.visitInsn(Opcodes.AASTORE);
        localSlot += argumentTypes[i].getSize();
      }
      methodVisitor.visitMethodInsn(
          Opcodes.INVOKESTATIC,
          DELEGATE_HOLDER,
          DELEGATE_METHOD,
          "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;"
              + "[Ljava/lang/Object;)Ljava/lang/Object;",
          false);

      Type returnType = Type.getReturnType(descriptor);
      if (returnType.getSort() == Type.VOID) {
        methodVisitor.visitInsn(Opcodes.POP);
        methodVisitor.visitInsn(Opcodes.RETURN);
      } else {
        unbox(methodVisitor, returnType);
        methodVisitor.visitInsn(returnType.getOpcode(Opcodes.IRETURN));
      }
      methodVisitor.visitMaxs(0, 0);
      methodVisitor.visitEnd();
    }

    private static String[] exceptionNames(java.lang.reflect.Method method) {
      Class<?>[] thrown = method.getExceptionTypes();
      if (thrown.length == 0) {
        return null;
      }
      String[] names = new String[thrown.length];
      for (int i = 0; i < thrown.length; i++) {
        names[i] = Type.getInternalName(thrown[i]);
      }
      return names;
    }

    private static String descriptorOf(java.lang.reflect.Method method) {
      return Type.getMethodDescriptor(method);
    }

    private static void box(MethodVisitor methodVisitor, Type type) {
      switch (type.getSort()) {
        case Type.BOOLEAN:
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false);
          return;
        case Type.BYTE:
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;", false);
          return;
        case Type.CHAR:
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              "java/lang/Character",
              "valueOf",
              "(C)Ljava/lang/Character;",
              false);
          return;
        case Type.SHORT:
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Short", "valueOf", "(S)Ljava/lang/Short;", false);
          return;
        case Type.INT:
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
          return;
        case Type.LONG:
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false);
          return;
        case Type.FLOAT:
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
          return;
        case Type.DOUBLE:
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
          return;
        default:
          return; // already a reference
      }
    }

    private static void unbox(MethodVisitor methodVisitor, Type type) {
      switch (type.getSort()) {
        case Type.BOOLEAN:
          methodVisitor.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Boolean");
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false);
          return;
        case Type.BYTE:
          methodVisitor.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Byte");
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL, "java/lang/Byte", "byteValue", "()B", false);
          return;
        case Type.CHAR:
          methodVisitor.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Character");
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL, "java/lang/Character", "charValue", "()C", false);
          return;
        case Type.SHORT:
          methodVisitor.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Short");
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL, "java/lang/Short", "shortValue", "()S", false);
          return;
        case Type.INT:
          methodVisitor.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Integer");
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false);
          return;
        case Type.LONG:
          methodVisitor.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Long");
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL, "java/lang/Long", "longValue", "()J", false);
          return;
        case Type.FLOAT:
          methodVisitor.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Float");
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL, "java/lang/Float", "floatValue", "()F", false);
          return;
        case Type.DOUBLE:
          methodVisitor.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Double");
          methodVisitor.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL, "java/lang/Double", "doubleValue", "()D", false);
          return;
        default:
          methodVisitor.visitTypeInsn(Opcodes.CHECKCAST, type.getInternalName());
      }
    }
  }
}
