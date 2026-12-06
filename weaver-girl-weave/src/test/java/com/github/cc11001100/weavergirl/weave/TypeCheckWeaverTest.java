package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/** Behavioural tests for type-check reporting. */
class TypeCheckWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        TypeCheckWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = TypeCheckWeaverTest.class.getClassLoader();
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
        "appfixture.TypeCheckHost",
        TypeCheckWeaver.weave(
            classBytes(appfixture.TypeCheckHost.class),
            Collections.singletonList(
                new TypeCheckWeaver.Plan(
                    method,
                    null,
                    appfixture.TypeCheckHooks.class.getName().replace('.', '/'),
                    "instanceOf",
                    "cast"))));
  }

  @Test
  void anInstanceofReportsTheTypeAndItsResult() throws Exception {
    appfixture.TypeCheckHooks.events.setLength(0);
    Class<?> hostType = weave("isString");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(true, hostType.getMethod("isString", Object.class).invoke(instance, "x"));
    assertTrue(
        appfixture.TypeCheckHooks.events.toString().contains("I1:java.lang.String:x,"),
        "a true instanceof must report the target type and result: "
            + appfixture.TypeCheckHooks.events);

    appfixture.TypeCheckHooks.events.setLength(0);
    assertEquals(false, hostType.getMethod("isString", Object.class).invoke(instance, 7));
    assertTrue(
        appfixture.TypeCheckHooks.events.toString().contains("I0:java.lang.String:7,"),
        "a false instanceof must report result 0: " + appfixture.TypeCheckHooks.events);
  }

  @Test
  void aCheckcastIsReportedAndTheValueStillFlows() throws Exception {
    appfixture.TypeCheckHooks.events.setLength(0);
    Class<?> hostType = weave("cast");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals("x", hostType.getMethod("cast", Object.class).invoke(instance, "x"));
    assertTrue(
        appfixture.TypeCheckHooks.events.toString().contains("C:java.lang.String:x,"),
        "a checkcast must be reported with its target type: "
            + appfixture.TypeCheckHooks.events);
  }

  @Test
  void anInstanceofDoesNotClobberALiveLocal() throws Exception {
    appfixture.TypeCheckHooks.events.setLength(0);
    Class<?> hostType = weave("markerSurvivesInstanceOf");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(
        7,
        (int)
            hostType
                .getMethod("markerSurvivesInstanceOf", Object.class)
                .invoke(instance, "x"));
    assertTrue(
        appfixture.TypeCheckHooks.events.toString().contains("I1:java.lang.String:x,"),
        "the instanceof must still be reported: " + appfixture.TypeCheckHooks.events);
  }

  @Test
  void aMethodWithNoTypeCheckReportsNothing() throws Exception {
    appfixture.TypeCheckHooks.events.setLength(0);
    Class<?> hostType = weave("noCheck");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(true, hostType.getMethod("noCheck", int.class).invoke(instance, 3));
    assertEquals("", appfixture.TypeCheckHooks.events.toString());
  }

  @Test
  void aMethodNoPlanSelectsIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.TypeCheckHost.class);
    byte[] woven =
        TypeCheckWeaver.weave(
            original,
            Collections.singletonList(
                new TypeCheckWeaver.Plan(
                    "doesNotExist",
                    null,
                    appfixture.TypeCheckHooks.class.getName().replace('.', '/'),
                    "instanceOf",
                    "cast")));
    assertArrayEquals(original, woven, "no plan, no rewrite");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.TypeCheckHost.class);
    assertArrayEquals(original, TypeCheckWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, TypeCheckWeaver.weave(original, null));
  }
}
