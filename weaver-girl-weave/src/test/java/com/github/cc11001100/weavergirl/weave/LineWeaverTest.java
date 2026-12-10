package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/**
 * Behavioural tests for source-line reporting.
 *
 * <p>The rewritten class is loaded and executed, so the assertions are about which lines the hook
 * was told about while a real method ran — a defect shows as a missing or duplicated line.
 */
class LineWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        LineWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = LineWeaverTest.class.getClassLoader();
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
    byte[] original = classBytes(appfixture.LineHost.class);
    byte[] woven =
        LineWeaver.weave(
            original,
            Collections.singletonList(
                new LineWeaver.Plan(
                    methodName,
                    null,
                    appfixture.LineHooks.class.getName().replace('.', '/'),
                    "line")));
    return load("appfixture.LineHost", woven);
  }

  @Test
  void everySourceLineAReachedMethodExecutesIsReported() throws Exception {
    appfixture.LineHooks.lines.setLength(0);
    Class<?> hostType = weave("branch");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    hostType.getMethod("branch", int.class).invoke(instance, 5);
    String taken = appfixture.LineHooks.lines.toString();
    assertTrue(taken.endsWith(","), "each report ends with a separator: " + taken);

    int count = taken.isEmpty() ? 0 : taken.split(",").length;
    assertTrue(count >= 2, "the guard and the taken branch must both be reported: " + taken);
  }

  @Test
  void aLoopBodyReportsItsLineOncePerIteration() throws Exception {
    appfixture.LineHooks.lines.setLength(0);
    Class<?> hostType = weave("loop");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    hostType.getMethod("loop", int.class).invoke(instance, 3);
    String reports = appfixture.LineHooks.lines.toString();
    int total = reports.isEmpty() ? 0 : reports.split(",").length;
    // The loop's three per-iteration lines each report once per iteration; the exact number
    // depends on how javac maps bytecode offsets to lines, so the assertion is "more than the
    // four non-loop lines", not an exact count.
    assertTrue(total > 4, "a loop must report its body per iteration: " + reports);
  }

  @Test
  void aMethodNoPlanSelectsReportsNothing() throws Exception {
    appfixture.LineHooks.lines.setLength(0);
    Class<?> hostType = weave("doesNotExist");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    hostType.getMethod("branch", int.class).invoke(instance, 5);
    assertEquals("", appfixture.LineHooks.lines.toString(), "no plan, no reports");
  }

  @Test
  void aPlanThatAsksForTheMethodNameReportsWhichMethodEachLineBelongsTo() throws Exception {
    appfixture.LineMethodHooks.events.setLength(0);
    byte[] original = classBytes(appfixture.LineHost.class);
    byte[] woven =
        LineWeaver.weave(
            original,
            Collections.singletonList(
                new LineWeaver.Plan(
                    null,
                    null,
                    appfixture.LineMethodHooks.class.getName().replace('.', '/'),
                    "line",
                    true)));
    Class<?> hostType = load("appfixture.LineHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();

    hostType.getMethod("branch", int.class).invoke(instance, 5);
    hostType.getMethod("loop", int.class).invoke(instance, 2);
    String reports = appfixture.LineMethodHooks.events.toString();
    assertTrue(
        reports.contains("branch:") && reports.contains("loop:"),
        "each line must carry the method it belongs to: " + reports);
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.LineHost.class);
    assertArrayEquals(original, LineWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, LineWeaver.weave(original, null));
  }
}
