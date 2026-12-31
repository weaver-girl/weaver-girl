package com.github.cc11001100.weavergirl.core;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.function.Consumer;

/**
 * Reusable Interceptor implementations for WeaverGirl builders.
 *
 * <p><strong>Why the callback is called through a bound {@link MethodHandle}.</strong> A builder hook
 * is a lambda, and a lambda's concrete class is named after the call site that created it: two hooks
 * (or a replaced hook) are two classes. Calling {@code callback.accept(invocation)} from this
 * interceptor is one {@code invokeinterface} call site whose receiver therefore sees a single type
 * after a warm-up; the first swap of a hook's implementation adds a second type and C2 invalidates
 * the call site ({@code class_check}; measured 4–5 deopts of this class per swap — see
 * {@code docs/jit-regression.md} round 22).
 *
 * <p>Binding the callback once, at construction ({@code Consumer.accept} bound to it), moves the
 * varying type out of this class's constant pool: the call site here is
 * {@code handle.invoke(invocation)}, which the JVM inlines against whatever the handle's LambdaForm
 * is. Replacing a hook rebinds a handle; it does not change a type this call site can observe.
 * Measured on the dispatch shapes: lambda field and static method reference both deopt on swap; a
 * bound handle does not (only {@code Invokers.checkCustomized}, a JDK adaptive-path artifact, and
 * that is one line, not this interceptor).
 *
 * <p>The handle is bound to a {@code Consumer}, so a handler that later gains a per-hook slot can
 * still be looked up by its own identity; the binding is a no-op when the callback is null.
 */
final class BuilderInterceptors {

  private BuilderInterceptors() {}

  /** The {@code Consumer.accept} signature every callback is bound as. */
  private static final MethodType CONSUMER_ACCEPT = MethodType.methodType(void.class, Object.class);

  /**
   * Binds a callback to a handle whose invoke call sites this class owns.
   *
   * <p>A binding failure leaves the callback on the direct {@code Consumer} path, so a hook never
   * silently stops firing.
   */
  static CallbackDispatch bind(Consumer<MethodInvocation> callback) {
    if (callback == null) {
      return CallbackDispatch.EMPTY;
    }
    try {
      // Consumer.accept is a public method of a public interface, so the lookup this class
      // already has can resolve it; bindTo does not need access to the lambda's own class.
      MethodHandle handle =
          MethodHandles.lookup()
              .findVirtual(Consumer.class, "accept", CONSUMER_ACCEPT)
              .bindTo(callback);
      return new CallbackDispatch(callback, handle);
    } catch (Throwable unbound) {
      return new CallbackDispatch(callback, null);
    }
  }

  /**
   * The callback plus a bound handle through which every builder interceptor invokes it.
   *
   * <p>One concrete type for all callbacks is the point: the field's class is what the call site
   * would otherwise specialise on, and here it is a fixed one. The fallback field keeps the
   * original path when binding failed.
   */
  static final class CallbackDispatch {
    static final CallbackDispatch EMPTY = new CallbackDispatch(null, null);

    private final Consumer<MethodInvocation> callback;
    private final MethodHandle handle;

    private CallbackDispatch(Consumer<MethodInvocation> callback, MethodHandle handle) {
      this.callback = callback;
      this.handle = handle;
    }

    /** Calls the callback; never throws past the caller's guard. */
    void invoke(MethodInvocation invocation) {
      MethodHandle bound = handle;
      if (bound != null) {
        try {
          // `invoke` (not `invokeExact`): the parameter is typed MethodInvocation while the
          // handle's signature takes Object, and invokeExact requires an exact static-type match.
          // With a mismatch the JVM routes invokeExact through the generic invoker, which measured
          // ~1000 ns/call on this path (docs/jit-regression.md round 23).
          bound.invoke(invocation);
          return;
        } catch (Throwable handleFailure) {
          // A handle that cannot adapt this call falls back to the direct path; the callback is
          // still the same object, so behaviour is unchanged.
        }
      }
      if (callback != null) {
        callback.accept(invocation);
      }
    }
  }

  /** Interceptor that delegates before() to a callback. */
  static class BeforeCallbackInterceptor implements Interceptor {
    private final CallbackDispatch callback;
    private final Interceptor existing;

    BeforeCallbackInterceptor(Consumer<MethodInvocation> callback, Interceptor existing) {
      this.callback = bind(callback);
      this.existing = existing;
    }

    @Override
    public void before(MethodInvocation invocation) {
      callback.invoke(invocation);
    }

    @Override
    public void after(MethodInvocation invocation) {
      if (existing != null) existing.after(invocation);
    }

    @Override
    public void onException(MethodInvocation invocation) {
      if (existing != null) existing.onException(invocation);
    }
  }

  /** Interceptor that delegates after() to a callback. */
  static class AfterCallbackInterceptor implements Interceptor {
    private final CallbackDispatch callback;
    private final Interceptor existing;

    AfterCallbackInterceptor(Consumer<MethodInvocation> callback, Interceptor existing) {
      this.callback = bind(callback);
      this.existing = existing;
    }

    @Override
    public void before(MethodInvocation invocation) {
      if (existing != null) existing.before(invocation);
    }

    @Override
    public void after(MethodInvocation invocation) {
      callback.invoke(invocation);
    }

    @Override
    public void onException(MethodInvocation invocation) {
      if (existing != null) existing.onException(invocation);
    }
  }

  /** Interceptor that delegates onException() to a callback. */
  static class OnExceptionCallbackInterceptor implements Interceptor {
    private final CallbackDispatch callback;
    private final Interceptor existing;

    OnExceptionCallbackInterceptor(Consumer<MethodInvocation> callback, Interceptor existing) {
      this.callback = bind(callback);
      this.existing = existing;
    }

    @Override
    public void before(MethodInvocation invocation) {
      if (existing != null) existing.before(invocation);
    }

    @Override
    public void after(MethodInvocation invocation) {
      if (existing != null) existing.after(invocation);
    }

    @Override
    public void onException(MethodInvocation invocation) {
      callback.invoke(invocation);
    }

    @Override
    public void afterFinally(MethodInvocation invocation) {
      if (existing != null) existing.afterFinally(invocation);
    }
  }

  /** Interceptor that delegates afterFinally() to a callback. */
  static class FinallyCallbackInterceptor implements Interceptor {
    private final CallbackDispatch callback;
    private final Interceptor existing;

    FinallyCallbackInterceptor(Consumer<MethodInvocation> callback, Interceptor existing) {
      this.callback = bind(callback);
      this.existing = existing;
    }

    @Override
    public void before(MethodInvocation invocation) {
      if (existing != null) existing.before(invocation);
    }

    @Override
    public void after(MethodInvocation invocation) {
      if (existing != null) existing.after(invocation);
    }

    @Override
    public void onException(MethodInvocation invocation) {
      if (existing != null) existing.onException(invocation);
    }

    @Override
    public void afterFinally(MethodInvocation invocation) {
      callback.invoke(invocation);
    }
  }
}
