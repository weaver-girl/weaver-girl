package com.github.cc11001100.weavergirl.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.probe.SinkSensor;
import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.api.taint.TaintBridge;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.sampling.SamplingController;
import com.github.cc11001100.weavergirl.core.switches.GlobalInterceptionSwitch;
import com.github.cc11001100.weavergirl.core.transformer.SinkSensorHooks;
import com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import probefixture.ProbeTarget;

/**
 * R4: a sink sensor registered after install must reach an already-loaded class.
 *
 * <p>The reported gap was that {@code registerSinkSensor} only makes an instruction-level weaver
 * for the next install; a sensor registered while the engine was running left an already-loaded
 * class it wants with no check, and only a forced retransform injected one. The engine now records
 * the sensor-set revision and reports itself stale when it changes, so the reload path reinstalls
 * and re-weaves — the same answer a late interceptor registration gives. This test proves it with
 * no manual retransform.
 */
class SinkSensorLateRegistrationTest {

  private static Instrumentation instrumentation;

  @BeforeAll
  static void attach() {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable failure) {
      System.out.println("SENSOR-ATTACH-FAILED " + failure);
      instrumentation = null;
    }
    Assumptions.assumeTrue(instrumentation != null, "Byte Buddy attach unavailable");
  }

  private DefaultInterceptorRegistry registry;
  private WeaverTransformer installedTransformer;

  @BeforeEach
  void setUp() {
    registry = new DefaultInterceptorRegistry();
    InterceptorHolder.setRegistry(registry);
    resetGlobalInterceptionSwitch();
    SamplingController.getInstance().setSamplingRate(1);
    SamplingController.getInstance().resetCounter();
    SinkSensorHooks.setSensors(null);
    SinkSensorHooks.setCallSiteSensors(null);
  }

  @AfterEach
  void tearDown() {
    if (installedTransformer != null) {
      installedTransformer.unweave();
      installedTransformer = null;
    }
    SinkSensorHooks.setSensors(null);
    SinkSensorHooks.setCallSiteSensors(null);
    InterceptorHolder.setRegistry(null);
    resetGlobalInterceptionSwitch();
    SamplingController.getInstance().setSamplingRate(1);
    SamplingController.getInstance().resetCounter();
  }

  private static void resetGlobalInterceptionSwitch() {
    try {
      Field enabledField = GlobalInterceptionSwitch.class.getDeclaredField("enabled");
      enabledField.setAccessible(true);
      enabledField.setBoolean(null, true);
      Field toggleCountField = GlobalInterceptionSwitch.class.getDeclaredField("toggleCount");
      toggleCountField.setAccessible(true);
      ((java.util.concurrent.atomic.AtomicLong) toggleCountField.get(null)).set(0);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A selector definition so the class retransform scan considers ProbeTarget at all. */
  private void selectProbeTarget() {
    registry.register(
        new com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition(
            "sensor-selector",
            new com.github.cc11001100.weavergirl.api.pointcut.Pointcut(
                com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.byName(
                    ProbeTarget.class.getName()),
                com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.byName("unused")),
            new com.github.cc11001100.weavergirl.api.interceptor.Interceptor() {}));
  }

  @Test
  void aSensorRegisteredAfterInstallReachesAnAlreadyLoadedClass() {
    final List<String> seen = new CopyOnWriteArrayList<>();
    TaintBridge.SinkObserver observer =
        (source, sinkKind, argument, start, end) -> seen.add(sinkKind + ":" + source);
    TaintBridge.addObserver(observer);
    try {
      // Install first: ProbeTarget is already loaded before any sensor exists.
      selectProbeTarget();
      installedTransformer = new WeaverTransformer(registry);
      installedTransformer.install(instrumentation, true);

      // Now the plugin registers its sensor, after the engine is running.
      SinkSensor sensor =
          new SinkSensor() {
            @Override
            public boolean wants(String className) {
              return ProbeTarget.class.getName().equals(className);
            }

            @Override
            public java.util.List<SinkSite> sites() {
              return Collections.singletonList(
                  new SinkSite(
                      ProbeTarget.class.getName(),
                      "sinkArg",
                      "late-sink",
                      Collections.singletonList(SinkSite.Target.argument(0))));
            }
          };
      // The plugin's registration path calls the reload the agent published; the agent publishes
      // it as a retransform hook. Install the same callback and drive registration through the
      // real DefaultPluginContext, so this test exercises the production path end to end.
      InterceptorHolder.setRetransformHook(installedTransformer::reinstallAndRetransform);
      com.github.cc11001100.weavergirl.core.plugin.DefaultPluginContext context =
          new com.github.cc11001100.weavergirl.core.plugin.DefaultPluginContext(
              registry, Collections.<String, String>emptyMap(), "late-sensor", instrumentation);
      context.registerSinkSensor(sensor);
      InterceptorHolder.setRetransformHook(null);

      Taint.openScope();
      String value = "payload";
      Taint.tag(value, "http.parameter:q");
      new ProbeTarget().sinkArg(value);
      assertTrue(
          seen.stream().anyMatch(e -> e.equals("late-sink:http.parameter:q")),
          "a SinkSensor registered after install must reach an already-loaded class: " + seen);
    } finally {
      Taint.closeScope();
      TaintBridge.removeObserver(observer);
    }
  }

  @Test
  void aLateRegistrationMarksTheEngineStale() {
    selectProbeTarget();
    installedTransformer = new WeaverTransformer(registry);
    installedTransformer.install(instrumentation, true);
    assertEquals(false, installedTransformer.isStale(), "a fresh install is not stale");

    SinkSensorHooks.setSensors(
        new SinkSensor[] {
          new SinkSensor() {
            @Override
            public boolean wants(String className) {
              return false;
            }

            @Override
            public java.util.List<SinkSite> sites() {
              return Collections.emptyList();
            }
          }
        });
    assertTrue(
        installedTransformer.isStale(),
        "a sensor registered after install must make the engine report itself stale");
  }
}
