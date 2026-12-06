package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;

/** Behavioural tests for conditional-branch outcome reporting. */
class BranchWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in = BranchWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = BranchWeaverTest.class.getClassLoader();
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
        "appfixture.BranchHost",
        BranchWeaver.weave(
            classBytes(appfixture.BranchHost.class),
            Collections.singletonList(
                new BranchWeaver.Plan(
                    method,
                    null,
                    appfixture.BranchHooks.class.getName().replace('.', '/'),
                    "branch"))));
  }

  private static String events() {
    return appfixture.BranchHooks.events.toString();
  }

  @Test
  void theFallThroughOfATakenComparisonIsReported() throws Exception {
    appfixture.BranchHooks.events.setLength(0);
    Class<?> hostType = weave("sign");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    // value > 0 compiles to `ifle`, so 5 does not jump.
    assertEquals(1, (int) hostType.getMethod("sign", int.class).invoke(instance, 5));
    assertEquals("sign#0:" + Opcodes.IFLE + "=0,", events());
  }

  @Test
  void eachConditionalSiteReportsItsOwnOutcome() throws Exception {
    appfixture.BranchHooks.events.setLength(0);
    Class<?> hostType = weave("sign");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    // -5: the first ifle jumps; the second ifge does not.
    assertEquals(-1, (int) hostType.getMethod("sign", int.class).invoke(instance, -5));
    assertEquals(
        "sign#0:" + Opcodes.IFLE + "=1," + "sign#1:" + Opcodes.IFGE + "=0,", events());

    appfixture.BranchHooks.events.setLength(0);
    // 0: both comparisons jump over their return.
    assertEquals(0, (int) hostType.getMethod("sign", int.class).invoke(instance, 0));
    assertEquals(
        "sign#0:" + Opcodes.IFLE + "=1," + "sign#1:" + Opcodes.IFGE + "=1,", events());
  }

  @Test
  void aLoopConditionIsReportedOnEveryEvaluation() throws Exception {
    appfixture.BranchHooks.events.setLength(0);
    Class<?> hostType = weave("sum");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(3, (int) hostType.getMethod("sum", int.class).invoke(instance, 3));
    String report = events();
    String notTaken = "sum#0:" + Opcodes.IF_ICMPGE + "=0,";
    String taken = "sum#0:" + Opcodes.IF_ICMPGE + "=1,";
    assertEquals(3, occurrences(report, notTaken), report);
    assertEquals(1, occurrences(report, taken), report);
    assertEquals(4, occurrences(report, "sum#0:"), report);
  }

  @Test
  void aNullCheckReportsBothOutcomes() throws Exception {
    appfixture.BranchHooks.events.setLength(0);
    Class<?> hostType = weave("isNull");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertTrue((boolean) hostType.getMethod("isNull", Object.class).invoke(instance, (Object) null));
    assertEquals("isNull#0:" + Opcodes.IFNONNULL + "=0,", events());

    appfixture.BranchHooks.events.setLength(0);
    assertFalse((boolean) hostType.getMethod("isNull", Object.class).invoke(instance, "x"));
    assertEquals("isNull#0:" + Opcodes.IFNONNULL + "=1,", events());
  }

  @Test
  void aMethodWithNoConditionalBranchReportsNothing() throws Exception {
    appfixture.BranchHooks.events.setLength(0);
    Class<?> hostType = weave("noBranch");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(7, (int) hostType.getMethod("noBranch", int.class, int.class).invoke(instance, 3, 4));
    assertEquals("", events());
  }

  @Test
  void anUnplannedOrEmptyPlanLeavesTheClassAlone() throws IOException {
    byte[] original = classBytes(appfixture.BranchHost.class);
    assertArrayEquals(original, BranchWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, BranchWeaver.weave(original, null));
    assertArrayEquals(
        original,
        BranchWeaver.weave(
            original,
            Collections.singletonList(
                new BranchWeaver.Plan(
                    "doesNotExist",
                    null,
                    appfixture.BranchHooks.class.getName().replace('.', '/'),
                    "branch"))));
  }

  private static int occurrences(String text, String needle) {
    int count = 0;
    int index = 0;
    while ((index = text.indexOf(needle, index)) >= 0) {
      count++;
      index += needle.length();
    }
    return count;
  }
}
