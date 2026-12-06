package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/** Behavioural tests for array-access reporting. */
class ArrayAccessWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        ArrayAccessWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = ArrayAccessWeaverTest.class.getClassLoader();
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
        "appfixture.ArrayHost",
        ArrayAccessWeaver.weave(
            classBytes(appfixture.ArrayHost.class),
            Collections.singletonList(
                new ArrayAccessWeaver.Plan(
                    method,
                    null,
                    appfixture.ArrayHooks.class.getName().replace('.', '/'),
                    "load",
                    "store",
                    "length"))));
  }

  @Test
  void anElementReadIsReportedAndStillReturnsTheValue() throws Exception {
    appfixture.ArrayHooks.events.setLength(0);
    Class<?> hostType = weave("read");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    int value =
        (int)
            hostType
                .getMethod("read", int[].class, int.class)
                .invoke(instance, new int[] {10, 20, 30}, 1);
    assertEquals(20, value, "the read must still produce the element that was reported");
    assertTrue(
        appfixture.ArrayHooks.events.toString().contains("L1=20,"),
        "an element read must be reported with its index and value: "
            + appfixture.ArrayHooks.events);
  }

  @Test
  void anElementWriteIsReportedAndStillTakesEffect() throws Exception {
    appfixture.ArrayHooks.events.setLength(0);
    Class<?> hostType = weave("write");
    Object instance = hostType.getDeclaredConstructor().newInstance();
    int[] target = new int[3];

    hostType.getMethod("write", int[].class, int.class, int.class).invoke(instance, target, 2, 7);
    assertEquals(7, target[2], "the write must still land in the array");
    assertTrue(
        appfixture.ArrayHooks.events.toString().contains("S2=7,"),
        "an element write must be reported with its index and value: "
            + appfixture.ArrayHooks.events);
  }

  @Test
  void anArrayAccessDoesNotClobberALiveLocal() throws Exception {
    appfixture.ArrayHooks.events.setLength(0);
    Class<?> hostType = weave("markerSurvivesRead");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    int value =
        (int) hostType.getMethod("markerSurvivesRead", int[].class).invoke(instance, new int[] {5});
    assertEquals(12, value, "the live local must keep its value (7 + 5)");
    assertTrue(
        appfixture.ArrayHooks.events.toString().contains("L0=5,"),
        "the read must still be reported: " + appfixture.ArrayHooks.events);
  }

  @Test
  void anArrayLengthIsReported() throws Exception {
    appfixture.ArrayHooks.events.setLength(0);
    Class<?> hostType = weave("length");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    int length =
        (int)
            hostType
                .getMethod("length", Object[].class)
                .invoke(instance, (Object) new String[4]);
    assertEquals(4, length);
    assertTrue(
        appfixture.ArrayHooks.events.toString().contains("N4,"),
        "an arraylength must be reported: " + appfixture.ArrayHooks.events);
  }

  @Test
  void longAndObjectElementsAreReportedToo() throws Exception {
    appfixture.ArrayHooks.events.setLength(0);
    Class<?> hostType = weave("readLong");
    Object instance = hostType.getDeclaredConstructor().newInstance();
    assertEquals(
        9L,
        (long)
            hostType
                .getMethod("readLong", long[].class, int.class)
                .invoke(instance, new long[] {9L, 8L}, 0));
    assertTrue(
        appfixture.ArrayHooks.events.toString().contains("L0=9,"),
        "a category-2 element is boxed for the hook: " + appfixture.ArrayHooks.events);

    appfixture.ArrayHooks.events.setLength(0);
    Class<?> objectHost = weave("readObject");
    Object objectInstance = objectHost.getDeclaredConstructor().newInstance();
    assertEquals(
        "x",
        objectHost
            .getMethod("readObject", String[].class, int.class)
            .invoke(objectInstance, new String[] {"x"}, 0));
    assertTrue(
        appfixture.ArrayHooks.events.toString().contains("L0=x,"),
        "an object element is reported unchanged: " + appfixture.ArrayHooks.events);
  }

  @Test
  void aMethodNoPlanSelectsIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.ArrayHost.class);
    byte[] woven =
        ArrayAccessWeaver.weave(
            original,
            Collections.singletonList(
                new ArrayAccessWeaver.Plan(
                    "doesNotExist",
                    null,
                    appfixture.ArrayHooks.class.getName().replace('.', '/'),
                    "load",
                    "store",
                    "length")));
    assertArrayEquals(original, woven, "no plan, no rewrite");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.ArrayHost.class);
    assertArrayEquals(original, ArrayAccessWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, ArrayAccessWeaver.weave(original, null));
  }
}
