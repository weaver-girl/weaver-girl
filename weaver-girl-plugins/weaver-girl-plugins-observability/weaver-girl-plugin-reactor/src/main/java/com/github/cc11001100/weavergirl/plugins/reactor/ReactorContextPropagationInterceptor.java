package com.github.cc11001100.weavergirl.plugins.reactor;

import com.github.cc11001100.weavergirl.api.context.ContextPropagators;
import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;

/**
 * {@link Interceptor} that replaces the downstream {@code Subscriber} argument of {@code
 * Flux.subscribe} / {@code Mono.subscribe} with a context-carrying wrapper.
 *
 * <p>The capture happens here, on the subscribing thread, which is the only place the application's
 * context exists before Reactor hands the signal to a scheduler. The wrapper then restores that
 * snapshot around every callback it forwards, so a {@code onNext} delivered by a {@code publishOn}
 * worker thread runs with the tenant, span and MDC values of the request that subscribed.
 *
 * <p>Only a {@code CoreSubscriber} is wrapped, and only when Reactor's own {@code CoreSubscriber}
 * type is resolvable from the target class's loader:
 *
 * <ul>
 *   <li>A plain {@code org.reactivestreams.Subscriber} is left alone. Reactor wraps such a
 *       subscriber in {@code StrictSubscriber} itself; replacing it with a proxy would bypass that
 *       Reactive Streams contract guard, which is not this plugin's decision to make.
 *   <li>When Reactor cannot be resolved from the target class's loader (a class named
 *       {@code reactor.core.publisher.Flux} defined by an unrelated loader), there is no
 *       subscription to carry context across and the interceptor is a no-op.
 * </ul>
 *
 * <p>A subscriber that is already one of this plugin's wrappers is skipped, so a pipeline that
 * reaches the same subscriber through more than one seam wraps it once.
 */
final class ReactorContextPropagationInterceptor implements Interceptor {

  private final boolean enabled;

  ReactorContextPropagationInterceptor(boolean enabled) {
    this.enabled = enabled;
  }

  @Override
  public void before(MethodInvocation invocation) {
    if (!enabled || invocation == null || invocation.getArgumentCount() == 0) {
      return;
    }
    Object downstream = invocation.getArgument(0);
    if (downstream == null || SubscriberContextWrapper.isWrapper(downstream)) {
      return;
    }
    Class<?> coreSubscriber = SubscriberContextWrapper.coreSubscriberType(invocation.getTargetClass());
    if (coreSubscriber == null || !coreSubscriber.isInstance(downstream)) {
      return;
    }
    invocation.setArgument(
        0, SubscriberContextWrapper.wrap(downstream, ContextPropagators.capture(), coreSubscriber));
  }
}
