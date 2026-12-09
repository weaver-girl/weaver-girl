package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/** Behavioural tests for monitor observation. */
class MonitorWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in = MonitorWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = MonitorWeaverTest.class.getClassLoader();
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

  private static byte[] weave(String method, boolean unwrap) throws IOException {
    return MonitorWeaver.weave(
        classBytes(appfixture.MonitorHost.class),
        Collections.singletonList(
            new MonitorWeaver.Plan(
                method,
                null,
                appfixture.MonitorHooks.class.getName().replace('.', '/'),
                "beforeEnter",
                "afterExit",
                unwrap)));
  }

  @Test
  void aSynchronizedBlockReportsEnterAndExit() throws Exception {
    appfixture.MonitorHooks.events.setLength(0);
    Class<?> hostType = load("appfixture.MonitorHost", weave("block", false));
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(4, (int) hostType.getMethod("block", int.class).invoke(instance, 5));
    String events = appfixture.MonitorHooks.events.toString();
    assertTrue(events.startsWith("E"), "monitorenter must be observed: " + events);
    assertTrue(events.contains("X"), "monitorexit must be observed: " + events);
  }

  @Test
  void anUnwrappedSynchronizedMethodStillWorksAndReports() throws Exception {
    appfixture.MonitorHooks.events.setLength(0);
    Class<?> hostType = load("appfixture.MonitorHost", weave("synchronizedMethod", true));
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(6, (int) hostType.getMethod("synchronizedMethod", int.class).invoke(instance, 5));
    assertEquals(
        "EX", appfixture.MonitorHooks.events.toString(),
        "an ACC_SYNCHRONIZED method's monitor is observed after unwrapping");
  }

  @Test
  void anUnwrappedStaticSynchronizedMethodStillWorks() throws Exception {
    appfixture.MonitorHooks.events.setLength(0);
    Class<?> hostType = load("appfixture.MonitorHost", weave("staticSynchronizedMethod", true));

    assertEquals(
        10,
        (int) hostType.getMethod("staticSynchronizedMethod", int.class).invoke(null, 5),
        "a static synchronized method still computes and stays mutually exclusive");
    assertEquals("EX", appfixture.MonitorHooks.events.toString());
  }

  @Test
  void aSynchronizedMethodIsReleasedBeforeTheExitHookRuns() throws Exception {
    // The hook calls a method on the same object; if the monitor were still held the hook would
    // recurse the lock and deadlock or fail. This proves the release-before-observer order.
    appfixture.MonitorHooks.events.setLength(0);
    Class<?> hostType = load("appfixture.MonitorHost", weave("insideHookWouldDeadlock", true));
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(7, (int) hostType.getMethod("insideHookWouldDeadlock", int.class).invoke(instance, 7));
    String events = appfixture.MonitorHooks.events.toString();
    assertTrue(events.startsWith("E") && events.contains("X"), events);
  }

  @Test
  void everyReturnShapeSurvivesTheUnwrap() throws Exception {
    // A synchronized method returning a long, float, double, void or an object must keep its
    // value: the unwrap stores the return in a fresh local and reloads it with the matching
    // load/store opcode, so a wrong opcode would corrupt a wide value or drop a reference.
    appfixture.MonitorHooks.events.setLength(0);
    Class<?> hostType =
        load("appfixture.MonitorShapesHost", weaveShapes("MonitorShapesHost"));
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(42L, (long) hostType.getMethod("longValue", long.class).invoke(instance, 41L));
    assertEquals(2.5f, (float) hostType.getMethod("floatValue", float.class).invoke(instance, 1.5f));
    assertEquals(3.5d, (double) hostType.getMethod("doubleValue", double.class).invoke(instance, 2.5d));
    hostType.getMethod("voidValue").invoke(instance);
    assertEquals("x", hostType.getMethod("objectValue", Object.class).invoke(instance, "x"));
    assertEquals(10L, (long) hostType.getMethod("staticLong", long.class).invoke(null, 5L));
    assertTrue(appfixture.MonitorHooks.events.toString().contains("X"),
        "the exit hook must run for every shape: " + appfixture.MonitorHooks.events);
  }

  private static byte[] weaveShapes(String simpleName) throws Exception {
    return MonitorWeaver.weave(
        classBytes(Class.forName("appfixture." + simpleName, false,
            MonitorWeaverTest.class.getClassLoader())),
        Collections.singletonList(
            new MonitorWeaver.Plan(
                null,
                null,
                appfixture.MonitorHooks.class.getName().replace('.', '/'),
                "beforeEnter",
                "afterExit",
                true)));
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.MonitorHost.class);
    assertArrayEquals(original, MonitorWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, MonitorWeaver.weave(original, null));
  }
}
