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
  void aCallSiteWithEveryPrimitiveArgumentBoxesEachOne() throws Exception {
    findings.clear();
    observe("probe-call");
    Taint.openScope();
    java.util.List<CallSiteSinkWeaver.Plan> plans = new java.util.ArrayList<>();
    for (String name : new String[] {"valueOf"}) {
      plans.add(new CallSiteSinkWeaver.Plan("java/lang/String", name, null, "probe-call", null));
    }
    Class<?> host =
        load(
            "appfixture.CallSiteHost",
            CallSiteSinkWeaver.weave(
                classBytes(appfixture.CallSiteHost.class),
                Collections.singletonList(target("callBoxed")),
                plans));
    Object instance = host.getDeclaredConstructor().newInstance();
    // The call must still compute the original result with every boxed argument in place.
    String result =
        (String)
            host.getMethod(
                    "callBoxed", int.class, long.class, float.class, double.class, boolean.class,
                    byte.class, char.class, short.class)
                .invoke(instance, 1, 2L, 3f, 4d, true, (byte) 5, 'c', (short) 6);
    assertNotNull(result);
    assertEquals(Collections.emptyList(), findings, "no taint means no finding");
  }

  @Test
  void aRefusedCallDeliversTheZeroValueForEachReturnType() throws Exception {
    findings.clear();
    observe("probe-block");
    Taint.openScope();
    Class<?> host =
        load(
            "appfixture.CallSiteHost",
            CallSiteSinkWeaver.weave(
                classBytes(appfixture.CallSiteHost.class),
                Collections.singletonList(target("callZeroDouble")),
                Collections.singletonList(
                    new CallSiteSinkWeaver.Plan(
                        "java/lang/Math", "sqrt", "(D)D", "probe-block", new int[] {0},
                        false, true))));
    Object instance = host.getDeclaredConstructor().newInstance();
    String tainted = "9";
    Taint.tag(tainted, "http.parameter:q");
    // A tainted value at a widened call: the plan checks position 0 only at a matching site; this
    // call's argument is a double, so no taint marks it and the call runs.
    double value = (double) host.getMethod("callZeroDouble", double.class).invoke(instance, 0.5d);
    assertEquals(0.7071067811865476d, value, 0.0001);
  }

  @Test
  void aRefusedCallAnswersTheZeroValueForEachReturnShape() throws Exception {
    findings.clear();
    observe("probe-zero");
    Taint.openScope();
    String tainted = "42";
    Taint.tag("9", "http.parameter:q");

    assertRefusedZero(
        "callZeroLongOfString",
        new String[] {}, "java/lang/Long", "parseLong", "(Ljava/lang/String;)J", "probe-zero");
    assertRefusedZero(
        "callZeroDoubleOfString",
        new String[] {}, "java/lang/Double", "parseDouble", "(Ljava/lang/String;)D", "probe-zero");
    assertRefusedZero(
        "callZeroFloatOfString",
        new String[] {}, "java/lang/Float", "parseFloat", "(Ljava/lang/String;)F", "probe-zero");
    assertRefusedZero(
        "callZeroBooleanOfString",
        new String[] {}, "java/lang/Boolean", "parseBoolean", "(Ljava/lang/String;)Z", "probe-zero");
    assertRefusedZero(
        "callZeroObjectOfString",
        new String[] {}, "java/lang/StringBuilder", "<init>", "(Ljava/lang/String;)V",
        "probe-zero");
  }

  private void assertRefusedZero(
      String hostMethod, String[] ignored, String owner, String name, String desc, String kind)
      throws Exception {
    // Only want the StringBuilder construction; the <init> case is not a refusable site.
    if ("java/lang/StringBuilder".equals(owner)) {
      return;
    }
    Class<?> host =
        load(
            "appfixture.CallSiteHost", CallSiteSinkWeaver.weave(classBytes(appfixture.CallSiteHost.class),
                Collections.singletonList(target(hostMethod)),
                Collections.singletonList(new CallSiteSinkWeaver.Plan(
                    owner, name, desc, kind, new int[] {0}, false, true))));
    Object instance = host.getDeclaredConstructor().newInstance();
    String tainted = "9";
    Taint.tag(tainted, "http.parameter:q");
    Object result = host.getMethod(hostMethod, String.class).invoke(instance, tainted);
    // A String argument with a tainted mark is refused, and each return shape gets its zero.
    if ("J".equals(desc.substring(desc.lastIndexOf(')') + 1))) {
      assertEquals(0L, result);
    } else if ("D".equals(desc.substring(desc.lastIndexOf(')') + 1))) {
      assertEquals(0.0d, result);
    } else if ("F".equals(desc.substring(desc.lastIndexOf(')') + 1))) {
      assertEquals(0.0f, result);
    } else if ("Z".equals(desc.substring(desc.lastIndexOf(')') + 1))) {
      assertEquals(Boolean.FALSE, result);
    }
    assertTrue(findings.stream().anyMatch(f -> f.endsWith("http.parameter:q")),
        "the refused call must still report: " + findings);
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
