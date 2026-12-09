package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/**
 * Behavioural tests for throw-site reporting.
 *
 * <p>The rewritten class is loaded and run. The decisive case is an exception thrown <em>and caught
 * inside the same method</em>: the entry/exit advice never sees it, only a throw-site hook does —
 * and that is exactly why jvm-sandbox has a separate THROWS event.
 */
class ThrowWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        ThrowWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = ThrowWeaverTest.class.getClassLoader();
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

  private static Class<?> weave(String methodName) throws Exception {
    byte[] original = classBytes(appfixture.ThrowHost.class);
    byte[] woven =
        ThrowWeaver.weave(
            original,
            Collections.singletonList(
                new ThrowWeaver.Plan(
                    methodName,
                    null,
                    appfixture.ThrowHooks.class.getName().replace('.', '/'),
                    "thrown")));
    return load("appfixture.ThrowHost", woven);
  }

  @Test
  void anExceptionThrownAndCaughtInsideTheMethodIsStillReported() throws Exception {
    appfixture.ThrowHooks.events.setLength(0);
    Class<?> hostType = weave("swallowed");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(-1, (int) hostType.getMethod("swallowed", int.class).invoke(instance, -3));
    String events = appfixture.ThrowHooks.events.toString();
    assertTrue(
        events.startsWith("IllegalArgumentException@"),
        "the throw site must be reported even though the method caught it: " + events);
    assertTrue(
        events.contains("@8"),
        "the report must carry the source line of the throw: " + events);
  }

  @Test
  void anExceptionThatEscapesIsReportedOnceAtItsThrowSite() throws Exception {
    appfixture.ThrowHooks.events.setLength(0);
    Class<?> hostType = weave("escapes");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    java.lang.reflect.InvocationTargetException wrapped =
        assertThrows(
            java.lang.reflect.InvocationTargetException.class,
            () -> hostType.getMethod("escapes", int.class).invoke(instance, -2));
    assertInstanceOf(IllegalStateException.class, wrapped.getCause());
    String events = appfixture.ThrowHooks.events.toString();
    assertEquals(
        "IllegalStateException@18;", events, "an escaping exception is reported once, at the throw");
  }

  @Test
  void aNormalReturnReportsNothing() throws Exception {
    appfixture.ThrowHooks.events.setLength(0);
    Class<?> hostType = weave("escapes");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(5, (int) hostType.getMethod("escapes", int.class).invoke(instance, 5));
    assertEquals("", appfixture.ThrowHooks.events.toString(), "no throw, no report");
  }

  @Test
  void aMethodNoPlanSelectsReportsNothing() throws Exception {
    appfixture.ThrowHooks.events.setLength(0);
    Class<?> hostType = weave("doesNotExist");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(-1, (int) hostType.getMethod("swallowed", int.class).invoke(instance, -3));
    assertEquals("", appfixture.ThrowHooks.events.toString(), "no plan, no reports");
  }

  @Test
  void anAthrowingMethodWithNoLineNumberStillReports() throws Exception {
    // Strip the line table so the throw site has currentLine == -1; the weaver must still emit a
    // hook call (pushInt(-1) -> ICONST_M1) rather than skip it.
    byte[] stripped = stripDebug(classBytes(appfixture.ThrowHost.class));
    appfixture.ThrowHooks.events.setLength(0);
    Class<?> woven =
        load("appfixture.ThrowHost",
            ThrowWeaver.weave(stripped, Collections.singletonList(
                new ThrowWeaver.Plan("escapes", null,
                    appfixture.ThrowHooks.class.getName().replace('.', '/'),
                    "thrown"))));
    Object instance = woven.getDeclaredConstructor().newInstance();
    try {
      woven.getMethod("escapes", int.class).invoke(instance, -1);
      fail("the method still throws");
    } catch (java.lang.reflect.InvocationTargetException expected) {
      assertEquals(IllegalStateException.class, expected.getCause().getClass());
    }
    assertFalse(appfixture.ThrowHooks.events.toString().isEmpty(),
        "a throw with no line number is still reported: " + appfixture.ThrowHooks.events);
  }

  @Test
  void aPlanWithAWrongNameOrDescriptorSelectsNoMethod() throws IOException {
    // The selects() predicate must reject both a different name and a different descriptor, or a
    // throw site on the wrong method would be reported.
    byte[] original = classBytes(appfixture.ThrowHost.class);
    byte[] wrongName =
        ThrowWeaver.weave(original, Collections.singletonList(
            new ThrowWeaver.Plan("nothing", null,
                appfixture.ThrowHooks.class.getName().replace('.', '/'), "thrown")));
    assertArrayEquals(original, wrongName, "a plan naming no method selects nothing");
    byte[] wrongDescriptor =
        ThrowWeaver.weave(original, Collections.singletonList(
            new ThrowWeaver.Plan("escapes", "(J)V",
                appfixture.ThrowHooks.class.getName().replace('.', '/'), "thrown")));
    assertArrayEquals(original, wrongDescriptor,
        "a plan whose descriptor does not match selects nothing");
  }

  private static byte[] stripDebug(byte[] classFile) {
    org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(classFile);
    org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(reader, 0);
    reader.accept(writer,
        org.objectweb.asm.ClassReader.SKIP_DEBUG | org.objectweb.asm.ClassReader.SKIP_FRAMES);
    return writer.toByteArray();
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.ThrowHost.class);
    assertArrayEquals(original, ThrowWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, ThrowWeaver.weave(original, null));
  }
}
