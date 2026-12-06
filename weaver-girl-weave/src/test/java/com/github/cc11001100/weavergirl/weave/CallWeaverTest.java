package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/**
 * Behavioural tests for reporting a method's outgoing calls.
 *
 * <p>The rewritten class is loaded and run, so the assertions are about which calls the hook saw
 * while real code executed — including the calls that threw.
 */
class CallWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in = CallWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = CallWeaverTest.class.getClassLoader();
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

  private static Class<?> weaveWith(String hookOwner) throws Exception {
    byte[] original = classBytes(appfixture.CallHost.class);
    byte[] woven =
        CallWeaver.weave(
            original,
            Collections.singletonList(new CallWeaver.Target("outer", null)),
            Collections.singletonList(
                new CallWeaver.Plan(
                    appfixture.CallHost.class.getName().replace('.', '/'),
                    "inner",
                    hookOwner,
                    "before",
                    "after",
                    "thrown")));
    return load("appfixture.CallHost", woven);
  }

  @Test
  void aCallToTheSelectedMethodIsReportedAroundIt() throws Exception {
    appfixture.CallHooks.events.setLength(0);
    Class<?> hostType = weaveWith(appfixture.CallHooks.class.getName().replace('.', '/'));
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals("inner:x!", hostType.getMethod("outer", String.class).invoke(instance, "x"));
    assertEquals(
        "B(appfixture.CallHost(Ljava/lang/String;)Ljava/lang/String;)A",
        appfixture.CallHooks.events.toString(),
        "the call must be reported before and after");
  }

  @Test
  void aCallThatThrowsIsReportedThenRethrown() throws Exception {
    appfixture.CallHooks.events.setLength(0);
    byte[] original = classBytes(appfixture.CallHost.class);
    byte[] woven =
        CallWeaver.weave(
            original,
            Collections.singletonList(new CallWeaver.Target("boom", null)),
            Collections.singletonList(
                new CallWeaver.Plan(
                    "java/lang/Integer",
                    "parseInt",
                    appfixture.CallHooks.class.getName().replace('.', '/'),
                    "before",
                    "after",
                    "thrown")));
    Class<?> hostType = load("appfixture.CallHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();

    java.lang.reflect.InvocationTargetException wrapped =
        assertThrows(
            java.lang.reflect.InvocationTargetException.class,
            () -> hostType.getMethod("boom").invoke(instance));
    assertInstanceOf(NumberFormatException.class, wrapped.getCause());
    String events = appfixture.CallHooks.events.toString();
    assertTrue(events.startsWith("B("), events);
    assertTrue(events.contains("T(NumberFormatException)"), "the throw must be reported: " + events);
    assertFalse(events.contains("A"), "a throwing call must not report a normal return: " + events);
  }

  @Test
  void aCallNoPlanSelectsIsLeftAlone() throws Exception {
    appfixture.CallHooks.events.setLength(0);
    byte[] original = classBytes(appfixture.CallHost.class);
    byte[] woven =
        CallWeaver.weave(
            original,
            Collections.singletonList(new CallWeaver.Target("outer", null)),
            Collections.singletonList(
                new CallWeaver.Plan(
                    "java/lang/String",
                    "length",
                    appfixture.CallHooks.class.getName().replace('.', '/'),
                    "before",
                    "after",
                    null)));
    Class<?> hostType = load("appfixture.CallHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals("inner:x!", hostType.getMethod("outer", String.class).invoke(instance, "x"));
    assertEquals("", appfixture.CallHooks.events.toString(), "an unselected callee reports nothing");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.CallHost.class);
    assertArrayEquals(
        original,
        CallWeaver.weave(
            original, Collections.singletonList(new CallWeaver.Target("outer", null)),
            Collections.emptyList()));
    assertArrayEquals(original, CallWeaver.weave(original, null, null));
  }
}
