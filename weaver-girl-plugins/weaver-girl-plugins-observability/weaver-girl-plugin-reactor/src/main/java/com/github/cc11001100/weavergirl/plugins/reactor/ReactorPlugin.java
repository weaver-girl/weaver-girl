package com.github.cc11001100.weavergirl.plugins.reactor;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.TimingInterceptor;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.plugin.AbstractPlugin;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;

/**
 * Project Reactor instrumentation plugin. Times subscription, which is the moment a cold publisher
 * starts its work, and operator assembly, which is where a pipeline is built, and carries the
 * caller's context across the threads Reactor runs the pipeline on.
 *
 * <p>{@code Flux} and {@code Mono} are abstract classes every publisher extends, so they are matched
 * by superclass. {@code subscribe} starts the flow and {@code onAssembly} wraps each operator.
 *
 * <p>Context propagation hooks the method that receives the downstream subscriber — {@code
 * subscribe(Subscriber)} on {@code Flux}/{@code Mono}, and the {@code subscribe(CoreSubscriber)}
 * implementations every operator overrides — and replaces that subscriber with a wrapper that
 * activates the subscribing thread's snapshot around each callback. Without it a {@code
 * publishOn}/{@code subscribeOn} pipeline runs the application's {@code onNext} on a scheduler
 * thread that never saw the request's {@code ThreadContext}; with it the values follow the
 * subscription. See {@code docs/context-propagation-guide.md} for the cost and the limitations
 * (Reactor's fused fast path is off for a wrapped subscription, and a plain {@code Subscriber} is
 * left untouched).
 *
 * <p>Configuration:
 *
 * <ul>
 *   <li>{@code slowSubscribeThreshold} — Slow subscribe threshold in ms (default: 200)
 *   <li>{@code propagateContext} — Carry the caller's context across Reactor threads (default:
 *       true)
 *   <li>{@code enabled} — Enable/disable (default: true)
 * </ul>
 */
public class ReactorPlugin extends AbstractPlugin {

  private long slowSubscribeThresholdMs = 200;
  private boolean enabled = true;
  private boolean propagateContext = true;

  private static final String FLUX = "reactor.core.publisher.Flux";
  private static final String MONO = "reactor.core.publisher.Mono";
  private static final String SUBSCRIBER = "org.reactivestreams.Subscriber";
  private static final String CORE_SUBSCRIBER = "reactor.core.CoreSubscriber";

  @Override
  public String name() {
    return "reactor";
  }

  @Override
  public String instrumentedLibrary() {
    return "reactor.core.publisher.Mono";
  }

  @Override
  public void init(PluginContext context) {
    slowSubscribeThresholdMs = context.getConfigLong("slowSubscribeThreshold", 200);
    enabled = context.getConfigBoolean("enabled", true);
    propagateContext = context.getConfigBoolean("propagateContext", true);
  }

  @Override
  public void registerInterceptors(InterceptorRegistry registry) {
    if (!enabled) return;

    TimingInterceptor timing =
        new TimingInterceptor(name(), "slow-reactor", "reactor-error", slowSubscribeThresholdMs);

    for (String publisher : new String[] {FLUX, MONO}) {
      registry.register(
          interceptSubclassOf(publisher)
              .methodPattern("subscribe|onAssembly")
              .around(timing::before, timing::after)
              .onException(timing::onException)
              .priority(10)
              .build());
    }

    if (!propagateContext) return;

    Interceptor propagate = new ReactorContextPropagationInterceptor(true);

    // The public entry: Flux.subscribe(Subscriber) and Mono.subscribe(Subscriber), both
    // `public final` on the two base classes. Every lambda overload (`subscribe(Consumer...)`,
    // `subscribe()` with no arguments) ends up calling this method, and it is final, so it is
    // woven on the base class itself rather than on a subclass.
    registry.register(
        buildContextDefinition(
            "reactor-context-subscribe-flux",
            ClassMatcher.byName(FLUX),
            MethodMatcher.bySignature("subscribe", SUBSCRIBER),
            propagate));
    registry.register(
        buildContextDefinition(
            "reactor-context-subscribe-mono",
            ClassMatcher.byName(MONO),
            MethodMatcher.bySignature("subscribe", SUBSCRIBER),
            propagate));

    // The operator seam: a publisher that implements OptimizableOperator (every operator built by
    // an assembly method) overrides subscribe(CoreSubscriber) to assemble its chain. Wrapping here
    // also covers `subscribe(CoreSubscriber)` calls made by Reactor itself (`subscribeWith`), which
    // never pass through subscribe(Subscriber).
    registry.register(
        buildContextDefinition(
            "reactor-context-operator-flux",
            ClassMatcher.bySuperClass(FLUX),
            MethodMatcher.bySignature("subscribe", CORE_SUBSCRIBER),
            propagate));
    registry.register(
        buildContextDefinition(
            "reactor-context-operator-mono",
            ClassMatcher.bySuperClass(MONO),
            MethodMatcher.bySignature("subscribe", CORE_SUBSCRIBER),
            propagate));
  }

  /**
   * A context hook has to rewrite an argument, so it needs {@link
   * InterceptorDefinition.AdviceMode#ARGUMENT_REWRITE} rather than the standard advice. It runs
   * before any other reactor hook so the downstream subscriber is already a wrapper when a later
   * hook observes the call.
   */
  private InterceptorDefinition buildContextDefinition(
      String name, ClassMatcher classMatcher, MethodMatcher methodMatcher, Interceptor interceptor) {
    return new InterceptorDefinition(
        name,
        new Pointcut(classMatcher, methodMatcher),
        interceptor,
        -100,
        InterceptorDefinition.AdviceMode.ARGUMENT_REWRITE);
  }
}
