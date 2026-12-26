package com.github.cc11001100.weavergirl.core.transformer;

import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.core.AsyncArgumentAdvice;
import com.github.cc11001100.weavergirl.core.CatchAdvice;
import com.github.cc11001100.weavergirl.core.FieldAdvice;
import com.github.cc11001100.weavergirl.api.interceptor.FieldInvocation;
import com.github.cc11001100.weavergirl.core.InterceptAdvice;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.core.StaticInitAdvice;
import java.lang.reflect.Field;

/**
 * The static hook methods the self-designed engine weaves instead of Byte Buddy's advice classes.
 *
 * <p>A {@code @Advice} class is inlined by Byte Buddy's own parser at weave time. The engine emits
 * an ordinary {@code invokestatic} instead, so each protocol needs a real method here. These
 * delegate to the same dispatch methods the advice classes call — the logic is not duplicated, and
 * the annotated advice classes stay in place (and remain covered by their own tests) for as long as
 * anything still weaves with them.
 *
 * <p>Every method here runs inside the woven code and therefore follows the same rules the advice
 * does: never throw, never let a broken hook change whether the target method runs or what it
 * returns.
 *
 * <p>Public because the woven code resolves it from the application's class loader; it is the
 * engine's runtime contract, not plugin API.
 *
 * @since 1.0.0
 */
public final class SelfWeaveHooks {

  /**
   * Whether a definition already active on this thread's woven chain is skipped.
   *
   * <p>On by default: a dynamically compiled language forwards one logical call through several
   * woven methods, and each hop would otherwise fire the hook. {@code
   * -Dweavergirl.interceptor.dedup=false} restores the per-method count for an application that
   * wants a hook to fire on every woven frame.
   */
  private static final boolean DEDUPE =
      !"false".equals(System.getProperty("weavergirl.interceptor.dedup"));

  private SelfWeaveHooks() {}

  // --- Ordinary methods: STANDARD (carry) -------------------------------------------------------

  /**
   * Enter hook for an ordinary woven method; the returned value is handed back to
   * {@link #methodExit} and {@link #methodThrowable}.
   *
   * @param targetClass the class declaring the intercepted method
   * @param target the receiver, or null for a static method
   * @param arguments the method arguments
   * @param methodName the intercepted method name (a constant in the woven code)
   * @param descriptor the intercepted method's JVM descriptor (also a constant)
   * @return the invocation/state exit needs, or {@code NOTHING}
   */
  public static Object methodEnter(
      String className, String methodName, String descriptor, Object target, Object[] arguments) {
    try {
      Class<?> targetClass = loadClass(className);
      return InterceptAdvice.enterOutOfLine(
          targetClass, target, arguments, methodName, descriptor);
    } catch (Throwable failure) {
      return InterceptAdvice.NOTHING;
    }
  }

  /**
   * Enter hook for an ordinary woven method, receiving the class itself.
   *
   * <p>This is the shape the engine emits for a class it wove: the class is a constant in the
   * woven code, so the hook does not have to resolve it from a name — which on this path meant a
   * {@code Class.forName} through the thread context loader on every call, measured at ~165 ns.
   * The woven class's own identity also answers the generated/isolated case a name cannot.
   *
   * @param targetClass the class declaring the intercepted method, a constant in the woven code
   * @param methodName the intercepted method name (a constant in the woven code)
   * @param descriptor the intercepted method's JVM descriptor (also a constant)
   * @param target the receiver, or null for a static method
   * @param arguments the method arguments
   * @return the invocation/state exit needs, or {@code NOTHING}
   */
  public static Object methodEnter(
      Class<?> targetClass, String methodName, String descriptor, Object target, Object[] arguments) {
    try {
      if (targetClass == null) {
        return InterceptAdvice.NOTHING;
      }
      // Cross-method de-duplication lives here, not in the shared advice: the engine's woven
      // call always pairs this with methodExit, whereas the advice's enter/exit are two separate
      // static calls a test or a caller can invoke independently. A language whose compiled shape
      // forwards one logical call through several woven methods (a Clojure fn's invoke dictating
      // to invokeStatic, a Scala companion's static forwarder calling its MODULE$ instance) would
      // otherwise fire the same definition once per hop. See CallFrames.
      // The definitions that will run are only known once the dispatch view is resolved, which
      // enterOutOfLine does; the frame is therefore pushed inside it and popped by methodExit.
      if (DEDUPE) {
        return InterceptAdvice.enterOutOfLineDeduped(
            targetClass, target, arguments, methodName, descriptor);
      }
      return InterceptAdvice.enterOutOfLine(
          targetClass, target, arguments, methodName, descriptor);
    } catch (Throwable failure) {
      return InterceptAdvice.NOTHING;
    }
  }

  /**
   * Exit hook for an ordinary woven method.
   *
   * @param carried what {@link #methodEnter} returned
   * @param targetClass the class declaring the intercepted method
   * @param target the receiver
   * @param arguments the method arguments
   * @param thrown the exception, or null
   * @param returned the original return value
   * @param methodName the intercepted method name
   * @param descriptor the intercepted method's JVM descriptor
   * @return {@code [throwable, returnValue]} after the hooks ran
   */
  public static Object[] methodExit(
      Object carried,
      String className,
      Throwable thrown,
      Object returned,
      String methodName,
      String descriptor) {
    Class<?> targetClass = loadClass(className);
    Object[] replaced = {thrown, returned};
    try {
      if (carried == InterceptAdvice.NOTHING) {
        return replaced;
      }
      // The invocation carries the target and arguments from entry, so exit does not need them
      // passed separately.
      InterceptAdvice.exitOutOfLine(
          carried, targetClass, null, null, replaced, methodName, descriptor);
      return replaced;
    } catch (Throwable failure) {
      replaced[0] = thrown;
      replaced[1] = returned;
      return replaced;
    }
  }

  /**
   * Exit hook for an ordinary woven method, receiving the class itself in the name form's position.
   *
   * <p>The class parameter is not used for dispatch: the carried state already holds the invocation,
   * which holds the class. It exists so the class-identity bytecode has the same operand shape as
   * the name identity, which keeps the engine's exit protocol one shape per mode.
   *
   * @param carried what {@link #methodEnter} returned
   * @param targetClass the class declaring the intercepted method, a constant in the woven code
   * @param thrown the exception, or null
   * @param returned the original return value
   * @param methodName the intercepted method name
   * @param descriptor the intercepted method's JVM descriptor
   * @return {@code [throwable, returnValue]} after the hooks ran
   */
  public static Object[] methodExit(
      Object carried,
      Class<?> targetClass,
      Throwable thrown,
      Object returned,
      String methodName,
      String descriptor) {
    Object[] replaced = {thrown, returned};
    try {
      if (carried == InterceptAdvice.NOTHING) {
        return replaced;
      }
      InterceptAdvice.exitOutOfLine(
          carried, targetClass, null, null, replaced, methodName, descriptor);
      return replaced;
    } catch (Throwable failure) {
      replaced[0] = thrown;
      replaced[1] = returned;
      return replaced;
    }
  }

  /**
   * Throwable hook for an ordinary woven method, receiving the class itself; the exception keeps
   * propagating.
   *
   * @param carried what {@link #methodEnter} returned
   * @param thrown the exception leaving the method
   * @param targetClass the class declaring the intercepted method, a constant in the woven code
   * @param methodName the intercepted method name
   * @param descriptor the intercepted method's JVM descriptor
   * @return the exception the caller must see (or null when a hook suppressed it)
   */
  public static Throwable methodThrowable(
      Object carried,
      Throwable thrown,
      Class<?> targetClass,
      String methodName,
      String descriptor) {
    try {
      if (carried == InterceptAdvice.NOTHING || thrown == null) {
        return thrown;
      }
      Object[] replaced = {thrown, null};
      InterceptAdvice.exitOutOfLine(
          carried, targetClass, null, null, replaced, methodName, descriptor);
      // The exit chain may replace the exception (a retry reports its last attempt's failure) or
      // suppress it (the method then returns the value the chain stored). The stored value is put
      // on the suppressed-value slot for the engine's handler to read.
      SUPPRESSED_VALUE.set(replaced[1]);
      return (Throwable) replaced[0];
    } catch (Throwable ignored) {
      return thrown;
    }
  }

  /**
   * Throwable hook for an ordinary woven method under the name identity; the exception keeps
   * propagating. Kept for a holder that opts into the name form.
   *
   * @param carried what {@link #methodEnter} returned
   * @param thrown the exception leaving the method
   * @param className the declaring class's internal name
   * @param methodName the intercepted method name
   * @param descriptor the intercepted method's JVM descriptor
   * @return the exception the caller must see (or null when a hook suppressed it)
   */
  public static Throwable methodThrowable(
      Object carried, Throwable thrown, String className, String methodName, String descriptor) {
    try {
      if (carried == InterceptAdvice.NOTHING || thrown == null) {
        return thrown;
      }
      // The exceptional exit must run the same after/onException/finally callbacks a normal return
      // does: an interceptor that acquired something on entry releases it there, and one that
      // observes failures (retry, suppress, @Synchronized's lock) only sees them here.
      Class<?> targetClass = loadClass(className);
      Object[] replaced = {thrown, null};
      InterceptAdvice.exitOutOfLine(
          carried, targetClass, null, null, replaced, methodName, descriptor);
      // The exit chain may replace the exception (a retry reports its last attempt's failure) or
      // suppress it (the method then returns the value the chain stored). The stored value is put
      // on the suppressed-value slot for the engine's handler to read.
      SUPPRESSED_VALUE.set(replaced[1]);
      return (Throwable) replaced[0];
    } catch (Throwable ignored) {
      return thrown;
    }
  }

  /**
   * Constructors: the enter half, receiving the class itself.
   *
   * @param targetClass the class declaring the constructor, a constant in the woven code
   * @param methodName the constructor name ({@code "<init>"})
   * @param descriptor the constructor descriptor
   * @param target the object under construction
   * @param arguments the constructor arguments
   * @return the state exit needs
   */
  public static Object constructorEnter(
      Class<?> targetClass, String methodName, String descriptor, Object target,
      Object[] arguments) {
    try {
      return InterceptAdvice.enterOutOfLine(
          targetClass, target, arguments, methodName, descriptor);
    } catch (Throwable failure) {
      return InterceptAdvice.NOTHING;
    }
  }

  /**
   * Constructors: the exit half. The carried state already holds the class, so there is nothing
   * else to pass.
   *
   * @param carried what {@link #constructorEnter} returned
   */
  public static void constructorExit(Object carried) {
    try {
      if (carried == InterceptAdvice.NOTHING || carried == null) {
        return;
      }
      Object[] replaced = {null, null};
      InterceptAdvice.exitOutOfLine(carried, null, null, null, replaced, "<init>", "()V");
    } catch (Throwable ignored) {
      // A constructor's completion must never be affected by a hook.
    }
  }

  /**
   * Class initializers: the enter half, receiving the class itself.
   *
   * @param targetClass the class being initialized, a constant in the woven code
   * @return the state exit needs
   */
  public static Object staticInitEnter(Class<?> targetClass) {
    try {
      return StaticInitAdvice.dispatchOutOfLine(targetClass);
    } catch (Throwable failure) {
      return null;
    }
  }

  /**
   * Class initializers: the enter half under the name identity.
   *
   * @param className the class being initialized
   * @return the state exit needs
   */
  public static Object staticInitEnter(String className) {
    try {
      return StaticInitAdvice.dispatchOutOfLine(loadClass(className));
    } catch (Throwable failure) {
      return null;
    }
  }

  /**
   * Classifies an enter result: true when the body must be skipped.
   *
   * <p>An ordinary enter returns the state exit needs ({@link InterceptAdvice.EnterState}), which is
   * non-null on every call. The skip signal is a {@link MethodInvocation} returned because the hook
   * decided the body must not run, so this is what the engine asks instead of testing for null.
   *
   * @param carried what the enter hook returned
   * @return true when the target body must be skipped
   */
  public static boolean hookSkipCheck(Object carried) {
    return carried instanceof com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
  }

  /** The value a suppressing interceptor supplied, read by the engine after a suppression. */
  private static final ThreadLocal<Object> SUPPRESSED_VALUE = new ThreadLocal<>();

  /**
   * The value a suppressed target should return, or null when the chain supplied none.
   *
   * <p>Only meaningful immediately after {@link #methodThrowable} returned null on this thread: the
   * engine then returns this value instead of the method's type default.
   *
   * @return the suppressed value, or null
   */
  public static Object hookSuppressedValue() {
    Object value = SUPPRESSED_VALUE.get();
    SUPPRESSED_VALUE.remove();
    return value;
  }

  // --- Constructors: NO_THROWABLE ---------------------------------------------------------------

  /**
   * Constructor entry. Same protocol as an ordinary method (it has a receiver and arguments), but
   * the enter runs after {@code super()} so {@code this} is valid.
   *
   * @param className the declaring class
   * @param methodName the constructor name ({@code "<init>"})
   * @param descriptor the constructor descriptor
   * @param target the object under construction
   * @param arguments the constructor arguments
   * @return the state exit needs
   */
  public static Object constructorEnter(
      String className, String methodName, String descriptor, Object target, Object[] arguments) {
    return methodEnter(className, methodName, descriptor, target, arguments);
  }

  /**
   * Constructor exit under the name identity: runs the after callbacks. There is no return value
   * to replace — a constructor's result is the object itself.
   *
   * @param carried what the name-form {@code constructorEnter} returned
   */
  public static void constructorExit(Object carried, String className) {
    Class<?> targetClass = loadClass(className);
    try {
      if (carried == InterceptAdvice.NOTHING || carried == null) {
        return;
      }
      // The enter result is the EnterState carrier, not the invocation itself; exitOutOfLine
      // accepts either, and a constructor has no return value to replace, so only the invocation
      // and its after callbacks matter.
      Object[] replaced = {null, null};
      InterceptAdvice.exitOutOfLine(carried, targetClass, null, null, replaced, "<init>", "()V");
    } catch (Throwable ignored) {
      // A constructor's completion must never be affected by a hook.
    }
  }

  // --- Class initializer: NO_THROWABLE ----------------------------------------------------------

  /**
   * Class initializer entry under the name identity: one call per class initialization.
   *
   * @param className the class being initialized
   * @return the state exit needs
   */
  public static Object staticInitEnterOnly(String className) {
    return staticInitEnter(className);
  }

  // --- Catch: CATCH -----------------------------------------------------------------------------

  /**
   * The catch protocol, class identity: decide what happens to an exception leaving the method.
   *
   * <p>The woven handler carries the class as a constant, so the reflective method (a catch
   * pointcut is keyed by class and method) is resolved from that class directly instead of through
   * a name lookup.
   *
   * @param targetClass the class declaring the method, a constant in the woven code
   * @param methodName the method name
   * @param descriptor the method descriptor
   * @param thrown the exception
   * @return {@code [throwableToThrowOrNull, suppressedReturnValue]}
   */
  public static Object[] hookThrowable(
      Class<?> targetClass, String methodName, String descriptor, Throwable thrown) {
    try {
      java.lang.reflect.Method method = resolveMethod(targetClass, methodName, descriptor);
      if (targetClass == null || method == null) {
        // The woven class is not resolvable from here (a generated or isolated class). Catch
        // dispatch keys the pointcut by class and method, so without both the only correct answer
        // is to leave the exception as it was.
        return new Object[] {thrown, null};
      }
      return catchDisposition(targetClass, method, thrown);
    } catch (Throwable failure) {
      return new Object[] {thrown, null};
    }
  }

  /**
   * The catch protocol, name identity: decide what happens to an exception leaving the method.
   *
   * @param className the declaring class's internal name
   * @param methodName the method name
   * @param descriptor the method descriptor
   * @param thrown the exception
   * @return {@code [throwableToThrowOrNull, suppressedReturnValue]}
   */
  public static Object[] hookThrowable(
      String className, String methodName, String descriptor, Throwable thrown) {
    try {
      // Catch dispatch matches the pointcut, which is keyed by class and method, so both are
      // needed. The reflective Method is resolved lazily from the descriptor — only a catch hook
      // that inspects the signature pays for that.
      Class<?> targetClass = loadClass(className);
      java.lang.reflect.Method method = resolveMethod(targetClass, methodName, descriptor);
      if (targetClass == null || method == null) {
        // The woven class is not resolvable from here (a generated or isolated class). Catch
        // dispatch keys the pointcut by class and method, so without both the only correct answer
        // is to leave the exception as it was.
        return new Object[] {thrown, null};
      }
      CatchAdvice.CatchDisposition disposition =
          CatchAdvice.dispatch(targetClass, method, thrown, InterceptorHolder.getRegistry());
      return catchDisposition(disposition, thrown);
    } catch (Throwable failure) {
      return new Object[] {thrown, null};
    }
  }

  /** Turns a catch decision into the {@code [throwable, suppressedValue]} the engine reads. */
  private static Object[] catchDisposition(
      Class<?> targetClass, java.lang.reflect.Method method, Throwable thrown) {
    return catchDisposition(
        CatchAdvice.dispatch(targetClass, method, thrown, InterceptorHolder.getRegistry()), thrown);
  }

  private static Object[] catchDisposition(
      CatchAdvice.CatchDisposition disposition, Throwable thrown) {
    if (disposition == null) {
      return new Object[] {thrown, null};
    }
    if (disposition.returnOverridden) {
      // Swallowed, and the method returns the interceptor's value.
      return new Object[] {null, disposition.returnValue};
    }
    if (disposition.replacementException != null) {
      return new Object[] {disposition.replacementException, null};
    }
    if (disposition.suppressed) {
      return new Object[] {null, null};
    }
    return new Object[] {thrown, null};
  }

  /** Loads a class by name, or null when it cannot be resolved from here. */
  private static Class<?> loadClass(String className) {
    if (className == null || className.isEmpty()) {
      return null;
    }
    // The transformer recorded every class it wove. That is the only reliable answer for a
    // generated or isolated class, which Class.forName cannot resolve from a name. Two isolated
    // loaders may define the same name, so the lookup starts with the calling thread's loader —
    // the loader the woven method is running under for a request thread — and only then falls
    // back to the name-only record.
    ClassLoader context = Thread.currentThread().getContextClassLoader();
    if (context != null) {
      Class<?> inContext =
          com.github.cc11001100.weavergirl.weave.SelfTransformer.wovenClass(context, className);
      if (inContext != null) {
        return inContext;
      }
    }
    Class<?> woven =
        com.github.cc11001100.weavergirl.weave.SelfTransformer.wovenClass(className);
    if (woven != null) {
      return woven;
    }
    String binaryName = className.replace('/', '.');
    try {
      if (context != null) {
        try {
          return Class.forName(binaryName, false, context);
        } catch (ClassNotFoundException notThere) {
          // fall through
        }
      }
      return Class.forName(binaryName, false, SelfWeaveHooks.class.getClassLoader());
    } catch (Throwable unavailable) {
      return null;
    }
  }

  /** The reflective method, or null when it cannot be resolved. */
  private static java.lang.reflect.Method resolveMethod(
      Class<?> targetClass, String methodName, String descriptor) {
    if (targetClass == null || methodName == null) {
      return null;
    }
    try {
      return com.github.cc11001100.weavergirl.api.interceptor.MethodDescriptors.resolve(
          targetClass, methodName, descriptor);
    } catch (Throwable unavailable) {
      return null;
    }
  }

  // --- Argument rewrite: REWRITE_ARGUMENTS ------------------------------------------------------

  /**
   * Argument-rewrite entry; the engine writes back whatever this leaves in {@code arguments}.
   *
   * @param targetClass the class declaring the method
   * @param methodName the method name
   * @param descriptor the method descriptor
   * @param arguments the boxed arguments, writable in place
   */
  public static void rewriteArguments(
      String className, String methodName, String descriptor, Object[] arguments) {
    try {
      Class<?> targetClass = loadClass(className);
      if (targetClass == null) {
        return;
      }
      Class<?>[] parameterTypes =
          com.github.cc11001100.weavergirl.api.interceptor.MethodDescriptors
              .parameterTypesOf(targetClass, descriptor);
      AsyncArgumentAdvice.dispatchOutOfLine(
          targetClass, methodName, descriptor, arguments, parameterTypes);
    } catch (Throwable ignored) {
      // A rewrite hook must never change whether the target method runs.
    }
  }

  // --- Field accessor: FIELD_ACCESSOR (carry) ---------------------------------------------------

  /**
   * Field accessor enter; returns the per-access state exit needs.
   *
   * @param targetClass the class declaring the accessor
   * @param methodName the accessor method name ({@code getX}/{@code setX})
   * @param target the receiver, or null for a static field
   * @param arguments the boxed arguments (the written value for a setter)
   * @return the state exit needs, or null
   */
  public static Object fieldEnter(
      String className, String methodName, String descriptor, Object[] arguments, Object target) {
    Class<?> targetClass = loadClass(className);
    try {
      Field field = FieldAdvice.resolveFieldForAccessor(targetClass, methodName);
      if (field == null) {
        return null;
      }
      Object writeValue = arguments.length > 0 ? arguments[0] : null;
      FieldInvocation invocation =
          FieldAdvice.dispatchEnter(targetClass, field, target, writeValue);
      if (invocation != null && arguments.length > 0) {
        // The write-back reads this array, so whatever the interceptor decided must land here
        // BEFORE dispatchEnter releases the invocation back to the pool (release clears it). This
        // is the setter counterpart of the discard fixed in fieldExit: an override or a rejected
        // write was computed by dispatchEnter and then silently thrown away by the write-back
        // putting the original value back.
        if (invocation.isWriteOverridden()) {
          arguments[0] = invocation.getWriteValue();
        } else if (invocation.isWriteSkipped()) {
          // A rejected write must leave the field as it was. The array finishes in the parameter
          // slot, and the setter's subsequent putfield stores it, so the array element has to hold
          // the field's current value. For a getter there are no arguments and the loop is skipped.
          arguments[0] = FieldAdvice.readFieldValue(field, target);
        }
      }
      return invocation;
    } catch (Throwable failure) {
      return null;
    }
  }

  /**
   * Field accessor exit; may replace the value the accessor returns.
   *
   * @param carried what {@link #fieldEnter} returned
   * @param targetClass the class declaring the accessor
   * @param methodName the accessor method name
   * @param returned the value the accessor is about to return
   * @return the value the accessor must return
   */
  public static Object fieldExit(
      Object carried, Object returned, String className, String methodName) {
    Class<?> targetClass = loadClass(className);
    try {
      if (!(carried instanceof FieldInvocation)) {
        return returned;
      }
      FieldInvocation invocation = (FieldInvocation) carried;
      Field field = FieldAdvice.resolveFieldForAccessor(targetClass, methodName);
      // Capture the replacement BEFORE dispatchExit: that method releases the invocation back to
      // the pool, and release() clears it. Reading getReturnValue() afterwards reads the cleared
      // instance (fields null), so a getter's onGet replacement was computed by dispatch, then
      // discarded here, and the woven method returned the original value.
      Object override = invocation.isReturnOverridden() ? invocation.getReturnValue() : null;
      FieldAdvice.dispatchExit(invocation, targetClass, field, returned, null);
      return override == null ? returned : override;
    } catch (Throwable failure) {
      return returned;
    }
  }

  // --- Static initializer: NO_THROWABLE (carry) -------------------------------------------------

  /**
   * Class initializer exit; runs the after callbacks against the same invocation.
   *
   * <p>One signature serves both identity forms: the engine emits {@code exit(carried)} for both, and
   * the invocation already carries the class, so nothing else is needed.
   *
   * @param carried what {@link #staticInitEnter(String)} returned
   */
  public static void staticInitExit(Object carried) {
    try {
      StaticInitAdvice.dispatchExitOutOfLine(carried);
    } catch (Throwable ignored) {
      // A class initializer's completion must never be affected by a hook.
    }
  }
}
