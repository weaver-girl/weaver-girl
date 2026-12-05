package com.github.cc11001100.weavergirl.core.interceptor;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adapts an arbitrary object to {@link Interceptor} by binding its methods the way Byte Buddy's
 * {@code MethodDelegation} does.
 *
 * <p>The interface contract requires {@code before}/{@code after}/{@code onException} with a
 * {@link MethodInvocation} parameter. A plugin author usually has a plain object whose methods take
 * whatever they need — the call, the target, the arguments, the result — and having to rewrite them
 * into the interface shape is the friction this removes.
 *
 * <p>A candidate method is selected by <strong>name</strong> ({@code before}, {@code after},
 * {@code onException}, {@code afterFinally}, {@code around}) and, for each parameter, by what it
 * can be bound to, in this order:
 *
 * <ul>
 *   <li>{@link MethodInvocation} — the call itself;
 *   <li>{@code Object[]} — the arguments;
 *   <li>{@code Throwable} — the exception, on the exception phase only;
 *   <li>{@code Object} — the return value, on the after/finally phases only;
 *   <li>the target's own declared type — the receiver.
 * </ul>
 *
 * <p>The binding is resolved once per name, at construction, so a per-call callback costs one
 * cached reflective invoke rather than a method scan.
 *
 * @since 1.0.0
 */
public final class MethodDelegation implements Interceptor {

  /** The delegate whose methods are invoked. */
  private final Object delegate;

  /** One resolved binding per phase, or null when the delegate has no method for it. */
  private final Binding beforeBinding;
  private final Binding afterBinding;
  private final Binding exceptionBinding;
  private final Binding finallyBinding;
  private final Binding aroundBinding;

  private MethodDelegation(Object delegate) {
    this.delegate = delegate;
    this.beforeBinding = resolve("before", false, false);
    this.afterBinding = resolve("after", true, false);
    this.exceptionBinding = resolve("onException", false, true);
    this.finallyBinding = resolve("afterFinally", true, true);
    this.aroundBinding = resolve("around", false, false);
  }

  /**
   * Adapt {@code delegate} to an interceptor.
   *
   * @param delegate the object whose methods handle the callbacks
   * @return an interceptor that forwards to it
   */
  public static Interceptor to(Object delegate) {
    if (delegate == null) {
      throw new IllegalArgumentException("delegate must not be null");
    }
    return new MethodDelegation(delegate);
  }

  @Override
  public void before(MethodInvocation invocation) {
    if (beforeBinding != null) {
      beforeBinding.invoke(delegate, invocation, null);
    }
  }

  @Override
  public void after(MethodInvocation invocation) {
    if (afterBinding != null) {
      afterBinding.invoke(delegate, invocation, null);
    }
  }

  @Override
  public void onException(MethodInvocation invocation) {
    if (exceptionBinding != null) {
      exceptionBinding.invoke(delegate, invocation, invocation.getThrowable());
    }
  }

  @Override
  public void afterFinally(MethodInvocation invocation) {
    if (finallyBinding != null) {
      finallyBinding.invoke(delegate, invocation, invocation.getThrowable());
    }
  }

  @Override
  public void around(MethodInvocation invocation) {
    if (aroundBinding != null) {
      aroundBinding.invoke(delegate, invocation, null);
    }
  }

  @Override
  public boolean hasAround() {
    return aroundBinding != null;
  }

  /**
   * Finds the delegate method for one phase and pre-computes how each parameter is sourced.
   *
   * <p>Several overloads may match; the one with the most specific parameters wins (a
   * {@link MethodInvocation} parameter is more specific than a bare {@code Object}). A tie is
   * broken by the first declared method, so selection is stable.
   */
  private Binding resolve(String phase, boolean seesReturnValue, boolean seesThrowable) {
    Method[] methods = delegate.getClass().getMethods();
    Binding best = null;
    for (int i = 0; i < methods.length; i++) {
      Method method = methods[i];
      if (!method.getName().equals(phase) || Modifier.isStatic(method.getModifiers())) {
        continue;
      }
      if (method.getDeclaringClass() == Interceptor.class) {
        continue; // the interface's own no-op default
      }
      Binding candidate = bind(method, seesReturnValue, seesThrowable);
      if (candidate != null && (best == null || candidate.specificity > best.specificity)) {
        best = candidate;
      }
    }
    return best;
  }

  /** How one method parameter is sourced when the timing method is invoked. */
  private enum Source {
    /** The invocation being intercepted. */
    INVOCATION,
    /** The argument array. */
    ARGUMENTS,
    /** The thrown exception. */
    THROWABLE,
    /** The return value. */
    RETURN_VALUE,
    /** The receiver. */
    TARGET
  }

  /**
   * One resolved method: the reflective handle plus, per parameter, where its value comes from.
   *
   * @param method the delegate's method
   * @param sources one entry per parameter
   * @param specificity how many parameters are not the generic {@code Object} fallback
   */
  private static final class Binding {
    final Method method;
    final Source[] sources;
    final int specificity;

    Binding(Method method, Source[] sources, int specificity) {
      this.method = method;
      this.sources = sources;
      this.specificity = specificity;
    }

    void invoke(Object delegate, MethodInvocation invocation, Throwable throwable) {
      Object[] args = new Object[sources.length];
      for (int i = 0; i < sources.length; i++) {
        switch (sources[i]) {
          case INVOCATION:
            args[i] = invocation;
            break;
          case ARGUMENTS:
            args[i] = invocation.getArguments();
            break;
          case THROWABLE:
            args[i] = throwable;
            break;
          case RETURN_VALUE:
            args[i] = invocation.getReturnValue();
            break;
          case TARGET:
            // Byte Buddy's @This is the instrumented receiver, which is what a delegate that asks
            // for the target's type wants; a static method has none, so the delegate stands in.
            Object receiver = invocation.getTarget();
            args[i] = receiver != null ? receiver : delegate;
            break;
          default:
            args[i] = null;
        }
      }
      try {
        method.invoke(delegate, args);
      } catch (java.lang.reflect.InvocationTargetException e) {
        Throwable cause = e.getCause();
        if (cause instanceof RuntimeException) {
          throw (RuntimeException) cause;
        }
        if (cause instanceof Error) {
          throw (Error) cause;
        }
        throw new RuntimeException(cause);
      } catch (IllegalAccessException e) {
        throw new IllegalStateException(
            "Method delegation could not access " + method.getName(), e);
      }
    }
  }

  /**
   * Binds one method, or null when a parameter cannot be sourced.
   *
   * <p>The order is deliberate: {@link MethodInvocation} first, then the receiver's exact type,
   * then the argument array, then the exception, then the return value, and {@code Object} last —
   * so a {@code Object} parameter means "whatever is left" and never silently swallows the
   * invocation.
   */
  private Binding bind(Method method, boolean seesReturnValue, boolean seesThrowable) {
    Class<?>[] parameterTypes = method.getParameterTypes();
    Source[] sources = new Source[parameterTypes.length];
    int specificity = 0;
    for (int i = 0; i < parameterTypes.length; i++) {
      Class<?> type = parameterTypes[i];
      Source source;
      if (type == MethodInvocation.class) {
        source = Source.INVOCATION;
        specificity++;
      } else if (type == Object[].class) {
        source = Source.ARGUMENTS;
        specificity++;
      } else if (seesThrowable && Throwable.class.isAssignableFrom(type)) {
        source = Source.THROWABLE;
        specificity++;
      } else if (type == Object.class && seesReturnValue) {
        source = Source.RETURN_VALUE;
      } else if (type.isAssignableFrom(delegate.getClass())) {
        // The receiver's own type: the only parameter a plain object commonly needs.
        source = Source.TARGET;
        specificity++;
      } else {
        return null;
      }
      sources[i] = source;
    }
    return new Binding(method, sources, specificity);
  }

  /**
   * Cache of the receiver type to its delegation-capable view; kept so a repeated
   * {@code to(...)} on the same class does not rescan.
   *
   * <p>Only the receiver's type is retained, never an instance, so nothing here keeps a plugin's
   * object alive.
   */
  private static final ConcurrentHashMap<Class<?>, Boolean> DELEGATION_CAPABLE =
      new ConcurrentHashMap<>();

  /**
   * Whether {@code type} has any method this adapter can bind.
   *
   * @param type the delegate's class
   * @return true when at least one phase has a bindable method
   */
  public static boolean supports(Class<?> type) {
    if (type == null) {
      return false;
    }
    Boolean cached = DELEGATION_CAPABLE.get(type);
    if (cached != null) {
      return cached;
    }
    boolean capable = false;
    for (String phase : new String[] {"before", "after", "onException", "afterFinally", "around"}) {
      for (Method method : type.getMethods()) {
        if (method.getName().equals(phase) && !Modifier.isStatic(method.getModifiers())
            && method.getDeclaringClass() != Interceptor.class) {
          capable = true;
          break;
        }
      }
      if (capable) {
        break;
      }
    }
    DELEGATION_CAPABLE.put(type, capable);
    return capable;
  }
}
