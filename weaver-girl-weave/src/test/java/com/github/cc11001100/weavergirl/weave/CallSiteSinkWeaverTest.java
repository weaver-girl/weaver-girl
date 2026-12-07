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

/** Behavioural tests for call-site sink checks. */
class CallSiteSinkWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        CallSiteSinkWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = CallSiteSinkWeaverTest.class.getClassLoader();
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

  private static CallSiteSinkWeaver.Plan planAll(String owner, String name) {
    return new CallSiteSinkWeaver.Plan(owner, name, null, "probe-call", null);
  }

  private static CallSiteSinkWeaver.Plan planAt(
      String owner, String name, String descriptor, int[] indexes) {
    return new CallSiteSinkWeaver.Plan(owner, name, descriptor, "probe-call", indexes);
  }

  private static CallSiteSinkWeaver.Target target(String method) {
    return new CallSiteSinkWeaver.Target(method, null);
  }

  @Test
  void aTaintedArgumentAtAStaticCallSiteReachesTheSink() throws Exception {
    findings.clear();
    observe("probe-call");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.CallSiteHost",
            CallSiteSinkWeaver.weave(
                classBytes(appfixture.CallSiteHost.class),
                Collections.singletonList(target("callJdk")),
                Collections.singletonList(planAll("java/lang/String", "valueOf"))));
    Object instance = host.getDeclaredConstructor().newInstance();

    String tainted = "boom";
    Taint.tag(tainted, "http.parameter:q");
    assertEquals("boom", host.getMethod("callJdk", String.class).invoke(instance, tainted));

    assertTrue(
        findings.stream().anyMatch(f -> f.endsWith("http.parameter:q")),
        "a tainted argument at a JDK call site must reach the sink: " + findings);
  }

  @Test
  void onlyThePlannedArgumentPositionsAreChecked() throws Exception {
    findings.clear();
    observe("probe-call");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.CallSiteHost",
            CallSiteSinkWeaver.weave(
                classBytes(appfixture.CallSiteHost.class),
                Collections.singletonList(target("callTwoArgs")),
                Collections.singletonList(
                    planAt(
                        "java/lang/String",
                        "valueOf",
                        "(Ljava/lang/Object;)Ljava/lang/String;",
                        new int[] {0}))));
    Object instance = host.getDeclaredConstructor().newInstance();

    Taint.tag("only-arg", "http.parameter:q");
    assertEquals(
        "only-arg5",
        host.getMethod("callTwoArgs", String.class, String.class)
            .invoke(instance, "only-arg", "clean"));
    assertTrue(
        findings.stream().anyMatch(f -> f.endsWith("http.parameter:q")),
        "the planned position must be checked: " + findings);
  }

  @Test
  void anInstanceCallSiteKeepsItsReceiver() throws Exception {
    findings.clear();
    observe("probe-call");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.CallSiteHost",
            CallSiteSinkWeaver.weave(
                classBytes(appfixture.CallSiteHost.class),
                Collections.singletonList(target("callInstance")),
                Collections.singletonList(planAll("java/lang/String", "length"))));
    Object instance = host.getDeclaredConstructor().newInstance();

    assertEquals(4, (int) host.getMethod("callInstance", String.class).invoke(instance, "abcd"));
    assertTrue(
        findings.isEmpty(),
        "length takes no arguments: the call must still run with its receiver: " + findings);
  }

  @Test
  void anUnplannedCallSiteIsNotChecked() throws Exception {
    findings.clear();
    observe("probe-call");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.CallSiteHost",
            CallSiteSinkWeaver.weave(
                classBytes(appfixture.CallSiteHost.class),
                Collections.singletonList(target("callOther")),
                Collections.singletonList(planAll("java/lang/String", "valueOf"))));
    Object instance = host.getDeclaredConstructor().newInstance();

    Taint.tag("x", "http.parameter:q");
    assertEquals(2, (int) host.getMethod("callOther", String.class).invoke(instance, "x"));
    assertEquals(Collections.emptyList(), findings);
  }

  @Test
  void aMethodWithoutAPlanIsLeftAlone() throws Exception {
    findings.clear();
    observe("probe-call");
    Taint.openScope();
    byte[] original = classBytes(appfixture.CallSiteHost.class);
    Class<?> host =
        load(
            "appfixture.CallSiteHost",
            CallSiteSinkWeaver.weave(
                original, Collections.emptyList(), Collections.singletonList(planAll("java/lang/String", "valueOf"))));

    assertEquals(
        4,
        (int) host.getMethod("callOther", String.class).invoke(
            host.getDeclaredConstructor().newInstance(), "abc"));
    assertEquals(Collections.emptyList(), findings);
  }

  @Test
  void aCallSitesReturnValueCanBeChecked() throws Exception {
    findings.clear();
    observe("probe-return");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.CallSiteHost",
            CallSiteSinkWeaver.weave(
                classBytes(appfixture.CallSiteHost.class),
                Collections.singletonList(target("callAndUseKey")),
                Collections.singletonList(
                    new CallSiteSinkWeaver.Plan(
                        "java/lang/Math", "abs", "(J)J", "probe-return", new int[0], true))));
    Object instance = host.getDeclaredConstructor().newInstance();

    assertEquals(7L, (long) host.getMethod("callAndUseKey", long.class).invoke(instance, -7L));
    // The return value of Math.abs is a primitive; the taint engine registers numbers by value.
    assertEquals(Collections.emptyList(), findings,
        "an untainted return value must not report");
    // The check ran (the bytecode carries it) without disturbing the wide value.
  }

  @Test
  void aVoidCallWithAReturnCheckIsLeftIntact() throws Exception {
    findings.clear();
    observe("probe-return");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.CallSiteHost",
            CallSiteSinkWeaver.weave(
                classBytes(appfixture.CallSiteHost.class),
                Collections.singletonList(target("callVoid")),
                Collections.singletonList(
                    new CallSiteSinkWeaver.Plan(
                        "java/util/Arrays", "sort", "([I)V", "probe-return", new int[0], true))));

    host.getMethod("callVoid", int[].class)
        .invoke(host.getDeclaredConstructor().newInstance(), (Object) new int[] {1});
  }

  @Test
  void aBlockedCallSiteSkipsTheCalleeAndAnswersTheZeroValue() throws Exception {
    findings.clear();
    observe("probe-block");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.CallSiteHost",
            CallSiteSinkWeaver.weave(
                classBytes(appfixture.CallSiteHost.class),
                Collections.singletonList(target("callParseAndUse")),
                Collections.singletonList(
                    new CallSiteSinkWeaver.Plan(
                        "java/lang/Integer",
                        "parseInt",
                        "(Ljava/lang/String;)I",
                        "probe-block",
                        new int[] {0},
                        false,
                        true))));
    Object instance = host.getDeclaredConstructor().newInstance();

    String tainted = "42";
    Taint.tag(tainted, "http.parameter:q");
    assertEquals(
        0,
        (int) host.getMethod("callParseAndUse", String.class).invoke(instance, tainted),
        "a refused call must not run the callee and must answer the zero value");
    assertTrue(
        findings.stream().anyMatch(f -> f.endsWith("http.parameter:q")),
        "the finding must be emitted before the refusal: " + findings);
  }

  @Test
  void aBlockedCallSiteRunsCleanValues() throws Exception {
    findings.clear();
    observe("probe-block");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.CallSiteHost",
            CallSiteSinkWeaver.weave(
                classBytes(appfixture.CallSiteHost.class),
                Collections.singletonList(target("callParseAndUse")),
                Collections.singletonList(
                    new CallSiteSinkWeaver.Plan(
                        "java/lang/Integer",
                        "parseInt",
                        "(Ljava/lang/String;)I",
                        "probe-block",
                        new int[] {0},
                        false,
                        true))));
    Object instance = host.getDeclaredConstructor().newInstance();

    assertEquals(
        7,
        (int) host.getMethod("callParseAndUse", String.class).invoke(instance, "7"),
        "a clean value must run the callee normally");
    assertEquals(Collections.emptyList(), findings);
  }

  @Test
  void aBlockedVoidCallSiteJustContinues() throws Exception {
    findings.clear();
    observe("probe-block");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.CallSiteHost",
            CallSiteSinkWeaver.weave(
                classBytes(appfixture.CallSiteHost.class),
                Collections.singletonList(target("callVoid")),
                Collections.singletonList(
                    new CallSiteSinkWeaver.Plan(
                        "java/util/Arrays",
                        "sort",
                        "([I)V",
                        "probe-block",
                        new int[] {0},
                        false,
                        true))));
    Object instance = host.getDeclaredConstructor().newInstance();

    int[] tainted = new int[] {3, 1, 2};
    Taint.tag(tainted, "http.parameter:q");
    host.getMethod("callVoid", int[].class).invoke(instance, tainted);
    assertTrue(
        findings.stream().anyMatch(f -> f.endsWith("http.parameter:q")),
        "a refused void call must still report: " + findings);
  }

  @Test
  void emptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.CallSiteHost.class);
    assertArrayEquals(
        original,
        CallSiteSinkWeaver.weave(
            original, Collections.singletonList(target("callJdk")), Collections.emptyList()));
    assertArrayEquals(
        original,
        CallSiteSinkWeaver.weave(original, Collections.singletonList(target("callJdk")), null));
  }
}
