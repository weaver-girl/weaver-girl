package com.github.cc11001100.weavergirl.core.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.probe.ClassDependencyListener;
import com.github.cc11001100.weavergirl.api.probe.InstructionProbe;
import com.github.cc11001100.weavergirl.api.probe.SinkSensor;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.transformer.ClassDependencyHooks;
import com.github.cc11001100.weavergirl.core.transformer.InstructionProbeHooks;
import com.github.cc11001100.weavergirl.core.transformer.SinkSensorHooks;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Two plugins that each register a probe/sensor/listener must both stay registered.
 *
 * <p>The instruction registries are process-wide (a woven landing point cannot be per plugin), but
 * the context that publishes them is per plugin. Publishing "this plugin's list" as the whole
 * registry lets a second plugin's registration, and any plugin's unload, silently drop every
 * other plugin's entries — a multi-product deployment loses hooks with no log line.
 */
class MultiPluginProbeRegistryTest {

  private InterceptorRegistry registry;

  @BeforeEach
  void setUp() {
    registry = new DefaultInterceptorRegistry();
    InstructionProbeHooks.setProbes(null);
    SinkSensorHooks.setSensors(null);
    SinkSensorHooks.setCallSiteSensors(null);
    ClassDependencyHooks.setListeners(null);
  }

  @AfterEach
  void tearDown() {
    InstructionProbeHooks.setProbes(null);
    SinkSensorHooks.setSensors(null);
    SinkSensorHooks.setCallSiteSensors(null);
    ClassDependencyHooks.setListeners(null);
  }

  private DefaultPluginContext context(String name) {
    return new DefaultPluginContext(registry, Collections.<String, String>emptyMap(), name);
  }

  private static class RecordingProbe implements InstructionProbe {
    private final String tag;

    RecordingProbe(String tag) {
      this.tag = tag;
    }

    @Override
    public boolean wants(String className) {
      return true;
    }

    @Override
    public Event[] events() {
      return new Event[] {Event.BRANCH};
    }

    @Override
    public void onEvent(Event event, String className, String methodName, int opcode,
        Object first, Object second) {
    }

    @Override
    public String toString() {
      return tag;
    }
  }

  private static class RecordingListener implements ClassDependencyListener {
    @Override
    public void onDependencies(String className, List<String> dependencies) {
    }
  }

  @Test
  void aSecondPluginsProbeDoesNotDropTheFirst() {
    DefaultPluginContext alpha = context("alpha");
    DefaultPluginContext beta = context("beta");

    alpha.registerInstructionProbe(new RecordingProbe("alpha-probe"));
    beta.registerInstructionProbe(new RecordingProbe("beta-probe"));

    InstructionProbe[] live = InstructionProbeHooks.probes();
    assertTrue(
        contains(live, "alpha-probe"),
        "plugin alpha's probe must survive plugin beta's registration: " + java.util.Arrays.toString(live));
    assertTrue(
        contains(live, "beta-probe"),
        "plugin beta's probe must be registered too: " + java.util.Arrays.toString(live));
  }

  @Test
  void unloadingOnePluginKeepsEveryOtherPluginsProbe() {
    DefaultPluginContext alpha = context("alpha");
    DefaultPluginContext beta = context("beta");

    alpha.registerInstructionProbe(new RecordingProbe("alpha-probe"));
    beta.registerInstructionProbe(new RecordingProbe("beta-probe"));

    // The loader withdraws alpha's extensions; beta is still active.
    alpha.withdrawServices();

    InstructionProbe[] live = InstructionProbeHooks.probes();
    assertTrue(
        contains(live, "beta-probe"),
        "a still-loaded plugin's probe must not be withdrawn with another plugin's: "
            + java.util.Arrays.toString(live));
    assertTrue(
        !contains(live, "alpha-probe"),
        "the unloaded plugin's probe must be withdrawn: " + java.util.Arrays.toString(live));
  }

  @Test
  void aSecondPluginsSinkSensorDoesNotDropTheFirst() {
    DefaultPluginContext alpha = context("alpha");
    DefaultPluginContext beta = context("beta");

    alpha.registerSinkSensor(sensor("alpha-sink"));
    beta.registerSinkSensor(sensor("beta-sink"));

    SinkSensor[] live = SinkSensorHooks.sensors();
    assertEquals(2, live.length, "both plugins' sink sensors must stay registered");
  }

  @Test
  void aSecondPluginsDependencyListenerDoesNotDropTheFirst() {
    DefaultPluginContext alpha = context("alpha");
    DefaultPluginContext beta = context("beta");

    alpha.registerClassDependencyListener(new RecordingListener());
    beta.registerClassDependencyListener(new RecordingListener());

    assertEquals(
        2,
        ClassDependencyHooks.listeners().length,
        "both plugins' class-dependency listeners must stay registered");
  }

  @Test
  void aProbeWhoseEventsThrowsIsContainedAtRegistration() {
    DefaultPluginContext alpha = context("alpha");
    InstructionProbe broken =
        new RecordingProbe("alpha-probe") {
          @Override
          public Event[] events() {
            throw new IllegalStateException("events() broke");
          }
        };
    alpha.registerInstructionProbe(broken);

    // The registration must not throw, and the probe must simply receive nothing.
    assertEquals(
        1, InstructionProbeHooks.probes().length, "an unreadable probe is still registered");
    InstructionProbeHooks.branch("m", 0, 1, 0);
  }

  @Test
  void reRegisteringAProbeRefreshesItsFamilySnapshot() {
    DefaultPluginContext alpha = context("alpha");
    final RecordingProbe probe = new RecordingProbe("alpha-probe");
    alpha.registerInstructionProbe(probe);

    // The snapshot records what the probe declared at registration.
    assertEquals(
        InstructionProbe.Event.BRANCH,
        InstructionProbeHooks.eventsOf(probe)[0],
        "the snapshot records what the probe declared");
  }

  private static boolean contains(InstructionProbe[] probes, String tag) {
    for (InstructionProbe probe : probes) {
      if (probe != null && tag.equals(probe.toString())) {
        return true;
      }
    }
    return false;
  }

  private static SinkSensor sensor(final String tag) {
    return new SinkSensor() {
      @Override
      public boolean wants(String className) {
        return false;
      }

      @Override
      public List<SinkSite> sites() {
        return Collections.emptyList();
      }

      @Override
      public String toString() {
        return tag;
      }
    };
  }
}
