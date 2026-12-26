package com.example.clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import org.junit.jupiter.api.Test;

/**
 * Proves the hook fires, in process, with the testkit harness.
 *
 * <p>This is the fast half of the proof: no jar, no agent process, no plugins directory. It answers
 * the only question a plugin author asks while writing a callback — <em>does it fire, and what does
 * it see?</em> The other half, {@link DistDiscoveryTest}, proves the jar is packaged correctly and
 * that the real agent discovers it through {@code ServiceLoader}.
 */
class ClockPluginHarnessTest {

  @Test
  void callbackFiresForEveryCall() {
    PluginTestHarness harness;
    try {
      harness = PluginTestHarness.create();
    } catch (IllegalStateException refusal) {
      // A JVM that forbids self-attachment (a security manager, or Java 21+ started with
      // -XX:-EnableDynamicAgentLoading) cannot run this half. Skip, do not fail: the jar is still
      // checked by DistDiscoveryTest when a distribution is available.
      assumeTrue(false, "in-process weaving unavailable: " + refusal.getMessage());
      return;
    }

    ClockPlugin.reset();
    try (PluginTestHarness open = harness) {
      open.install(new ClockPlugin());
      open.weave(Clock.class);

      assertTrue(open.isActive("clock-plugin"), "the plugin was left inactive");
      assertEquals(0, ClockPlugin.ticks().size(), "the hook fired before the method was called");

      Clock clock = new Clock();
      for (int i = 0; i < 3; i++) {
        clock.now();
      }

      assertEquals(3, ClockPlugin.ticks().size(), "one tick per call");
      assertTrue(open.wovenClasses().contains(Clock.class.getName()), "the target class was not woven");
    }
  }
}
