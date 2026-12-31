package com.github.cc11001100.weavergirl.plugins.reactor;

import com.github.cc11001100.weavergirl.api.context.ContextScope;
import com.github.cc11001100.weavergirl.api.context.ContextSnapshot;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The factory for downstream-subscriber wrappers that carry a captured context snapshot.
 *
 * <p>Reactor delivers values on whatever thread an operator chose ({@code publishOn},
 * {@code subscribeOn}, a scheduler worker), while the capture happens where the application calls
 * {@code subscribe()} — its own thread. The plugin therefore wraps the <em>downstream</em>
 * subscriber reactor hands to its operator chain: every {@code onSubscribe}, {@code onNext},
 * {@code onError} and {@code onComplete} the wrapper forwards runs with the captured snapshot
 * activated, and the executing thread's prior context is restored afterwards. Callbacks the
 * application registered (a lambda consumer, a {@code BaseSubscriber} hook, a servlet-side
 * {@code doOnNext}) then see the same {@code ThreadContext}, tenant, span and MDC values they
 * would see on the subscribing thread — and the worker thread keeps none of them once the callback
 * returns.
 *
 * <h3>Why a JDK proxy and not a plugin class</h3>
 *
 * <p>The wrapper has to be a {@code reactor.core.CoreSubscriber}: {@code Operators.toCoreSubscriber}
 * returns the subscriber unchanged only when it already is one, and wraps anything else in a
 * {@code StrictSubscriber} (which changes the request/cancel semantics). The plugin jar
 * deliberately carries no compile dependency on Reactor — a capability jar is one shaded artifact
 * with no third-party classes — so the interface type is resolved at runtime from the target class's
 * own loader. A {@link Proxy} implements that exact {@code CoreSubscriber} class object, so an
 * {@code instanceof}/{@code checkcast} in Reactor code succeeds and the wrapper passes straight
 * through the optimized operator chain. It also forwards {@code currentContext()} to the delegate,
 * so {@code contextWrite}'s values are not shadowed.
 *
 * <h3>Compatibility cost</h3>
 *
 * <p>The proxy is only a {@code CoreSubscriber}, so it is not a {@code Fuseable} subscriber and not
 * a {@code Fuseable.ConditionalSubscriber}: Reactor's fused and conditional fast paths are off for
 * this subscription (correct behaviour, extra queue/hop overhead), and each delivered signal pays
 * one {@link ContextSnapshot#activate()} (a capture and a restore of the executing thread's own
 * context) plus one reflective {@code Method.invoke}. See
 * {@code docs/context-propagation-guide.md} for the measured shape of that cost and the
 * {@code propagateContext=false} switch.
 *
 * <p>Only a subscriber that <em>is already</em> a {@code CoreSubscriber} is wrapped: replacing a
 * plain {@code org.reactivestreams.Subscriber} with a proxy would bypass Reactor's
 * {@code StrictSubscriber} guard, which is a Reactive Streams contract question the plugin should
 * not decide. Such a subscriber therefore keeps the unpropagated path.
 *
 * @since 1.1.0
 */
final class SubscriberContextWrapper {

  private static final AtomicLong WRAPPED = new AtomicLong();

  /**
   * The {@code CoreSubscriber} interface as the target class's loader sees it, cached per class.
   *
   * <p>A {@link ClassValue} ties the cache entry to the class's lifetime, so an isolated loader
   * (a plugin jar, a Boot fat-jar loader) that defines its own Reactor copy gets its own entry and
   * no reference outlives the loader. Answers null when Reactor is not on that loader's path.
   */
  private static final ClassValue<Class<?>> CORE_SUBSCRIBER =
      new ClassValue<Class<?>>() {
        @Override
        protected Class<?> computeValue(Class<?> type) {
          ClassLoader loader = type.getClassLoader();
          try {
            return Class.forName("reactor.core.CoreSubscriber", false, loader);
          } catch (Throwable unavailable) {
            return null;
          }
        }
      };

  private SubscriberContextWrapper() {}

  /** How many downstream subscribers have been wrapped since the JVM started (diagnostics). */
  static long wrappedCount() {
    return WRAPPED.get();
  }

  /** The {@code CoreSubscriber} interface type visible from {@code via}, or null when absent. */
  static Class<?> coreSubscriberType(Class<?> via) {
    return via == null ? null : CORE_SUBSCRIBER.get(via);
  }

  /** Whether {@code candidate} is a wrapper this class created. */
  static boolean isWrapper(Object candidate) {
    return handlerOf(candidate) != null;
  }

  /** The handler behind a wrapper, or null when {@code candidate} is not one. */
  static ContextCarryingHandler handlerOf(Object candidate) {
    if (candidate == null || !Proxy.isProxyClass(candidate.getClass())) {
      return null;
    }
    InvocationHandler handler = Proxy.getInvocationHandler(candidate);
    return handler instanceof ContextCarryingHandler ? (ContextCarryingHandler) handler : null;
  }

  /**
   * Wrap {@code delegate} so each callback runs with {@code snapshot} activated.
   *
   * @param delegate the downstream subscriber the application supplied
   * @param snapshot the context captured on the subscribing thread
   * @param coreSubscriber the {@code CoreSubscriber} interface to implement
   * @return the wrapper, or {@code delegate} when it already is one
   */
  static Object wrap(Object delegate, ContextSnapshot snapshot, Class<?> coreSubscriber) {
    if (delegate == null || coreSubscriber == null) {
      return delegate;
    }
    if (isWrapper(delegate)) {
      return delegate;
    }
    Object wrapper =
        Proxy.newProxyInstance(
            delegate.getClass().getClassLoader(),
            new Class<?>[] {coreSubscriber},
            new ContextCarryingHandler(delegate, snapshot));
    WRAPPED.incrementAndGet();
    return wrapper;
  }

  /**
   * Forwards every {@code Subscriber} call to the delegate with the snapshot activated.
   *
   * <p>The activation is one {@link ContextSnapshot#activate()} per callback. That captures the
   * executing thread's current context, restores the subscription's context, and on {@code close()}
   * restores the thread's prior values. A worker thread therefore never keeps a subscription's
   * context after the callback returns — which is what keeps a pool thread from carrying one
   * request's tenant into the next.
   */
  static final class ContextCarryingHandler implements InvocationHandler {

    private final Object delegate;
    private final ContextSnapshot snapshot;

    ContextCarryingHandler(Object delegate, ContextSnapshot snapshot) {
      this.delegate = delegate;
      this.snapshot = snapshot;
    }

    /** The captured snapshot, for diagnostics and tests. */
    ContextSnapshot context() {
      return snapshot;
    }

    /** The wrapped subscriber. */
    Object delegate() {
      return delegate;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
      if (method.getDeclaringClass() == Object.class) {
        // A proxy is a distinct object: forwarding equals/hashCode to the delegate would make the
        // proxy compare equal to it while the delegate still compared unequal to the proxy, and
        // any HashSet/HashMap holding both would then misbehave.
        return invokeObjectMethod(proxy, method, args);
      }
      try (ContextScope ignored = snapshot.activate()) {
        try {
          return method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
          // A callback that throws (onError forwarding an application error, a cancelled
          // subscription) must throw that same throwable, not a wrapped one.
          throw e.getCause();
        }
      }
    }

    private static Object invokeObjectMethod(Object proxy, Method method, Object[] args) {
      String name = method.getName();
      if ("hashCode".equals(name)) {
        return Integer.valueOf(System.identityHashCode(proxy));
      }
      if ("equals".equals(name)) {
        return Boolean.valueOf(proxy == (args == null || args.length == 0 ? null : args[0]));
      }
      return "ContextCarryingSubscriber";
    }

    @Override
    public String toString() {
      return "ContextCarryingSubscriber[" + delegate.getClass().getName() + "]";
    }
  }
}
