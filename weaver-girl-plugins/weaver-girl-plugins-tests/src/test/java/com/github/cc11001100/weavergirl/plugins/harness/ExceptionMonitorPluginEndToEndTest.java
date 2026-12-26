package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.exception.ExceptionMonitorPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import org.junit.jupiter.api.Test;
import weaverfixture.SlowService;

/**
 * The exception-monitor plugin, exercised against a class that really throws.
 *
 * <p>The plugin selects nothing until {@code classPattern} is configured. Once it is, every method of
 * the woven class that throws publishes an {@code exception} event, and the exception must still
 * reach the caller: an observer that swallowed the failure would be worse than no observer at all.
 */
class ExceptionMonitorPluginEndToEndTest extends HarnessSupport {

  @Test
  void aThrowingMethodPublishesAnExceptionEvent() throws Exception {
    try (PluginTestHarness harness =
        harness()
            .config("exception-monitor", "classPattern", SlowService.class.getName())
            .install(new ExceptionMonitorPlugin())) {
      assertTrue(harness.isActive("exception-monitor"));
      harness.weave(SlowService.class);

      IllegalStateException thrown =
          assertThrows(IllegalStateException.class, () -> new SlowService().run("boom"));
      assertEquals("boom requested", thrown.getMessage(), "the exception must still propagate");

      InterceptorEvent event = event("exception-monitor", "exception");
      assertNotNull(event, "a thrown exception must publish an exception event\n" + record());
      assertEquals("run", event.getMethodName());
      assertEquals("SlowService", event.getClassName());
      assertEquals(
          "java.lang.IllegalStateException",
          event.getAttributes().get("exceptionType"),
          "the event must carry the failure that actually happened: " + event.getAttributes());
    }
  }

  @Test
  void aSuccessfulCallPublishesNoExceptionEvent() throws Exception {
    try (PluginTestHarness harness =
        harness()
            .config("exception-monitor", "classPattern", SlowService.class.getName())
            .install(new ExceptionMonitorPlugin())) {
      harness.weave(SlowService.class);

      SlowService.reset();
      assertEquals("payload", new SlowService().run("payload"));
      assertEquals(1, SlowService.RUNS.get());

      assertEquals(
          0,
          eventsOfPlugin("exception-monitor").size(),
          "a clean call must not be reported as a failure\n" + record());
    }
  }
}
