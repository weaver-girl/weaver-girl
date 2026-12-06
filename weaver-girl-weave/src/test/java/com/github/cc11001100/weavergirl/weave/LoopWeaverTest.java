package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/** Behavioural tests for loop back-edge reporting. */
class LoopWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        LoopWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = LoopWeaverTest.class.getClassLoader();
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
        "appfixture.LoopHost",
        LoopWeaver.weave(
            classBytes(appfixture.LoopHost.class),
            Collections.singletonList(
                new LoopWeaver.Plan(
                    method,
                    null,
                    appfixture.LoopHooks.class.getName().replace('.', '/'),
                    "loop"))));
  }

  private static int count(String haystack, String needle) {
    int count = 0;
    int at = haystack.indexOf(needle);
    while (at >= 0) {
      count++;
      at = haystack.indexOf(needle, at + needle.length());
    }
    return count;
  }

  @Test
  void aForLoopReportsOneBackEdgePerIteration() throws Exception {
    appfixture.LoopHooks.events.setLength(0);
    Class<?> hostType = weave("forLoop");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(6, (int) hostType.getMethod("forLoop", int.class).invoke(instance, 4));
    assertEquals(
        4,
        count(appfixture.LoopHooks.events.toString(), "forLoop#"),
        "a for loop with four iterations has four back-edges: "
            + appfixture.LoopHooks.events);
  }

  @Test
  void aWhileLoopIsReportedToo() throws Exception {
    appfixture.LoopHooks.events.setLength(0);
    Class<?> hostType = weave("whileLoop");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(6, (int) hostType.getMethod("whileLoop", int.class).invoke(instance, 3));
    assertTrue(
        appfixture.LoopHooks.events.toString().contains("whileLoop#"),
        "a while loop must be recognized as a back-edge: " + appfixture.LoopHooks.events);
    assertEquals(3, count(appfixture.LoopHooks.events.toString(), "whileLoop#"));
  }

  @Test
  void aLoopFreeMethodReportsNothing() throws Exception {
    appfixture.LoopHooks.events.setLength(0);
    Class<?> hostType = weave("noLoop");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(7, (int) hostType.getMethod("noLoop", int.class, int.class).invoke(instance, 3, 4));
    assertEquals(
        "", appfixture.LoopHooks.events.toString(), "no back-edge, no report");
  }

  @Test
  void aMethodNoPlanSelectsIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.LoopHost.class);
    byte[] woven =
        LoopWeaver.weave(
            original,
            Collections.singletonList(
                new LoopWeaver.Plan(
                    "doesNotExist",
                    null,
                    appfixture.LoopHooks.class.getName().replace('.', '/'),
                    "loop")));
    assertArrayEquals(original, woven, "no plan, no rewrite");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.LoopHost.class);
    assertArrayEquals(original, LoopWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, LoopWeaver.weave(original, null));
  }
}
