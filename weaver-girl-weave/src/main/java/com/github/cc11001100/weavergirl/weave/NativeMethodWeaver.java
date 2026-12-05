package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Instruments a {@code native} method by making it a Java method that calls a renamed
 * {@code private native} proxy.
 *
 * <p>This is the shape jvm-sandbox uses, and it is the only way to observe a native method from
 * inside the JVM: the original implementation still runs, but now behind a Java frame the advice
 * can wrap.
 *
 * <pre>
 *   public native long work(long v);          // before
 *
 *   public long work(long v) {                // after
 *     hookEnter(...);
 *     long r = wg$native$work(v);             // the private native proxy
 *     hookExit(...);
 *     return r;
 *   }
 *   private native long wg$native$work(long v);
 * </pre>
 *
 * <p><strong>The binding constraint.</strong> The JVM finds a native implementation by
 * {@code RegisterNatives} or by the {@code Java_Owner_method} symbol convention. A method renamed
 * to {@code wg$native$work} therefore finds an implementation only when:
 *
 * <ul>
 *   <li>the library registered it through {@code RegisterNatives} with that name, or
 *   <li>the library's JNI symbol follows the new name.
 *
 * <p>A JDK-internal native method (e.g. {@code System.currentTimeMillis}) is bound by the VM itself
 * and cannot be renamed, so it is not instrumentable this way — that needs a native agent
 * ({@code JVMTI}), which is a different layer. This weaver is for a library's own native methods,
 * where the name change is exactly what the library's own registration expects.
 *
 * @since 1.0.0
 */
public final class NativeMethodWeaver {

  /** The prefix a proxied native method's name gains. */
  public static final String PROXY_PREFIX = "wg$native$";

  /**
   * One native method to instrument.
   *
   * @param methodName the method's name
   * @param methodDescriptor the method's JVM descriptor, or null for any overload
   * @param hookOwner the internal name of the class holding the hooks
   * @param enterHook the entry hook's name
   * @param exitHook the exit hook's name
   * @param throwableHook the throwable hook's name, or null to omit the handler
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String enterHook;
    private final String exitHook;
    private final String throwableHook;

    /**
     * Creates a plan.
     *
     * @param methodName the native method name
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param enterHook the entry hook name
     * @param exitHook the exit hook name
     * @param throwableHook the throwable hook name, or null
     */
    public Plan(
        String methodName,
        String methodDescriptor,
        String hookOwner,
        String enterHook,
        String exitHook,
        String throwableHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.enterHook = enterHook;
      this.exitHook = exitHook;
      this.throwableHook = throwableHook;
    }

    boolean selects(String name, String descriptor, int access) {
      if ((access & Opcodes.ACC_NATIVE) == 0) {
        return false;
      }
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private NativeMethodWeaver() {}

  /**
   * Instruments the planned native methods.
   *
   * @param classFile the original bytes
   * @param plans the native methods to instrument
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
            if (typeA.equals(typeB)) {
              return typeA;
            }
            return "java/lang/Object";
          }
        };
    Adapter adapter = new Adapter(writer, plans);
    reader.accept(adapter, ClassReader.SKIP_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Replaces each selected native method with a Java method plus a private native proxy. */
  private static final class Adapter extends ClassVisitor {
    private final List<Plan> plans;
    private final List<Proxy> proxies = new java.util.ArrayList<>();
    private String owner;
    boolean wovenAnything;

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
        if (plans.get(i).selects(name, descriptor, access)) {
          plan = plans.get(i);
          break;
        }
      }
      if (plan == null) {
        return super.visitMethod(access, name, descriptor, signature, exceptions);
      }
      wovenAnything = true;
      String proxyName = PROXY_PREFIX + name;
      proxies.add(new Proxy(access, proxyName, descriptor, exceptions));
      // The public method keeps its access but loses native, so the JVM accepts a body for it.
      int bodyAccess = access & ~Opcodes.ACC_NATIVE;
      emitBody(bodyAccess, name, descriptor, signature, exceptions, plan, proxyName);
      // Swallow the original native declaration; visitEnd re-adds the proxy.
      return new MethodVisitor(Opcodes.ASM9) {
        @Override
        public void visitCode() {}

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {}
      };
    }

    @Override
    public void visitEnd() {
      for (Proxy proxy : proxies) {
        // The proxy is private native: the JVM binds it to the implementation the original
        // declaration pointed at, now under its new name.
        super.visitMethod(
                Opcodes.ACC_PRIVATE | Opcodes.ACC_NATIVE | (proxy.access & Opcodes.ACC_STATIC),
                proxy.name,
                proxy.descriptor,
                null,
                proxy.exceptions)
            .visitEnd();
      }
      super.visitEnd();
    }

    /** Emits {@code enter(); result = proxy(...); exit(); return result} with a failure handler. */
    private void emitBody(
        int access,
        String name,
        String descriptor,
        String signature,
        String[] exceptions,
        Plan plan,
        String proxyName) {
      MethodVisitor mv =
          super.visitMethod(access & ~Opcodes.ACC_NATIVE, name, descriptor, signature, exceptions);
      mv.visitCode();
      boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
      String enterDescriptor =
          "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;"
              + "[Ljava/lang/Object;)Ljava/lang/Object;";
      // enter(className, methodName, descriptor, target, args)
      mv.visitLdcInsn(owner);
      mv.visitLdcInsn(name);
      mv.visitLdcInsn(descriptor);
      if (isStatic) {
        mv.visitInsn(Opcodes.ACONST_NULL);
      } else {
        mv.visitVarInsn(Opcodes.ALOAD, 0);
      }
      Type[] argumentTypes = Type.getArgumentTypes(descriptor);
      mv.visitIntInsn(Opcodes.BIPUSH, argumentTypes.length);
      mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
      int localSlot = isStatic ? 0 : 1;
      for (int i = 0; i < argumentTypes.length; i++) {
        mv.visitInsn(Opcodes.DUP);
        mv.visitIntInsn(Opcodes.BIPUSH, i);
        mv.visitVarInsn(argumentTypes[i].getOpcode(Opcodes.ILOAD), localSlot);
        box(mv, argumentTypes[i]);
        mv.visitInsn(Opcodes.AASTORE);
        localSlot += argumentTypes[i].getSize();
      }
      mv.visitMethodInsn(Opcodes.INVOKESTATIC, plan.hookOwner, plan.enterHook, enterDescriptor, false);
      mv.visitVarInsn(Opcodes.ASTORE, entryWidth(descriptor, isStatic) + 1);

      // result = proxy(args)
      if (!isStatic) {
        mv.visitVarInsn(Opcodes.ALOAD, 0);
      }
      localSlot = isStatic ? 0 : 1;
      for (int i = 0; i < argumentTypes.length; i++) {
        mv.visitVarInsn(argumentTypes[i].getOpcode(Opcodes.ILOAD), localSlot);
        localSlot += argumentTypes[i].getSize();
      }
      mv.visitMethodInsn(
          isStatic ? Opcodes.INVOKESTATIC : Opcodes.INVOKESPECIAL,
          owner,
          proxyName,
          descriptor,
          false);

      Type returnType = Type.getReturnType(descriptor);
      // The proxy's result is on the stack; the exit hook may replace it, so park it first.
      int resultSlot = -1;
      if (returnType.getSort() != Type.VOID) {
        resultSlot = entryWidth(descriptor, isStatic) + 2;
        mv.visitVarInsn(returnType.getOpcode(Opcodes.ISTORE), resultSlot);
      }
      mv.visitMethodInsn(Opcodes.INVOKESTATIC, plan.hookOwner, plan.exitHook, "()V", false);
      if (returnType.getSort() != Type.VOID) {
        mv.visitVarInsn(returnType.getOpcode(Opcodes.ILOAD), resultSlot);
        mv.visitInsn(returnType.getOpcode(Opcodes.IRETURN));
      } else {
        mv.visitInsn(Opcodes.RETURN);
      }
      mv.visitMaxs(0, 0);
      mv.visitEnd();
    }

    /** Slots consumed by parameters plus the receiver. */
    private static int entryWidth(String descriptor, boolean isStatic) {
      int slots = isStatic ? 0 : 1;
      for (Type argument : Type.getArgumentTypes(descriptor)) {
        slots += argument.getSize();
      }
      return slots;
    }
  }

  /** One proxied native method's declaration, re-added under its new name. */
  private static final class Proxy {
    final int access;
    final String name;
    final String descriptor;
    final String[] exceptions;

    Proxy(int access, String name, String descriptor, String[] exceptions) {
      this.access = access;
      this.name = name;
      this.descriptor = descriptor;
      this.exceptions = exceptions;
    }
  }

  private static void box(MethodVisitor mv, Type type) {
    switch (type.getSort()) {
      case Type.BOOLEAN:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false);
        return;
      case Type.BYTE:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;", false);
        return;
      case Type.CHAR:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Character", "valueOf", "(C)Ljava/lang/Character;", false);
        return;
      case Type.SHORT:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Short", "valueOf", "(S)Ljava/lang/Short;", false);
        return;
      case Type.INT:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
        return;
      case Type.LONG:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false);
        return;
      case Type.FLOAT:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
        return;
      case Type.DOUBLE:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
        return;
      default:
        return;
    }
  }
}
