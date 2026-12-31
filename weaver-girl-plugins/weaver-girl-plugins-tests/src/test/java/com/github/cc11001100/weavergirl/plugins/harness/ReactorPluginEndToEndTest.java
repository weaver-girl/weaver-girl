package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.reactor.ReactorPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The Reactor plugin, exercised against real {@code Flux} / {@code Mono} publishers.
 *
 * <p>The plugin's join point is {@code bySuperClass(Flux|Mono) + methodPattern("subscribe|onAssembly")}.
 * Every publisher is a final subclass that declares {@code subscribe(CoreSubscriber)} itself
 * ({@code FluxJust}, {@code MonoJust}), so the plan the engine emits for a loaded publisher is the
 * concrete method on that publisher. A test that only asserted the matcher string would pass while
 * a real subscription published nothing; this one subscribes.
 *
 * <p>Both assertions are required halves: a subscription at threshold 0 must publish
 * {@code slow-reactor}, and a subscription above a large threshold must publish nothing at all —
 * otherwise a plugin that publishes on every call, or one that publishes never, would both look
 * green.
 */
class ReactorPluginEndToEndTest extends HarnessSupport {

  private static final String FLUX_JUST = "reactor.core.publisher.FluxJust";
  private static final String MONO_JUST = "reactor.core.publisher.MonoJust";

  @Test
  void aFluxAndMonoSubscriptionPublishSlowReactor() throws Exception {
    Class<?> fluxJust = Class.forName(FLUX_JUST);
    Class<?> monoJust = Class.forName(MONO_JUST);

    try (PluginTestHarness harness =
        harness().config("reactor", "slowSubscribeThreshold", "0").install(new ReactorPlugin())) {
      harness.weave(fluxJust, monoJust);

      // Flux.just with one value yields FluxJust; two values yield FluxArray, which is a different
      // class this plan does not cover. A BaseSubscriber makes the call land on the publisher's own
      // subscribe(CoreSubscriber) rather than the Consumer overload's wrapper.
      Flux.just("a").subscribe(new BaseSubscriber<String>() {});
      Mono.just("c").subscribe(new BaseSubscriber<String>() {});

      InterceptorEvent fluxSubscribe = onClass("FluxJust");
      assertNotNull(fluxSubscribe, "a Flux subscription must publish slow-reactor\n" + record());
      assertEquals("subscribe", fluxSubscribe.getMethodName());

      InterceptorEvent monoSubscribe = onClass("MonoJust");
      assertNotNull(monoSubscribe, "a Mono subscription must publish slow-reactor\n" + record());
      assertEquals("subscribe", monoSubscribe.getMethodName());
    }
  }

  @Test
  void aSubscriptionBelowTheThresholdPublishesNothing() throws Exception {
    Class<?> fluxJust = Class.forName(FLUX_JUST);

    try (PluginTestHarness harness =
        harness()
            .config("reactor", "slowSubscribeThreshold", "100000")
            .install(new ReactorPlugin())) {
      harness.weave(fluxJust);

      Flux.just("a").subscribe(new BaseSubscriber<String>() {});

      assertNull(
          event("reactor", "slow-reactor"),
          "a fast subscription must not publish slow-reactor\n" + record());
    }
  }

  private InterceptorEvent onClass(String simpleName) {
    for (InterceptorEvent event : eventsOfPlugin("reactor")) {
      if ("slow-reactor".equals(event.getType()) && simpleName.equals(event.getClassName())) {
        return event;
      }
    }
    return null;
  }
}
