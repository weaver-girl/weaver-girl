package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/** Behavioural tests for catch-site reporting. */
class CatchWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        CatchWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = CatchWeaverTest.class.getClassLoader();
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

  private static Class<?> weave(String method) throws Exception {
    return load(
        "appfixture.CatchHost",
        CatchWeaver.weave(
            classBytes(appfixture.CatchHost.class),
            Collections.singletonList(
                new CatchWeaver.Plan(
                    method,
                    null,
                    appfixture.CatchHooks.class.getName().replace('.', '/'),
                    "caught"))));
  }

  @Test
  void anExceptionTheMethodCatchesIsReportedAtTheHandler() throws Exception {
    appfixture.CatchHooks.events.setLength(0);
    Class<?> hostType = weave("safeDivide");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(
        -1,
        (int)
            hostType
                .getMethod("safeDivide", int.class, int.class)
                .invoke(instance, 1, 0),
        "the catch block must still run");
    assertTrue(
        appfixture.CatchHooks.events
            .toString()
            .contains("java.lang.ArithmeticException:java.lang.ArithmeticException"),
        "a caught exception must be reported at handler entry: "
            + appfixture.CatchHooks.events);
  }

  @Test
  void aHandlerThatDoesNotRunReportsNothing() throws Exception {
    appfixture.CatchHooks.events.setLength(0);
    Class<?> hostType = weave("safeDivide");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(
        2,
        (int)
            hostType
                .getMethod("safeDivide", int.class, int.class)
                .invoke(instance, 4, 2));
    assertEquals(
        "", appfixture.CatchHooks.events.toString(), "no exception, no catch report");
  }

  @Test
  void aMultiCatchHandlerIsReportedOnceWithTheActualThrowable() throws Exception {
    appfixture.CatchHooks.events.setLength(0);
    Class<?> hostType = weave("multi");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(
        -2, (int) hostType.getMethod("multi", boolean.class).invoke(instance, true));
    String events = appfixture.CatchHooks.events.toString();
    assertTrue(
        events.contains(":java.lang.IllegalStateException,"),
        "the actual caught exception is reported once for the shared handler: " + events);
    assertEquals(
        1, events.split(",").length, "a shared handler must be instrumented exactly once: " + events);
  }

  @Test
  void anUncaughtExceptionIsNotReported() throws Exception {
    // The catch-site weaver sees handlers, not method exits: a throw with no handler in the method
    // has no handler entry to instrument, so nothing is reported (unlike a method-exit hook).
    appfixture.CatchHooks.events.setLength(0);
    Class<?> hostType = weave("uncaught");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    Throwable thrown =
        assertThrows(
            InvocationTargetException.class,
            () -> hostType.getMethod("uncaught", int.class, int.class).invoke(instance, 1, 0));
    assertTrue(thrown.getCause() instanceof ArithmeticException);
    assertEquals("", appfixture.CatchHooks.events.toString());
  }

  @Test
  void aMethodNoPlanSelectsIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.CatchHost.class);
    byte[] woven =
        CatchWeaver.weave(
            original,
            Collections.singletonList(
                new CatchWeaver.Plan(
                    "doesNotExist",
                    null,
                    appfixture.CatchHooks.class.getName().replace('.', '/'),
                    "caught")));
    assertArrayEquals(original, woven, "no plan, no rewrite");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.CatchHost.class);
    assertArrayEquals(original, CatchWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, CatchWeaver.weave(original, null));
  }
}
