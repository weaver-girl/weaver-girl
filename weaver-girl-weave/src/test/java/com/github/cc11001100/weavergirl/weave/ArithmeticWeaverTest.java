package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;

/** Behavioural tests for arithmetic-result reporting. */
class ArithmeticWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        ArithmeticWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = ArithmeticWeaverTest.class.getClassLoader();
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
        "appfixture.ArithmeticHost",
        ArithmeticWeaver.weave(
            classBytes(appfixture.ArithmeticHost.class),
            Collections.singletonList(
                new ArithmeticWeaver.Plan(
                    method,
                    null,
                    appfixture.ArithmeticHooks.class.getName().replace('.', '/'),
                    "result"))));
  }

  private static String events() {
    return appfixture.ArithmeticHooks.events.toString();
  }

  @Test
  void anIntAdditionIsReportedWithItsResult() throws Exception {
    appfixture.ArithmeticHooks.events.setLength(0);
    Class<?> hostType = weave("add");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(30, (int) hostType.getMethod("add", int.class, int.class).invoke(instance, 7, 23));
    assertEquals("add:" + Opcodes.IADD + "=30,", events());
  }

  @Test
  void aShiftIsReported() throws Exception {
    appfixture.ArithmeticHooks.events.setLength(0);
    Class<?> hostType = weave("shift");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(24, (int) hostType.getMethod("shift", int.class, int.class).invoke(instance, 3, 3));
    assertEquals("shift:" + Opcodes.ISHL + "=24,", events());
  }

  @Test
  void aWideResultIsParkedReportedAndReloaded() throws Exception {
    appfixture.ArithmeticHooks.events.setLength(0);
    Class<?> hostType = weave("multiply");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(
        5000000000L,
        (long) hostType.getMethod("multiply", long.class, long.class).invoke(instance, 50000L, 100000L));
    assertEquals("multiply:" + Opcodes.LMUL + "=5000000000,", events());

    appfixture.ArithmeticHooks.events.setLength(0);
    Class<?> andHost = weave("and");
    Object andInstance = andHost.getDeclaredConstructor().newInstance();
    assertEquals(4L, (long) andHost.getMethod("and", long.class, long.class).invoke(andInstance, 12L, 6L));
    assertEquals("and:" + Opcodes.LAND + "=4,", events());
  }

  @Test
  void floatAndDoubleResultsAreBoxedByTheirType() throws Exception {
    appfixture.ArithmeticHooks.events.setLength(0);
    Class<?> floatHost = weave("half");
    Object floatInstance = floatHost.getDeclaredConstructor().newInstance();
    assertEquals(2.5f, (float) floatHost.getMethod("half", float.class).invoke(floatInstance, 5f));
    assertEquals("half:" + Opcodes.FDIV + "=2.5,", events());

    appfixture.ArithmeticHooks.events.setLength(0);
    Class<?> doubleHost = weave("scale");
    Object doubleInstance = doubleHost.getDeclaredConstructor().newInstance();
    assertEquals(3.0, (double) doubleHost.getMethod("scale", double.class).invoke(doubleInstance, 2.0));
    assertEquals("scale:" + Opcodes.DMUL + "=3.0,", events());
  }

  @Test
  void aMethodWithoutArithmeticReportsNothing() throws Exception {
    appfixture.ArithmeticHooks.events.setLength(0);
    Class<?> hostType = weave("noArithmetic");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(3, (int) hostType.getMethod("noArithmetic", int.class).invoke(instance, 3));
    assertEquals("", events());
  }

  @Test
  void aMethodNoPlanSelectsIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.ArithmeticHost.class);
    byte[] woven =
        ArithmeticWeaver.weave(
            original,
            Collections.singletonList(
                new ArithmeticWeaver.Plan(
                    "doesNotExist",
                    null,
                    appfixture.ArithmeticHooks.class.getName().replace('.', '/'),
                    "result")));
    assertArrayEquals(original, woven, "no plan, no rewrite");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.ArithmeticHost.class);
    assertArrayEquals(original, ArithmeticWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, ArithmeticWeaver.weave(original, null));
  }
}
