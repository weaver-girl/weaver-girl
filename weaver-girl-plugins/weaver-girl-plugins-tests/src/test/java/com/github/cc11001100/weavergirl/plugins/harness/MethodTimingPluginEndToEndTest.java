package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.timing.MethodTimingPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import org.junit.jupiter.api.Test;
import weaverfixture.SlowService;

/**
 * The method-timing plugin, exercised against a real application class.
 *
 * <p>The plugin selects nothing until {@code classPattern} is configured, so the test sets it to the
 * fixture's package-qualified name. The woven class publishes {@code slow-method} only when the
 * call exceeds the threshold; setting it to 0 makes every call reportable, which is what makes the
 * assertion about the advice, not about timing luck.
 */
class MethodTimingPluginEndToEndTest extends HarnessSupport {

  @Test
  void aSlowMethodPublishesSlowMethod() throws Exception {
    try (PluginTestHarness harness =
        harness()
            .config("method-timing", "classPattern", SlowService.class.getName())
            .config("method-timing", "slowThreshold", "0")
            .install(new MethodTimingPlugin())) {
      assertTrue(harness.isActive("method-timing"), "method-timing has no instrumented library");
      harness.weave(SlowService.class);

      SlowService.reset();
      assertEquals("payload", new SlowService().run("payload"));
      assertEquals(1, SlowService.RUNS.get(), "the woven method must still run");

      InterceptorEvent event = eventOfMethod("method-timing", "slow-method", "run");
      assertNotNull(event, "a call over the threshold must publish slow-method\n" + record());
      assertEquals("SlowService", event.getClassName());
    }
  }

  @Test
  void withoutAClassPatternNothingIsWoven() throws Exception {
    try (PluginTestHarness harness = harness().install(new MethodTimingPlugin())) {
      assertTrue(harness.isActive("method-timing"));
      // The plugin registers nothing, so the class cannot be a join point: the harness's weave()
      // contract is what turns "no definition selects this class" into a visible failure.
      org.junit.jupiter.api.Assertions.assertThrows(
          IllegalStateException.class,
          () -> harness.weave(SlowService.class));
    }
  }
}
