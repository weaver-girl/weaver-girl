package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.rxjava.RxJavaPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import org.junit.jupiter.api.Test;

/**
 * The RxJava plugin, exercised against real RxJava 3 sources.
 *
 * <p>The plugin's join point is {@code bySuperClass(Observable|Flowable) + method("subscribeActual")}.
 * {@code subscribeActual} is where {@code subscribe} hands the real work off, and every source
 * declares it itself ({@code ObservableJust}, {@code FlowableJust}), so a loaded source is woven
 * on that concrete method. A subscription that only ran through a mock would prove nothing; these
 * subscribe for real and require the event.
 *
 * <p>The second half is the negative control: a subscription under a threshold it cannot reach must
 * publish nothing, so "published once per subscribe" cannot stand in for "published when slow".
 */
class RxJavaPluginEndToEndTest extends HarnessSupport {

  private static final String OBSERVABLE_JUST =
      "io.reactivex.rxjava3.internal.operators.observable.ObservableJust";
  private static final String FLOWABLE_JUST =
      "io.reactivex.rxjava3.internal.operators.flowable.FlowableJust";

  @Test
  void anObservableAndFlowableSubscriptionPublishSlowRxjava() throws Exception {
    Class<?> observableJust = Class.forName(OBSERVABLE_JUST);
    Class<?> flowableJust = Class.forName(FLOWABLE_JUST);

    try (PluginTestHarness harness =
        harness().config("rxjava", "slowSubscribeThreshold", "0").install(new RxJavaPlugin())) {
      harness.weave(observableJust, flowableJust);

      io.reactivex.rxjava3.core.Observable.just("x").subscribe(value -> {});
      io.reactivex.rxjava3.core.Flowable.just("y").subscribe(
          value -> {},
          failure -> {});

      InterceptorEvent observableSubscribe = onClass("ObservableJust");
      assertNotNull(
          observableSubscribe, "an Observable subscription must publish slow-rxjava\n" + record());
      assertEquals("subscribeActual", observableSubscribe.getMethodName());

      InterceptorEvent flowableSubscribe = onClass("FlowableJust");
      assertNotNull(
          flowableSubscribe, "a Flowable subscription must publish slow-rxjava\n" + record());
      assertEquals("subscribeActual", flowableSubscribe.getMethodName());
    }
  }

  @Test
  void aSubscriptionBelowTheThresholdPublishesNothing() throws Exception {
    Class<?> observableJust = Class.forName(OBSERVABLE_JUST);

    try (PluginTestHarness harness =
        harness()
            .config("rxjava", "slowSubscribeThreshold", "100000")
            .install(new RxJavaPlugin())) {
      harness.weave(observableJust);

      io.reactivex.rxjava3.core.Observable.just("x").subscribe(value -> {});

      assertNull(
          event("rxjava", "slow-rxjava"),
          "a fast subscription must not publish slow-rxjava\n" + record());
    }
  }

  private InterceptorEvent onClass(String simpleName) {
    for (InterceptorEvent event : eventsOfPlugin("rxjava")) {
      if ("slow-rxjava".equals(event.getType()) && simpleName.equals(event.getClassName())) {
        return event;
      }
    }
    return null;
  }
}
