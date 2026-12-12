package com.github.cc11001100.weavergirl.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.probe.InstructionProbe;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.sampling.SamplingController;
import com.github.cc11001100.weavergirl.core.switches.GlobalInterceptionSwitch;
import com.github.cc11001100.weavergirl.core.transformer.InstructionProbeHooks;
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
 * End-to-end proof that a registered {@link InstructionProbe} receives the instruction-level events
 * the interceptor registry cannot express, through a real {@link WeaverTransformer} install.
 */
class InstructionProbeWiringTest {

  private static Instrumentation instrumentation;

  @BeforeAll
  static void attach() {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable failure) {
      System.out.println("PROBE-ATTACH-FAILED " + failure);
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
    InstructionProbeHooks.setProbes(null);
  }

  @AfterEach
  void tearDown() {
    if (installedTransformer != null) {
      installedTransformer.unweave();
      installedTransformer = null;
    }
    InstructionProbeHooks.setProbes(null);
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

  /** Collects the events for one probe. */
  private static class RecordingProbe implements InstructionProbe {
    final List<String> events = new CopyOnWriteArrayList<>();
    final Event[] wanted;

    RecordingProbe(Event... wanted) {
      this.wanted = wanted;
    }

    @Override
    public boolean wants(String className) {
      return className != null && !className.startsWith("java.") && !className.startsWith("com.github.cc11001100.weavergirl.") && className.indexOf('$') < 0;
    }

    @Override
    public Event[] events() {
      return wanted;
    }

    @Override
    public void onEvent(
        Event event,
        String className,
        String methodName,
        int opcode,
        Object first,
        Object second) {
      // jacoco instruments the fixture too, adding a synthetic `$jacocoInit` method full of
      // branches. That is test-runner noise, never a target the probe is asked about, so it is
      // dropped here rather than allowed to fail "only the requested family was woven".
      if ("$jacocoInit".equals(methodName)) {
        return;
      }
      events.add(event + ":" + methodName + ":" + opcode + ":" + first + ":" + second);
    }
  }

  private RecordingProbe installProbe(InstructionProbe.Event... events) {
    return installProbe(new RecordingProbe(events));
  }

  private RecordingProbe installProbe(InstructionProbe probe) {
    // A no-op definition only for its selection side effect: retransformNewlyMatching() visits a
    // class only when the registry selects it, and ProbeTarget must be visited so the probe
    // weavers run on it.
    registry.register(
        new com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition(
            "probe-target-selector",
            new com.github.cc11001100.weavergirl.api.pointcut.Pointcut(
                com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.byName(
                    ProbeTarget.class.getName()),
                com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.byName("unused")),
            new com.github.cc11001100.weavergirl.api.interceptor.Interceptor() {}));
    InstructionProbeHooks.setProbes(new InstructionProbe[] {probe});
    installedTransformer = new WeaverTransformer(registry);
    installedTransformer.install(instrumentation, true);
    return probe instanceof RecordingProbe ? (RecordingProbe) probe : null;
  }

  @Test
  void anArithmeticResultIsReportedThroughTheEnginePath() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.ARITHMETIC);

    assertEquals(30, new ProbeTarget().add(7, 23));
    assertTrue(
        probe.events.stream().anyMatch(e -> e.startsWith("ARITHMETIC:add:") && e.contains(":30:")),
        "an arithmetic result must reach the probe: " + put(probe.events));
  }

  @Test
  void aConversionIsReportedThroughTheEnginePath() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.CONVERSION);

    assertEquals(3, new ProbeTarget().narrow(3.99));
    assertTrue(
        probe.events.stream()
            .anyMatch(e -> e.startsWith("CONVERSION:narrow:") && e.contains(":3.99:3")),
        "both sides of a conversion must reach the probe: " + put(probe.events));
  }

  @Test
  void aBranchOutcomeIsReportedThroughTheEnginePath() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.BRANCH);

    assertEquals("big", new ProbeTarget().classify(9));
    assertTrue(
        probe.events.stream().anyMatch(e -> e.startsWith("BRANCH:classify:")),
        "a branch outcome must reach the probe: " + put(probe.events));
  }

  @Test
  void anAllocationIsReportedThroughTheEnginePath() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.ALLOCATION);

    assertEquals(3, new ProbeTarget().createArray(3).length);
    assertTrue(
        probe.events.stream()
            .anyMatch(e -> e.startsWith("ALLOCATION:") && e.contains(":3:") && e.contains("[I")),
        "an allocation must reach the probe: " + put(probe.events));
  }

  @Test
  void anArrayReadIsReportedThroughTheEnginePath() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.ARRAY_ACCESS);

    assertEquals(7L, new ProbeTarget().readArray(new long[] {7L}, 0));
    assertTrue(
        probe.events.stream().anyMatch(e -> e.startsWith("ARRAY_ACCESS:")),
        "an array access must reach the probe: " + put(probe.events));
  }

  @Test
  void aMonitorIsReportedThroughTheEnginePath() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.MONITOR);

    assertEquals(4, new ProbeTarget().locked(3));
    assertTrue(
        probe.events.stream().anyMatch(e -> e.startsWith("MONITOR:")),
        "a monitor instruction must reach the probe: " + put(probe.events));
  }

  @Test
  void aStringConstantIsReportedThroughTheEnginePath() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.CONSTANT);

    assertEquals("probe-literal", new ProbeTarget().literal());
    assertTrue(
        probe.events.stream()
            .anyMatch(e -> e.startsWith("CONSTANT:") && e.contains("probe-literal")),
        "a string constant must reach the probe: " + put(probe.events));
  }

  @Test
  void aLocalReadIsReportedThroughTheEnginePath() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.LOCAL);

    assertEquals(5, new ProbeTarget().withLocal(5));
    assertTrue(
        probe.events.stream().anyMatch(e -> e.startsWith("LOCAL:withLocal")),
        "a local read must reach the probe: " + put(probe.events));
  }

  @Test
  void aCaughtExceptionIsReportedThroughTheEnginePath() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.CATCH);

    new ProbeTarget().catchIt();
    assertTrue(
        probe.events.stream()
            .anyMatch(e -> e.startsWith("CATCH:") && e.contains("IllegalStateException")),
        "an exception caught inside the method must reach the probe: " + put(probe.events));
  }

  @Test
  void anAthrowIsReportedThroughTheEnginePath() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.THROW);

    try {
      new ProbeTarget().throwIt();
      fail("throwIt must throw");
    } catch (IllegalStateException expected) {
      // expected
    }
    assertTrue(
        probe.events.stream().anyMatch(e -> e.startsWith("THROW:")),
        "an athrow must reach the probe: " + put(probe.events));
  }

  @Test
  void anInvokedynamicSiteIsReportedThroughTheEnginePath() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.INVOKEDYNAMIC);

    assertEquals("v", new ProbeTarget().lambda("v").get());
    assertTrue(
        probe.events.stream().anyMatch(e -> e.startsWith("INVOKEDYNAMIC:")
            && e.contains("LambdaMetafactory")),
        "an invokedynamic site must reach the probe: " + put(probe.events));
  }

  @Test
  void aProbeForOneEventDoesNotWeaveTheOthers() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.BRANCH);

    new ProbeTarget().add(1, 2);
    assertTrue(
        probe.events.isEmpty(),
        "only the requested event family may be woven: " + put(probe.events));
  }

  @Test
  void aProbeThatDeclinesTheClassGetsNothing() {
    RecordingProbe probe =
        new RecordingProbe(InstructionProbe.Event.ARITHMETIC) {
          @Override
          public boolean wants(String className) {
            // Declines every class, including the one the selector definition pulls in.
            return false;
          }
        };
    registry.register(
        new com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition(
            "declined-selector",
            new com.github.cc11001100.weavergirl.api.pointcut.Pointcut(
                com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.byName(
                    probefixture.DeclinedTarget.class.getName()),
                com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.byName("unused")),
            new com.github.cc11001100.weavergirl.api.interceptor.Interceptor() {}));
    InstructionProbeHooks.setProbes(new InstructionProbe[] {probe});
    installedTransformer = new WeaverTransformer(registry);
    installedTransformer.install(instrumentation, true);

    assertEquals(3, new probefixture.DeclinedTarget().add(1, 2));
    assertEquals(Collections.emptyList(), probe.events);
  }

  @Test
  void aRegisteredSinkSensorWeavesARealSinkIntoTheMethodBody() {
    final java.util.List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
    com.github.cc11001100.weavergirl.api.taint.TaintBridge.SinkObserver observer =
        (source, sinkKind, argument, start, end) -> seen.add(sinkKind + ":" + source);
    com.github.cc11001100.weavergirl.api.taint.TaintBridge.addObserver(observer);
    com.github.cc11001100.weavergirl.api.probe.SinkSensor sensor =
        new com.github.cc11001100.weavergirl.api.probe.SinkSensor() {
          @Override
          public boolean wants(String className) {
            return ProbeTarget.class.getName().equals(className);
          }

          @Override
          public java.util.List<SinkSite> sites() {
            return java.util.Collections.singletonList(
                new SinkSite(
                    ProbeTarget.class.getName(),
                    "sinkArg",
                    "probe-sink",
                    java.util.Collections.singletonList(SinkSite.Target.argument(0))));
          }
        };
    com.github.cc11001100.weavergirl.core.transformer.SinkSensorHooks.setSensors(
        new com.github.cc11001100.weavergirl.api.probe.SinkSensor[] {sensor});
    try {
      registry.register(
          new com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition(
              "sink-selector",
              new com.github.cc11001100.weavergirl.api.pointcut.Pointcut(
                  com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.byName(
                      ProbeTarget.class.getName()),
                  com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.byName("unused")),
              new com.github.cc11001100.weavergirl.api.interceptor.Interceptor() {}));
      installedTransformer = new WeaverTransformer(registry);
      installedTransformer.install(instrumentation, true);

      com.github.cc11001100.weavergirl.api.taint.Taint.openScope();
      String value = "payload";
      com.github.cc11001100.weavergirl.api.taint.Taint.tag(value, "http.parameter:q");
      new ProbeTarget().sinkArg(value);
      assertTrue(
          seen.stream().anyMatch(e -> e.equals("probe-sink:http.parameter:q")),
          "a registered SinkSensor must weave Taint.sink into the body: " + seen);
    } finally {
      com.github.cc11001100.weavergirl.api.taint.Taint.closeScope();
      com.github.cc11001100.weavergirl.api.taint.TaintBridge.removeObserver(observer);
      com.github.cc11001100.weavergirl.core.transformer.SinkSensorHooks.setSensors(null);
    }
  }

  @Test
  void aRegisteredCallSiteSensorChecksAnArgumentAtARealCallSite() {
    final java.util.List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
    com.github.cc11001100.weavergirl.api.taint.TaintBridge.SinkObserver observer =
        (source, sinkKind, argument, start, end) -> seen.add(sinkKind + ":" + source);
    com.github.cc11001100.weavergirl.api.taint.TaintBridge.addObserver(observer);
    com.github.cc11001100.weavergirl.api.probe.CallSiteSensor sensor =
        new com.github.cc11001100.weavergirl.api.probe.CallSiteSensor() {
          @Override
          public java.util.List<CallSite> sites() {
            return java.util.Collections.singletonList(
                new CallSite(
                    "java.lang.String",
                    "valueOf",
                    "(Ljava/lang/Object;)Ljava/lang/String;",
                    "probe-call",
                    new int[] {0}));
          }
        };
    com.github.cc11001100.weavergirl.core.transformer.SinkSensorHooks.setCallSiteSensors(
        new com.github.cc11001100.weavergirl.api.probe.CallSiteSensor[] {sensor});
    try {
      registry.register(
          new com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition(
              "callsite-selector",
              new com.github.cc11001100.weavergirl.api.pointcut.Pointcut(
                  com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.byName(
                      ProbeTarget.class.getName()),
                  com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.byName("unused")),
              new com.github.cc11001100.weavergirl.api.interceptor.Interceptor() {}));
      installedTransformer = new WeaverTransformer(registry);
      installedTransformer.install(instrumentation, true);

      com.github.cc11001100.weavergirl.api.taint.Taint.openScope();
      String value = "payload";
      com.github.cc11001100.weavergirl.api.taint.Taint.tag(value, "http.parameter:q");
      new ProbeTarget().callJdk(value);
      assertTrue(
          seen.stream().anyMatch(e -> e.equals("probe-call:http.parameter:q")),
          "a registered CallSiteSensor must weave a sink at the caller: " + seen);
    } finally {
      com.github.cc11001100.weavergirl.api.taint.Taint.closeScope();
      com.github.cc11001100.weavergirl.api.taint.TaintBridge.removeObserver(observer);
      com.github.cc11001100.weavergirl.core.transformer.SinkSensorHooks.setCallSiteSensors(null);
    }
  }

  @Test
  void aSuperclassSinkReachesASubclassDefinedAfterInstall() throws Exception {
    // The real container shape: the application's servlet subclass is defined only after the
    // agent installed. A sink declared on the framework base must reach it then; otherwise a
    // product's sink silently never fires on the very class it targets.
    final java.util.List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
    com.github.cc11001100.weavergirl.api.taint.TaintBridge.SinkObserver observer =
        (source, sinkKind, argument, start, end) -> seen.add(sinkKind + ":" + source);
    com.github.cc11001100.weavergirl.api.taint.TaintBridge.addObserver(observer);
    // A unique base per run: SinkBase is woven by the other test in this fork, and redefining it
    // here would race that transform.
    final String baseName = "probefixture.LateSinkBase" + System.nanoTime();
    final String lateName = "probefixture.LateSinkChild" + System.nanoTime();
    final byte[] baseBytes =
        new net.bytebuddy.ByteBuddy()
            .subclass(Object.class)
            .name(baseName)
            .defineMethod("handle", String.class, net.bytebuddy.description.modifier.Visibility.PUBLIC)
            .withParameters(String.class)
            .intercept(net.bytebuddy.implementation.MethodDelegation.to(LateSinkBaseHandler.class))
            .make()
            .getBytes();
    final byte[] baseBytesToLoad = baseBytes;
    ClassLoader baseLoader =
        new ClassLoader(getClass().getClassLoader()) {
          @Override
          protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals(baseName)) {
              Class<?> loaded = findLoadedClass(name);
              if (loaded == null) {
                loaded = defineClass(name, baseBytesToLoad, 0, baseBytesToLoad.length);
              }
              if (resolve) {
                resolveClass(loaded);
              }
              return loaded;
            }
            return super.loadClass(name, resolve);
          }
        };
    Class<?> lateBase = baseLoader.loadClass(baseName);
    com.github.cc11001100.weavergirl.api.probe.SinkSensor sensor =
        new com.github.cc11001100.weavergirl.api.probe.SinkSensor() {
          @Override
          public boolean wants(String className) {
            return true;
          }

          @Override
          public java.util.List<SinkSite> sites() {
            return java.util.Collections.singletonList(
                new SinkSite(
                    lateName,
                    "handle",
                    "probe-late",
                    java.util.Collections.singletonList(SinkSite.Target.argument(0))));
          }
        };
    com.github.cc11001100.weavergirl.core.transformer.SinkSensorHooks.setSensors(
        new com.github.cc11001100.weavergirl.api.probe.SinkSensor[] {sensor});
    try {
      installedTransformer = new WeaverTransformer(registry);
      installedTransformer.install(instrumentation, true);

      // Only now is the application's class defined; nothing selects it in the registry, so this
      // exercises the extra weaver on the definition path rather than the retransform pass.
      // A separate loader defines the child without the parent's definition racing this
      // transform: ByteBuddy's subclass step would otherwise load SinkBase again.
      Class<?> late;
      {
        byte[] childBytes =
            new net.bytebuddy.ByteBuddy()
                .subclass(lateBase)
                .name(lateName)
                .defineMethod(
                    "handle", String.class, net.bytebuddy.description.modifier.Visibility.PUBLIC)
                .withParameters(String.class)
                .intercept(
                    net.bytebuddy.implementation.MethodDelegation.to(LateSinkBaseHandler.class))
                .make()
                .getBytes();
        final byte[] toLoad = childBytes;
        ClassLoader childLoader =
            new ClassLoader(baseLoader) {
              @Override
              protected Class<?> loadClass(String name, boolean resolve)
                  throws ClassNotFoundException {
                if (name.equals(lateName)) {
                  Class<?> loaded = findLoadedClass(name);
                  if (loaded == null) {
                    loaded = defineClass(name, toLoad, 0, toLoad.length);
                  }
                  if (resolve) {
                    resolveClass(loaded);
                  }
                  return loaded;
                }
                return super.loadClass(name, resolve);
              }
            };
        late = childLoader.loadClass(lateName);
      }
      Object instance = late.getDeclaredConstructor().newInstance();

      com.github.cc11001100.weavergirl.api.taint.Taint.openScope();
      String value = "payload";
      com.github.cc11001100.weavergirl.api.taint.Taint.tag(value, "http.parameter:q");
      String result = (String) late.getMethod("handle", String.class).invoke(instance, value);
      assertEquals(value, result);
      assertTrue(
          seen.stream().anyMatch(e -> e.equals("probe-late:http.parameter:q")),
          "a superclass sink must reach a subclass defined after install: seen=" + seen
              + " base=" + baseName + " child=" + lateName
              + " super=" + late.getSuperclass().getName());
    } finally {
      com.github.cc11001100.weavergirl.api.taint.Taint.closeScope();
      com.github.cc11001100.weavergirl.api.taint.TaintBridge.removeObserver(observer);
      com.github.cc11001100.weavergirl.core.transformer.SinkSensorHooks.setSensors(null);
    }
  }

  @Test
  void aSinkSiteSelectedByASuperclassMatcherReachesASubclass() {
    final java.util.List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
    com.github.cc11001100.weavergirl.api.taint.TaintBridge.SinkObserver observer =
        (source, sinkKind, argument, start, end) -> seen.add(sinkKind + ":" + source);
    com.github.cc11001100.weavergirl.api.taint.TaintBridge.addObserver(observer);
    com.github.cc11001100.weavergirl.api.probe.SinkSensor sensor =
        new com.github.cc11001100.weavergirl.api.probe.SinkSensor() {
          @Override
          public boolean wants(String className) {
            return className.startsWith("probefixture.");
          }

          @Override
          public java.util.List<SinkSite> sites() {
            // Declared on the base; must reach the application's subclass, the way an
            // bySuperClass interceptor does.
            return java.util.Collections.singletonList(
                SinkSite.matching(
                    com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.bySuperClass(
                        probefixture.SinkBase.class.getName()),
                    "handle",
                    "probe-super",
                    java.util.Collections.singletonList(SinkSite.Target.argument(0))));
          }
        };
    com.github.cc11001100.weavergirl.core.transformer.SinkSensorHooks.setSensors(
        new com.github.cc11001100.weavergirl.api.probe.SinkSensor[] {sensor});
    try {
      registry.register(
          new com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition(
              "sink-child-selector",
              new com.github.cc11001100.weavergirl.api.pointcut.Pointcut(
                  com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.byName(
                      probefixture.SinkChild.class.getName()),
                  com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.byName("unused")),
              new com.github.cc11001100.weavergirl.api.interceptor.Interceptor() {}));
      installedTransformer = new WeaverTransformer(registry);
      installedTransformer.install(instrumentation, true);

      com.github.cc11001100.weavergirl.api.taint.Taint.openScope();
      String value = "payload";
      com.github.cc11001100.weavergirl.api.taint.Taint.tag(value, "http.parameter:q");
      new probefixture.SinkChild().handle(value);
      assertTrue(
          seen.stream().anyMatch(e -> e.equals("probe-super:http.parameter:q")),
          "a bySuperClass sink site must reach the application subclass: " + seen);
    } finally {
      com.github.cc11001100.weavergirl.api.taint.Taint.closeScope();
      com.github.cc11001100.weavergirl.api.taint.TaintBridge.removeObserver(observer);
      com.github.cc11001100.weavergirl.core.transformer.SinkSensorHooks.setSensors(null);
    }
  }

  @Test
  void aRaspSinkRefusesTheMethodBodyOnAHit() {
    final java.util.List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
    com.github.cc11001100.weavergirl.api.taint.TaintBridge.SinkObserver observer =
        (source, sinkKind, argument, start, end) -> seen.add(sinkKind + ":" + source);
    com.github.cc11001100.weavergirl.api.taint.TaintBridge.addObserver(observer);
    com.github.cc11001100.weavergirl.api.probe.SinkSensor sensor =
        new com.github.cc11001100.weavergirl.api.probe.SinkSensor() {
          @Override
          public boolean wants(String className) {
            return ProbeTarget.class.getName().equals(className);
          }

          @Override
          public java.util.List<SinkSite> sites() {
            return java.util.Collections.singletonList(
                new SinkSite(
                    ProbeTarget.class.getName(),
                    "raspSink",
                    "probe-rasp",
                    java.util.Collections.singletonList(
                        SinkSite.Target.argument(0).rejectingOnHit())));
          }
        };
    com.github.cc11001100.weavergirl.core.transformer.SinkSensorHooks.setSensors(
        new com.github.cc11001100.weavergirl.api.probe.SinkSensor[] {sensor});
    try {
      registry.register(
          new com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition(
              "rasp-selector",
              new com.github.cc11001100.weavergirl.api.pointcut.Pointcut(
                  com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.byName(
                      ProbeTarget.class.getName()),
                  com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.byName("unused")),
              new com.github.cc11001100.weavergirl.api.interceptor.Interceptor() {}));
      installedTransformer = new WeaverTransformer(registry);
      installedTransformer.install(instrumentation, true);

      com.github.cc11001100.weavergirl.api.taint.Taint.openScope();
      String payload = "payload";
      com.github.cc11001100.weavergirl.api.taint.Taint.tag(payload, "http.parameter:q");
      String refused = new ProbeTarget().raspSink(payload);
      assertNull(refused, "a RASP hit must refuse the body and answer the zero value");
      assertTrue(
          seen.stream().anyMatch(e -> e.equals("probe-rasp:http.parameter:q")),
          "the finding must be emitted before the refusal: " + seen);

      // A clean value still runs: the refusal is a taint decision, not a blanket block.
      assertEquals("ran:4", new ProbeTarget().raspSink("lean"));
    } finally {
      com.github.cc11001100.weavergirl.api.taint.Taint.closeScope();
      com.github.cc11001100.weavergirl.api.taint.TaintBridge.removeObserver(observer);
      com.github.cc11001100.weavergirl.core.transformer.SinkSensorHooks.setSensors(null);
    }
  }

  @Test
  void aClassDependencyReportReachesAListener() {
    final java.util.Map<String, List<String>> reports =
        new java.util.concurrent.ConcurrentHashMap<>();
    com.github.cc11001100.weavergirl.core.transformer.ClassDependencyHooks.setListeners(
        new com.github.cc11001100.weavergirl.api.probe.ClassDependencyListener[] {
          (className, dependencies) -> reports.put(className, dependencies)
        });
    try {
      // A no-op definition pulls the fixture into the retransform pass, so the scanner runs on it.
      registry.register(
          new com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition(
              "dependency-selector",
              new com.github.cc11001100.weavergirl.api.pointcut.Pointcut(
                  com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.byName(
                      ProbeTarget.class.getName()),
                  com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.byName("unused")),
              new com.github.cc11001100.weavergirl.api.interceptor.Interceptor() {}));
      installedTransformer = new WeaverTransformer(registry);
      installedTransformer.install(instrumentation, true);
    } finally {
      com.github.cc11001100.weavergirl.core.transformer.ClassDependencyHooks.setListeners(null);
    }
    // The agent scans classes as it transforms them; the transform pass here may or may not reach
    // the fixture (it is already loaded and the registry selects nothing), so the assertion is that
    // a reachable class in this JVM was reported with real dependencies, not that a specific one was.
    List<String> deps = reports.get(ProbeTarget.class.getName());
    assertTrue(
        deps != null && deps.stream().anyMatch(d -> d.startsWith("SUPER:")),
        "the fixture's dependencies must be reported: " + reports.keySet());
  }

  // --- the 1.1.0 families: the eight weavers that were engine-only until this round ---

  @Test
  void aSourceLineIsReportedWithItsMethod() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.LINE);

    assertEquals("big", new ProbeTarget().classify(9));
    assertTrue(
        probe.events.stream().anyMatch(e -> e.startsWith("LINE:classify:")),
        "a source line must reach the probe, with the method it belongs to: "
            + put(probe.events));
  }

  @Test
  void aLoopBackEdgeIsReported() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.LOOP);

    assertEquals(45, new ProbeTarget().loops(10));
    assertTrue(
        probe.events.stream().anyMatch(e -> e.startsWith("LOOP:loops:")),
        "a loop back-edge must reach the probe: " + put(probe.events));
  }

  @Test
  void aTypeCheckIsReported() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.TYPE_CHECK);

    assertTrue(new ProbeTarget().isText("x"));
    assertTrue(
        probe.events.stream()
            .anyMatch(e -> e.startsWith("TYPE_CHECK:") && e.contains("java.lang.String")),
        "an instanceof must reach the probe with its target type: " + put(probe.events));
  }

  @Test
  void aClassConstantIsReported() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.CLASS_CONSTANT);

    assertEquals(String.class, new ProbeTarget().classLiteral());
    assertTrue(
        probe.events.stream()
            .anyMatch(e -> e.startsWith("CLASS_CONSTANT:classLiteral:")),
        "a class literal must reach the probe: " + put(probe.events));
  }

  @Test
  void aNumericConstantIsReportedWithItsOpcode() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.NUMERIC_CONSTANT);

    assertEquals(42, new ProbeTarget().numericLiteral());
    assertTrue(
        probe.events.stream()
            .anyMatch(e -> e.startsWith("NUMERIC_CONSTANT:numericLiteral:") && e.contains(":42")),
        "a numeric literal must reach the probe: " + put(probe.events));
  }

  @Test
  void callSiteArgumentsAreReported() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.CALL_ARGS);

    assertEquals(3, new ProbeTarget().callWithArguments("abc"));
    assertTrue(
        probe.events.stream().anyMatch(e -> e.startsWith("CALL_ARGS:null:")),
        "a call site's arguments must reach the probe: " + put(probe.events));
  }

  /** A RecordingProbe that narrows its call-site family to one named callee. */
  private static class NarrowingProbe extends RecordingProbe {
    private final InstructionProbe.Callee[] callees;

    NarrowingProbe(Event[] families, InstructionProbe.Callee[] callees) {
      super(families);
      this.callees = callees;
    }

    @Override
    public InstructionProbe.Callee[] calleeNarrowing() {
      return callees;
    }
  }

  @Test
  void theTraceGradeCallFamilyReportsBeforeAndAfterWithTiming() {
    InstructionProbe.Callee parseInt =
        new InstructionProbe.Callee("java.lang.Integer", "parseInt", "(Ljava/lang/String;)I");
    RecordingProbe probe =
        installProbe(
            new NarrowingProbe(
                new InstructionProbe.Event[] {InstructionProbe.Event.CALL},
                new InstructionProbe.Callee[] {parseInt}));

    assertEquals(1234 + 4, new ProbeTarget().parseThenLength("1234"));

    // CALL uses opcode as a phase tag: 0 before, 1 after (second = elapsed nanos as a Long).
    assertTrue(
        probe.events.stream()
            .anyMatch(e -> e.startsWith("CALL:null:0:") && e.contains("Integer#parseInt")),
        "a call's before event must reach the probe: " + put(probe.events));
    assertTrue(
        probe.events.stream()
            .anyMatch(e -> e.startsWith("CALL:null:1:") && e.contains("Integer#parseInt")),
        "a call's after event (with elapsed) must reach the probe: " + put(probe.events));
    assertTrue(
        probe.events.stream().noneMatch(e -> e.contains("#length")),
        "a callee outside the narrowing must not be reported: " + put(probe.events));
  }

  @Test
  void aCalleeNarrowingBoundsTheCallSiteFamilyToOneCallee() {
    InstructionProbe.Callee parseInt =
        new InstructionProbe.Callee("java.lang.Integer", "parseInt", "(Ljava/lang/String;)I");
    RecordingProbe probe =
        installProbe(
            new NarrowingProbe(
                new InstructionProbe.Event[] {InstructionProbe.Event.CALL_ARGS},
                new InstructionProbe.Callee[] {parseInt}));

    // parseThenLength calls Integer.parseInt AND String.length; the narrowing must report only
    // the named callee.
    assertEquals(1234 + 4, new ProbeTarget().parseThenLength("1234"));

    assertTrue(
        probe.events.stream().anyMatch(e -> e.contains("java.lang.Integer#parseInt")),
        "the named callee must be reported: " + put(probe.events));
    assertTrue(
        probe.events.stream().noneMatch(e -> e.contains("#length")),
        "a callee outside the narrowing must not be woven or reported: " + put(probe.events));
  }

  @Test
  void aCallSiteReturnValueIsReported() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.CALL_RETURN);

    assertEquals("xyz", new ProbeTarget().callWithReturn("xyz"));
    assertTrue(
        probe.events.stream().anyMatch(e -> e.startsWith("CALL_RETURN:null:")),
        "a call site's return value must reach the probe: " + put(probe.events));
  }

  @Test
  void aThrownCallIsReportedAtTheCaller() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.CALL_THROW);

    try {
      new ProbeTarget().callThatThrows("not-a-number");
      fail("callThatThrows must throw");
    } catch (NumberFormatException expected) {
      // the throw is the point
    }
    assertTrue(
        probe.events.stream()
            .anyMatch(e -> e.startsWith("CALL_THROW:null:") && e.contains("NumberFormatException")),
        "a call that threw must reach the probe at the caller: " + put(probe.events));
  }

  @Test
  void aThrowTheMethodCatchesItselfIsNotReportedAsAnEscapedCallThrow() {
    final RecordingProbe probe = installProbe(InstructionProbe.Event.CALL_THROW);

    assertEquals(-1, new ProbeTarget().callThatThrowsButIsCaught("not-a-number"));
    assertTrue(
        probe.events.isEmpty(),
        "a throw the woven method handles itself is its own CATCH, not an escaped CALL_THROW: "
            + put(probe.events));
  }

  @Test
  void aFieldAccessIsReportedThroughTheEnginePath() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.FIELD_ACCESS);

    ProbeTarget target = new ProbeTarget();
    target.writeField(9);
    assertEquals(9, target.readField());

    assertTrue(
        probe.events.stream()
            .anyMatch(e -> e.startsWith("FIELD_ACCESS:null:")
                && e.contains("ProbeTarget#fieldValue")
                && e.endsWith(":9")),
        "a direct field access must reach the probe without changing the value: "
            + put(probe.events));
  }

  @Test
  void aProbeThatAsksForNoneOfTheNewFamiliesWeavesNoneOfThem() {
    RecordingProbe probe = installProbe(InstructionProbe.Event.BRANCH);

    new ProbeTarget().loops(3);
    new ProbeTarget().classLiteral();
    assertTrue(
        probe.events.stream().noneMatch(e -> e.startsWith("LOOP:") || e.startsWith("CLASS_CONSTANT:")),
        "an unrequested family must not be woven: " + put(probe.events));
  }

  @Test
  void aProbeRegisteredAfterInstallReachesAnAlreadyLoadedClass() {
    // Install with no probe, so ProbeTarget is loaded and woven with none.
    registry.register(
        new com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition(
            "late-probe-selector",
            new com.github.cc11001100.weavergirl.api.pointcut.Pointcut(
                com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.byName(
                    ProbeTarget.class.getName()),
                com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.byName("unused")),
            new com.github.cc11001100.weavergirl.api.interceptor.Interceptor() {}));
    InstructionProbeHooks.setProbes(null);
    installedTransformer = new WeaverTransformer(registry);
    installedTransformer.install(instrumentation, true);

    // Now a plugin registers a probe, after the engine is installed. A liveness forwarding path
    // must make the engine notice: without it the new family would never be woven.
    RecordingProbe probe = new RecordingProbe(InstructionProbe.Event.LINE);
    InterceptorHolder.setRetransformHook(installedTransformer::reinstallAndRetransform);
    try {
      com.github.cc11001100.weavergirl.core.plugin.DefaultPluginContext context =
          new com.github.cc11001100.weavergirl.core.plugin.DefaultPluginContext(
              registry,
              Collections.<String, String>emptyMap(),
              "late-probe",
              instrumentation);
      context.registerInstructionProbe(probe);
    } finally {
      InterceptorHolder.setRetransformHook(null);
    }

    assertEquals("big", new ProbeTarget().classify(9));
    assertTrue(
        probe.events.stream().anyMatch(e -> e.startsWith("LINE:classify:")),
        "a probe registered after install must reach an already-loaded class: "
            + put(probe.events));
  }

  /** The body the generated base delegates to; {@code handle} returns its argument unchanged. */
  public static class LateSinkBaseHandler {
    public static String handle(String value) {
      return value;
    }
  }

  private static String put(List<String> events) {
    return String.join(" | ", events);
  }
}
