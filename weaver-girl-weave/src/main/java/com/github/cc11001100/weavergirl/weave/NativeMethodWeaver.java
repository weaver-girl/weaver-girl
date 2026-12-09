package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Makes a {@code native} method into an ordinary method, so the rest of the engine can weave it.
 *
 * <p>A native method has no bytecode, so nothing can be inserted into it. The JDK's documented
 * recipe (the one behind {@link java.lang.instrument.Instrumentation#setNativeMethodPrefix}) is to
 * replace it with a Java wrapper that calls the original implementation under a prefixed
 * <em>name</em>:
 *
 * <pre>
 *   public native long work(long v);          // before
 *
 *   public long work(long v) {                // after: the wrapper, woven normally by MethodWeaver
 *     return wg$native$work(v);
 *   }
 *   private native long wg$native$work(long v);   // the proxy, bound to the original JNI code
 * </pre>
 *
 * <p>This class performs only the shape change. The wrapper is left as a plain forwarding method so
 * {@link MethodWeaver} weaves it with the same enter/exit/throwable protocol as any other method —
 * one hook protocol for the whole engine, not a second hand-written one for native code. That also
 * means a plugin selecting a native method gets its usual callbacks, not a native-specific variant.
 *
 * <p><strong>Binding is a JVM concern, and the caller owns it.</strong> A native implementation is
 * resolved by name: {@code RegisterNatives} registers one under a name, and default lookup derives
 * a symbol {@code Java_Owner_method}. Once the declaration is renamed to {@code wg$native$work},
 * resolution fails unless the VM retries with the prefix stripped. That retry is enabled by
 * {@code Instrumentation.setNativeMethodPrefix(transformer, }{@link #PROXY_PREFIX}{@code )} on the
 * <em>same</em> transformer that produced the bytes. {@link SelfTransformer#setNativePlanner} does
 * that registration; a caller using this class directly must do it itself.
 *
 * <p><strong>Definition time only.</strong> Changing a method's {@code ACC_NATIVE} flag is a
 * method-modifier change, and the JVM forbids that in a retransform/redefine. A native method can
 * therefore be wrapped only while its class is being defined. A class that is already loaded can
 * be woven by ordinary retransform for its non-native methods, but its native ones stay
 * uninstrumented until the class reloads.
 *
 * @since 1.0.0
 */
public final class NativeMethodWeaver {

  /**
   * The prefix a proxied native method's name gains, and the prefix that must be registered with
   * {@code Instrumentation.setNativeMethodPrefix}.
   *
   * <p>The dollar sign keeps the name out of ordinary source identifiers and out of a library's
   * own JNI symbol convention. It is legal in a class file (the JVM only reserves {@code <init>}
   * and {@code <clinit>}).
   */
  public static final String PROXY_PREFIX = "wg$native$";

  /**
   * One native method to wrap.
   *
   * @param methodName the method's name
   * @param methodDescriptor the method's JVM descriptor, or null for any overload
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;

    /**
     * Creates a plan.
     *
     * @param methodName the native method name
     * @param methodDescriptor the descriptor, or null for any overload
     */
    public Plan(String methodName, String methodDescriptor) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
    }

    /**
     * A plan that selects every native method of a class.
     *
     * @return the wildcard plan
     */
    public static Plan allNativeMethods() {
      return new Plan(null, null);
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
   * Rewrites the selected native methods into Java wrappers plus private native proxies.
   *
   * <p>The returned bytes have no {@code ACC_NATIVE} method the plans selected left in place: each
   * is now an ordinary method whose body calls its proxy. Weave those wrappers with
   * {@link MethodWeaver} to observe them.
   *
   * @param classFile the original bytes
   * @param plans the native methods to wrap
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
    reader.accept(adapter, 0);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Which native method names a plan selects; used by callers that must gate a prefix. */
  public static boolean selectsAny(byte[] classFile, List<Plan> plans) {
    if (plans == null || plans.isEmpty()) {
      return false;
    }
    final boolean[] found = {false};
    new ClassReader(classFile)
        .accept(
            new ClassVisitor(Opcodes.ASM9) {
              @Override
              public MethodVisitor visitMethod(
                  int access, String name, String descriptor, String sig, String[] ex) {
                for (int i = 0; i < plans.size(); i++) {
                  if (plans.get(i).selects(name, descriptor, access)) {
                    found[0] = true;
                    return null;
                  }
                }
                return null;
              }
            },
            ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    return found[0];
  }

  /** Replaces each selected native method with a Java wrapper plus a private native proxy. */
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
      restoreProxy(access, proxyName, descriptor, signature, exceptions);
      // The wrapper takes the original declaration's place: same name and descriptor, but it is a
      // normal Java method now. Its access keeps visibility, synchronized and varargs; only the
      // native flag is gone, because a method with a body cannot be native.
      emitWrapper(access & ~Opcodes.ACC_NATIVE, name, descriptor, signature, exceptions, proxyName);
      // Swallow the original native declaration; the wrapper and the proxy replace it.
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
        super.visitMethod(proxy.access, proxy.name, proxy.descriptor, proxy.signature,
                proxy.exceptions)
            .visitEnd();
      }
      super.visitEnd();
    }

    /** Re-adds the original declaration under its prefixed name, as a private native method. */
    private void restoreProxy(
        int access, String proxyName, String descriptor, String signature, String[] exceptions) {
      // Private: the wrapper in the same class is the only caller. Static is preserved so the JNI
      // calling convention (jclass vs jobject) stays exactly what the implementation expects.
      int proxyAccess =
          Opcodes.ACC_PRIVATE | Opcodes.ACC_NATIVE | (access & Opcodes.ACC_STATIC);
      proxies.add(new Proxy(proxyAccess, proxyName, descriptor, signature, exceptions));
    }

    /** Emits {@code return proxy(args)} with the wrapper's own name and descriptor. */
    private void emitWrapper(
        int access,
        String name,
        String descriptor,
        String signature,
        String[] exceptions,
        String proxyName) {
      MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
      mv.visitCode();
      boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
      if (!isStatic) {
        mv.visitVarInsn(Opcodes.ALOAD, 0);
      }
      int slot = isStatic ? 0 : 1;
      Type[] argumentTypes = Type.getArgumentTypes(descriptor);
      for (int i = 0; i < argumentTypes.length; i++) {
        mv.visitVarInsn(argumentTypes[i].getOpcode(Opcodes.ILOAD), slot);
        slot += argumentTypes[i].getSize();
      }
      mv.visitMethodInsn(
          isStatic ? Opcodes.INVOKESTATIC : Opcodes.INVOKESPECIAL,
          owner,
          proxyName,
          descriptor,
          false);
      mv.visitInsn(Type.getReturnType(descriptor).getOpcode(Opcodes.IRETURN));
      mv.visitMaxs(0, 0);
      mv.visitEnd();
    }
  }

  /** One proxied native method's declaration, re-added under its new name. */
  private static final class Proxy {
    final int access;
    final String name;
    final String descriptor;
    final String signature;
    final String[] exceptions;

    Proxy(int access, String name, String descriptor, String signature, String[] exceptions) {
      this.access = access;
      this.name = name;
      this.descriptor = descriptor;
      this.signature = signature;
      this.exceptions = exceptions;
    }
  }
}
