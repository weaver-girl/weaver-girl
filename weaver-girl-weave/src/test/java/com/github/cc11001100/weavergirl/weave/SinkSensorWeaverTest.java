package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.api.taint.TaintBridge;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Behavioural tests for the in-body sink sensor. */
class SinkSensorWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        SinkSensorWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
      assertNotNull(in, "test class bytes must be on the classpath: " + resource);
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    }
  }

  private static Class<?> load(String className, byte[] bytes) throws Exception {
    ClassLoader parent = SinkSensorWeaverTest.class.getClassLoader();
    ClassLoader loader =
        new ClassLoader(parent) {
          @Override
          protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals(className)) {
              Class<?> loaded = findLoadedClass(name);
              if (loaded == null) {
                loaded = defineClass(name, bytes, 0, bytes.length);
              }
              if (resolve) {
                resolveClass(loaded);
              }
              return loaded;
            }
            return super.loadClass(name, resolve);
          }
        };
    return loader.loadClass(className);
  }

  /** Collects the slice labels a sink reports for a matching kind. */
  private final List<String> findings = new ArrayList<>();
  private TaintBridge.SinkObserver observer;

  @AfterEach
  void removeObserver() {
    if (observer != null) {
      TaintBridge.removeObserver(observer);
      observer = null;
    }
    Taint.closeScope();
  }

  private void observe(String onlyKind) {
    observer =
        (sourceLabel, sinkKind, argument, start, end) -> {
          if (onlyKind == null || onlyKind.equals(sinkKind)) {
            findings.add(sinkKind + ":" + sourceLabel);
          }
        };
    TaintBridge.addObserver(observer);
  }

  private static SinkSensorWeaver.Plan plan(
      String method, int[] arguments, boolean returnValue) {
    return new SinkSensorWeaver.Plan(
        "appfixture/SinkSensorHost", method, null, "probe-sink", arguments, returnValue);
  }

  private static SinkSensorWeaver.Plan plan(
      String method, String kind, int[] arguments, boolean returnValue) {
    return new SinkSensorWeaver.Plan(
        "appfixture/SinkSensorHost", method, null, kind, arguments, returnValue);
  }

  @Test
  void aTaintedArgumentReachesTheSinkBeforeTheBodyRuns() throws Exception {
    findings.clear();
    observe("probe-sink");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.SinkSensorHost",
            SinkSensorWeaver.weave(
                classBytes(appfixture.SinkSensorHost.class),
                Collections.singletonList(plan("sinkArg", new int[] {0, 1, 2}, false))));
    Object instance = host.getDeclaredConstructor().newInstance();

    String tainted = "AAAA";
    Taint.tag(tainted, "http.parameter:q");
    assertEquals(
        5, (int) host.getMethod("sinkArg", String.class, int.class, long.class)
            .invoke(instance, tainted, 1, 0L));

    assertTrue(
        findings.stream().anyMatch(f -> f.endsWith("http.parameter:q")),
        "a tainted argument must be reported at the body entry: " + findings);
  }

  @Test
  void everyPlannedArgumentPositionIsChecked() throws Exception {
    findings.clear();
    observe("probe-sink");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.SinkSensorHost",
            SinkSensorWeaver.weave(
                classBytes(appfixture.SinkSensorHost.class),
                Collections.singletonList(plan("sinkArg", new int[] {0}, false))));
    Object instance = host.getDeclaredConstructor().newInstance();

    Taint.tag("xz", "http.header:X");
    host.getMethod("sinkArg", String.class, int.class, long.class).invoke(instance, "xz", 1, 0L);
    assertTrue(
        findings.stream().anyMatch(f -> f.endsWith("http.header:X")),
        "the planned position must be checked: " + findings);
  }

  @Test
  void aTaintedReturnValueIsCheckedBeforeItLeaves() throws Exception {
    findings.clear();
    observe("probe-return");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.SinkSensorHost",
            SinkSensorWeaver.weave(
                classBytes(appfixture.SinkSensorHost.class),
                Collections.singletonList(
                    plan("sinkReturn", "probe-return", new int[0], true))));
    Object instance = host.getDeclaredConstructor().newInstance();

    String tainted = "payload";
    Taint.tag(tainted, "http.cookie:sid");
    assertEquals(
        "payload",
        host.getMethod("sinkReturn", String.class, String.class).invoke(instance, "pre", tainted));

    assertTrue(
        findings.stream().anyMatch(f -> f.endsWith("http.cookie:sid")),
        "a tainted return value must be reported: " + findings);
  }

  @Test
  void aMethodWithoutAPlanIsLeftAlone() throws Exception {
    findings.clear();
    observe("probe-sink");
    Taint.openScope();
    byte[] original = classBytes(appfixture.SinkSensorHost.class);
    Class<?> host =
        load(
            "appfixture.SinkSensorHost",
            SinkSensorWeaver.weave(
                original, Collections.singletonList(plan("doesNotExist", new int[] {0}, false))));
    Object instance = host.getDeclaredConstructor().newInstance();

    Taint.tag("t", "http.parameter:q");
    host.getMethod("plain", String.class).invoke(instance, "t");
    assertEquals(Collections.emptyList(), findings);
  }

  @Test
  void aLiveBodyLocalSurvivesTheEntryCheck() throws Exception {
    findings.clear();
    observe("probe-sink");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.SinkSensorHost",
            SinkSensorWeaver.weave(
                classBytes(appfixture.SinkSensorHost.class),
                Collections.singletonList(plan("markerSurvivesSensor", new int[] {0}, false))));
    Object instance = host.getDeclaredConstructor().newInstance();

    String tainted = "v";
    Taint.tag(tainted, "http.parameter:q");
    assertEquals(
        "v:7",
        host.getMethod("markerSurvivesSensor", String.class).invoke(instance, tainted),
        "the body local must keep its value");
  }

  @Test
  void aStaticWideParameterAndReturnAreBoxed() throws Exception {
    findings.clear();
    observe("probe-sink");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.SinkSensorHost",
            SinkSensorWeaver.weave(
                classBytes(appfixture.SinkSensorHost.class),
                Collections.singletonList(plan("staticWide", new int[] {0}, true))));

    assertEquals(
        6.0,
        (double) host.getMethod("staticWide", double.class).invoke(null, 3.0),
        "a wide parameter and return must survive the check");
  }

  @Test
  void aReceiverTargetChecksTheObjectItself() throws Exception {
    findings.clear();
    observe("probe-receiver");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.SinkSensorHost",
            SinkSensorWeaver.weave(
                classBytes(appfixture.SinkSensorHost.class),
                Collections.singletonList(
                    new SinkSensorWeaver.Plan(
                        "appfixture/SinkSensorHost", "describe", null, "probe-receiver",
                        new int[0], false, true))));
    Object instance = host.getDeclaredConstructor().newInstance();

    Taint.tag(instance, "http.parameter:q");
    host.getMethod("describe").invoke(instance);

    assertTrue(
        findings.stream().anyMatch(f -> f.endsWith("http.parameter:q")),
        "a receiver target must check the object itself: " + findings);
  }

  @Test
  void aReceiverTargetIsSkippedForAStaticMethod() throws Exception {
    findings.clear();
    observe("probe-receiver");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.SinkSensorHost",
            SinkSensorWeaver.weave(
                classBytes(appfixture.SinkSensorHost.class),
                Collections.singletonList(
                    new SinkSensorWeaver.Plan(
                        "appfixture/SinkSensorHost", "describeStatic", null, "probe-receiver",
                        new int[0], false, true))));

    assertEquals(
        "static",
        host.getMethod("describeStatic").invoke(null),
        "a static method's receiver target must be skipped, not fail verification");
    assertEquals(Collections.emptyList(), findings);
  }

  @Test
  void aBlockedCheckRefusesTheMethodBody() throws Exception {
    findings.clear();
    observe("probe-block");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.SinkSensorHost",
            SinkSensorWeaver.weave(
                classBytes(appfixture.SinkSensorHost.class),
                Collections.singletonList(
                    new SinkSensorWeaver.Plan(
                        "appfixture/SinkSensorHost", "sinkArg", null, "probe-block",
                        new int[] {0}, false, false, true))));
    Object instance = host.getDeclaredConstructor().newInstance();

    String tainted = "payload";
    Taint.tag(tainted, "http.parameter:q");
    // The method returns first.length() + second + third; a refused call answers the zero value.
    int result =
        (int) host.getMethod("sinkArg", String.class, int.class, long.class)
            .invoke(instance, tainted, 1, 0L);
    assertEquals(0, result, "a blocked sink must refuse the body and return the zero value");
    assertTrue(
        findings.stream().anyMatch(f -> f.endsWith("http.parameter:q")),
        "the finding must still be emitted before the refusal: " + findings);
  }

  @Test
  void aBlockedCheckOnACleanValueRunsTheBody() throws Exception {
    findings.clear();
    observe("probe-block");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.SinkSensorHost",
            SinkSensorWeaver.weave(
                classBytes(appfixture.SinkSensorHost.class),
                Collections.singletonList(
                    new SinkSensorWeaver.Plan(
                        "appfixture/SinkSensorHost", "sinkArg", null, "probe-block",
                        new int[] {0}, false, false, true))));
    Object instance = host.getDeclaredConstructor().newInstance();

    int result =
        (int) host.getMethod("sinkArg", String.class, int.class, long.class)
            .invoke(instance, "clean", 2, 0L);
    assertEquals(7, result, "an untainted value must run normally: clean.length()+2");
  }

  @Test
  void aBlockedVoidMethodReturnsWithoutDoingAnything() throws Exception {
    findings.clear();
    observe("probe-block");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.SinkSensorHost",
            SinkSensorWeaver.weave(
                classBytes(appfixture.SinkSensorHost.class),
                Collections.singletonList(
                    new SinkSensorWeaver.Plan(
                        "appfixture/SinkSensorHost", "plain", null, "probe-block",
                        new int[] {0}, false, false, true))));
    Object instance = host.getDeclaredConstructor().newInstance();

    String tainted = "payload";
    Taint.tag(tainted, "http.parameter:q");
    host.getMethod("plain", String.class).invoke(instance, tainted);
  }

  @Test
  void aLoudRefusalThrowsTaintBlockedException() throws Exception {
    findings.clear();
    observe("probe-loud");
    Taint.openScope();
    Taint.setBlockThrows(true);
    try {
      Class<?> host =
          load(
              "appfixture.SinkSensorHost",
              SinkSensorWeaver.weave(
                  classBytes(appfixture.SinkSensorHost.class),
                  Collections.singletonList(
                      new SinkSensorWeaver.Plan(
                          "appfixture/SinkSensorHost", "sinkArg", null, "probe-loud",
                          new int[] {0}, false, false, true))));
      Object instance = host.getDeclaredConstructor().newInstance();

      String tainted = "payload";
      Taint.tag(tainted, "http.parameter:q");
      java.lang.reflect.InvocationTargetException thrown = null;
      try {
        host.getMethod("sinkArg", String.class, int.class, long.class)
            .invoke(instance, tainted, 1, 0L);
      } catch (java.lang.reflect.InvocationTargetException e) {
        thrown = e;
      }
      assertNotNull(thrown, "a loud refusal must throw");
      assertTrue(
          thrown.getCause() instanceof com.github.cc11001100.weavergirl.api.taint.TaintBlockedException,
          "the refusal exception must be TaintBlockedException: " + thrown.getCause());
      assertEquals(
          "probe-loud",
          ((com.github.cc11001100.weavergirl.api.taint.TaintBlockedException) thrown.getCause())
              .sinkKind());
    } finally {
      Taint.setBlockThrows(false);
    }
  }

  @Test
  void aTaintedReceiverOnToStringDoesNotRecurse() throws Exception {
    findings.clear();
    observe("probe-tostring");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.SinkSensorHost",
            SinkSensorWeaver.weave(
                classBytes(appfixture.SinkSensorHost.class),
                Collections.singletonList(
                    new SinkSensorWeaver.Plan(
                        "appfixture/SinkSensorHost", "toString", null, "probe-tostring",
                        new int[0], false, true))));
    Object instance = host.getDeclaredConstructor().newInstance();

    Taint.tag(instance, "http.parameter:obj");
    // Renders the tainted object: the sink reports it, and the render inside the sink must not
    // call toString again (the re-entrancy guard stops the second entry).
    String rendered = host.getMethod("toString").invoke(instance).toString();
    assertEquals("SinkSensorHost", rendered);
    // One call renders the value for the finding; the render's own nested sink answers without
    // reporting, but the toString it invoked is still counted. Bounded at 2 proves the recursion
    // stopped (without the guard it reached 1269 before the stack ran out).
    assertEquals(
        2,
        (int) host.getField("toStringCalls").get(instance),
        "the render inside the sink must not recurse past one nested call");
    assertTrue(
        findings.stream().anyMatch(f -> f.endsWith("http.parameter:obj")),
        "a tainted toString render must be reported: " + findings);
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.SinkSensorHost.class);
    assertArrayEquals(original, SinkSensorWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, SinkSensorWeaver.weave(original, null));
  }

  @Test
  void aPlanForAnotherClassDoesNotRewriteThisOne() throws IOException {
    byte[] original = classBytes(appfixture.SinkSensorHost.class);
    SinkSensorWeaver.Plan other =
        new SinkSensorWeaver.Plan(
            "appfixture/Other", "sinkArg", null, "probe-sink", new int[] {0}, false);
    assertArrayEquals(original, SinkSensorWeaver.weave(original, Collections.singletonList(other)));
  }
}
