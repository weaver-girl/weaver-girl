package com.github.cc11001100.weavergirl.weave.nativehook;

import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.weave.NativeHookRegistry;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns the interceptor definitions whose targets are {@code native} methods into native hooks.
 *
 * <p>A definition normally reaches the engine as a weaving plan, but the engine cannot weave a
 * method with no body. This class finds those definitions — the ones whose method matcher selects a
 * native method of an already-loaded class — and registers them with {@link NativeHookRegistry},
 * which the {@link NativeBridge} dispatcher calls.
 *
 * <p>Which native methods are reachable is a JVM fact, not a policy: only methods bound after the
 * bridge loaded fire {@code NativeMethodBind}. The JDK's own natives bind during VM startup, so
 * they are observed only when the agent is present at that point (an agent started with
 * {@code -javaagent}); a dynamically attached agent sees library natives loaded afterwards. The
 * activator therefore registers every matching native method it can find among the loaded
 * classes, and the bridge reports the ones it could hook.
 *
 * <p>Hooks reuse the engine's ordinary invocation protocol: a native method's enter/exit call the
 * same {@code SelfWeaveHooks}-backed dispatch a woven method would, so no plugin has a separate
 * native code path.
 *
 * @since 1.0.0
 */
public final class NativeHookActivator {

  private static final Logger log = LoggerFactory.getLogger(NativeHookActivator.class);

  private final List<Long> registrations = new ArrayList<>();
  private boolean installed;
  /** The registry to consult when a class loads after the layer was installed. */
  private volatile InterceptorRegistry registry;

  /**
   * Installs the bridge and registers hooks for every definition that selects a native method of
   * an already-loaded class. Classes loaded afterwards reach the layer through {@link
   * #registerLoadedClass}, which the transformer calls as it sees each class.
   *
   * @param registry the interceptor registry
   * @param instrumentation the JVM handle
   * @return true when the layer is active
   */
  public synchronized boolean install(
      InterceptorRegistry registry, java.lang.instrument.Instrumentation instrumentation) {
    if (installed) {
      return NativeBridge.isSupported();
    }
    if (!NativeBridge.isSupported()) {
      log.info("Native hook layer unavailable in this JVM/platform; native methods stay invisible");
      return false;
    }
    installed = true;
    this.registry = registry;
    // A native method with an interceptor is a rare case; walk the loaded classes once.
    Class<?>[] loaded = instrumentation.getAllLoadedClasses();
    int hooked = 0;
    for (Class<?> loadedClass : loaded) {
      hooked += registerLoadedClass(loadedClass);
    }
    log.info("Native hook layer active; {} native method(s) registered", hooked);
    return true;
  }

  /**
   * Registers any native method of {@code owner} that a definition selects from a loaded Class.
   *
   * @param owner the class that has loaded
   * @return how many native methods were registered
   */
  public synchronized int registerLoadedClass(Class<?> owner) {
    if (!installed || owner == null || owner.isInterface() || registry == null) {
      return 0;
    }
    return registerDeclaredNativeMethods(owner.getName().replace('.', '/'), owner.getDeclaredMethods());
  }

  /**
   * Registers a native method of a class that is <em>being defined</em>, from its class file.
   *
   * <p>This is the only window in which the bind can be intercepted: the method's implementation
   * binds on its first call, which happens after the class finishes defining, and the {@code
   * NativeMethodBind} event consults the C side's rule table at that moment. Registering from the
   * class bytes — before the class is handed back to the JVM — puts the rule there in time. On this
   * path the class has no {@code Class} object yet, so the hook records the identity it is given at
   * bind time (the descriptor is enough to build the invocation later).
   *
   * @param internalName the class's internal name
   * @param classFile the bytes as the JVM is defining them
   * @return how many native methods were registered
   */
  public synchronized int registerClassBytes(String internalName, byte[] classFile) {
    if (!installed || registry == null || classFile == null) {
      return 0;
    }
    final java.util.List<String[]> natives = new java.util.ArrayList<>();
    try {
      new org.objectweb.asm.ClassReader(classFile)
          .accept(
              new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                @Override
                public org.objectweb.asm.MethodVisitor visitMethod(
                    int access, String name, String descriptor, String sig, String[] ex) {
                  if ((access & org.objectweb.asm.Opcodes.ACC_NATIVE) != 0) {
                    natives.add(new String[] {name, descriptor});
                  }
                  return null;
                }
              },
              org.objectweb.asm.ClassReader.SKIP_CODE
                  | org.objectweb.asm.ClassReader.SKIP_DEBUG
                  | org.objectweb.asm.ClassReader.SKIP_FRAMES);
    } catch (Throwable unreadable) {
      return 0;
    }
    String dottedName = internalName.replace('/', '.');
    int hooked = 0;
    for (InterceptorDefinition definition : registry.getAllDefinitions()) {
      MethodMatcher matcher = definition.getPointcut().getMethodMatcher();
      if (matcher.getMatchType() == MethodMatcher.MatchType.CONSTRUCTOR
          || !definition.getPointcut().getClassMatcher().matches(dottedName)) {
        continue;
      }
      for (String[] nativeMethod : natives) {
        if (!matchesNative(matcher, nativeMethod[0], nativeMethod[1])) {
          continue;
        }
        hooked += registerByName(definition, internalName, nativeMethod[0], nativeMethod[1]);
      }
    }
    return hooked;
  }

  /** Whether a method matcher selects a native method, given its name and descriptor. */
  private static boolean matchesNative(
      MethodMatcher matcher, String methodName, String descriptor) {
    // The parameter types are enough to evaluate a matcher for the common EXACT_NAME and
    // SIGNATURE cases; a matcher that needs the loaded types only matches on the retransform path.
    Class<?>[] parameterTypes;
    try {
      java.util.List<Class<?>> types = new java.util.ArrayList<>();
      for (org.objectweb.asm.Type argument :
          org.objectweb.asm.Type.getArgumentTypes(descriptor)) {
        types.add(loadType(argument));
      }
      parameterTypes = types.toArray(new Class<?>[0]);
    } catch (Throwable unresolvable) {
      return matcher.getMatchType() == MethodMatcher.MatchType.ANY;
    }
    return matcher.matches(methodName, parameterTypes);
  }

  /** Loads a primitive or a named type from a descriptor; fails when a reference is unresolvable. */
  private static Class<?> loadType(org.objectweb.asm.Type type) throws ClassNotFoundException {
    switch (type.getSort()) {
      case org.objectweb.asm.Type.BOOLEAN: return boolean.class;
      case org.objectweb.asm.Type.BYTE: return byte.class;
      case org.objectweb.asm.Type.CHAR: return char.class;
      case org.objectweb.asm.Type.SHORT: return short.class;
      case org.objectweb.asm.Type.INT: return int.class;
      case org.objectweb.asm.Type.LONG: return long.class;
      case org.objectweb.asm.Type.FLOAT: return float.class;
      case org.objectweb.asm.Type.DOUBLE: return double.class;
      default: return Class.forName(type.getClassName(), false, null);
    }
  }

  /** Registers native methods of a loaded class whose reflective methods are already in hand. */
  private int registerDeclaredNativeMethods(String internalName, Method[] declared) {
    int hooked = 0;
    for (InterceptorDefinition definition : registry.getAllDefinitions()) {
      MethodMatcher matcher = definition.getPointcut().getMethodMatcher();
      if (matcher.getMatchType() == MethodMatcher.MatchType.CONSTRUCTOR
          || !definition.getPointcut().getClassMatcher().matches(
              internalName.replace('/', '.'))) {
        continue;
      }
      for (Method method : declared) {
        if (!Modifier.isNative(method.getModifiers())) {
          continue;
        }
        if (!matcher.matches(method.getName(), method.getParameterTypes())) {
          continue;
        }
        hooked += registerByName(definition, internalName, method.getName(), descriptorOf(method));
      }
    }
    return hooked;
  }

  /** Registers one native method with the registry, from its name and descriptor alone. */
  private int registerByName(
      InterceptorDefinition definition, String internalName, String methodName, String descriptor) {
    // The bridge only replaces the entries of methods it was told about, so the Java rule and
    // this registration must happen together and before the method binds.
    NativeBridge.register(internalName, methodName, descriptor);
    long id =
        NativeHookRegistry.register(
            internalName,
            methodName,
            descriptor,
            new DefinitionHook(definition, internalName, methodName, descriptor));
    registrations.add(id);
    return 1;
  }

  /** The JVM descriptor of a reflective method. */
  private static String descriptorOf(Method method) {
    StringBuilder out = new StringBuilder("(");
    for (Class<?> parameter : method.getParameterTypes()) {
      out.append(descriptorOf(parameter));
    }
    return out.append(')').append(descriptorOf(method.getReturnType())).toString();
  }

  /** The JVM field descriptor of one type. */
  private static String descriptorOf(Class<?> type) {
    if (type == void.class) {
      return "V";
    }
    if (type == boolean.class) {
      return "Z";
    }
    if (type == byte.class) {
      return "B";
    }
    if (type == char.class) {
      return "C";
    }
    if (type == short.class) {
      return "S";
    }
    if (type == int.class) {
      return "I";
    }
    if (type == long.class) {
      return "J";
    }
    if (type == float.class) {
      return "F";
    }
    if (type == double.class) {
      return "D";
    }
    if (type.isArray()) {
      return "[" + descriptorOf(type.getComponentType());
    }
    return "L" + type.getName().replace('.', '/') + ";";
  }

  /** Unregisters every hook it registered. */
  public synchronized void uninstall() {
    NativeBridge.clear();
    for (Long id : registrations) {
      NativeHookRegistry.unregister(id);
    }
    registrations.clear();
    installed = false;
    registry = null;
  }

  /** Whether the layer is active. */
  public synchronized boolean isInstalled() {
    return installed;
  }

  /**
   * A hook that dispatches a native call through an {@link InterceptorDefinition}.
   *
   * <p>It builds the same {@link com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation}
   * a woven method would and calls the definition's interceptor — so a plugin's callbacks behave
   * identically whether the join point is native or ordinary bytecode.
   */
  private static final class DefinitionHook implements NativeHookRegistry.NativeCallHook {
    private final InterceptorDefinition definition;
    private final String internalName;
    private final String methodName;
    private final String descriptor;

    DefinitionHook(
        InterceptorDefinition definition, String internalName, String methodName,
        String descriptor) {
      this.definition = definition;
      this.internalName = internalName;
      this.methodName = methodName;
      this.descriptor = descriptor;
    }

    @Override
    public Object enter(
        String ownerName, String name, String methodDescriptor, Object[] arguments, Object target) {
      try {
        Class<?> owner = loadClass();
        if (owner == null) {
          return Boolean.TRUE;
        }
        String dottedName = internalName.replace('/', '.');
        if (!definition.getPointcut().matchRuntime(dottedName, methodName, null, arguments,
            null, null)) {
          return Boolean.TRUE;
        }
        com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation invocation =
            com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation.forWovenCall(
                owner, methodName, descriptor, target, arguments);
        definition.getInterceptor().before(invocation);
        // Regardless of skip, the invocation is the observed answer: the registry's exit step
        // reads it. A hook that asked to skip is the {@code skip} decision the bridge honours.
        return invocation;
      } catch (Throwable failure) {
        return Boolean.TRUE;
      }
    }

    /** Resolves the declaring class on the first call; a native bind can precede its Class handle. */
    private Class<?> loadClass() {
      try {
        return Class.forName(internalName.replace('/', '.'), false,
            Thread.currentThread().getContextClassLoader());
      } catch (Throwable unavailable) {
        return null;
      }
    }

    @Override
    public Object[] exit(Object carried, Object returned, Throwable thrown) {
      Object[] answer = {thrown, returned};
      if (!(carried instanceof com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation)) {
        return answer;
      }
      com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation invocation =
          (com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation) carried;
      try {
        invocation.setReturnValue(returned);
        if (thrown != null) {
          invocation.setThrowable(thrown);
          definition.getInterceptor().onException(invocation);
        } else {
          definition.getInterceptor().after(invocation);
        }
        if (thrown != null && invocation.isExceptionSuppressed()) {
          answer[0] = null;
          answer[1] = invocation.getReturnValue();
        } else if (thrown == null && invocation.isReturnOverridden()) {
          answer[1] = invocation.getReturnValue();
        }
      } catch (Throwable ignored) {
        // The native call's result wins over a broken hook.
      }
      return answer;
    }
  }
}
