package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;

/** Behavioural tests for numeric-constant reporting. */
class NumericConstantWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        NumericConstantWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = NumericConstantWeaverTest.class.getClassLoader();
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
        "appfixture.NumericConstantHost",
        NumericConstantWeaver.weave(
            classBytes(appfixture.NumericConstantHost.class),
            Collections.singletonList(
                new NumericConstantWeaver.Plan(
                    method,
                    null,
                    appfixture.NumericConstantHooks.class.getName().replace('.', '/'),
                    "constant"))));
  }

  private static String events() {
    return appfixture.NumericConstantHooks.events.toString();
  }

  @Test
  void aByteSizedIntIsReportedWithItsOpcode() throws Exception {
    appfixture.NumericConstantHooks.events.setLength(0);
    Class<?> hostType = weave("small");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(42, (int) hostType.getMethod("small").invoke(instance));
    assertEquals("small:" + Opcodes.BIPUSH + "=42,", events());
  }

  @Test
  void aTinyIntKeepsItsIconstOpcode() throws Exception {
    appfixture.NumericConstantHooks.events.setLength(0);
    Class<?> hostType = weave("tiny");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(-1, (int) hostType.getMethod("tiny").invoke(instance));
    assertEquals("tiny:" + Opcodes.ICONST_M1 + "=-1,", events());
  }

  @Test
  void aLargeIntArrivesThroughLdc() throws Exception {
    appfixture.NumericConstantHooks.events.setLength(0);
    Class<?> hostType = weave("large");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(100000, (int) hostType.getMethod("large").invoke(instance));
    assertEquals("large:" + Opcodes.LDC + "=100000,", events());
  }

  @Test
  void wideAndFloatingConstantsAreBoxedByTheirType() throws Exception {
    appfixture.NumericConstantHooks.events.setLength(0);
    Class<?> hostType = weave("big");
    Object instance = hostType.getDeclaredConstructor().newInstance();
    assertEquals(5000000000L, (long) hostType.getMethod("big").invoke(instance));
    assertEquals("big:" + Opcodes.LDC + "=5000000000,", events());

    appfixture.NumericConstantHooks.events.setLength(0);
    Class<?> floatHost = weave("half");
    Object floatInstance = floatHost.getDeclaredConstructor().newInstance();
    assertEquals(0.5f, (float) floatHost.getMethod("half").invoke(floatInstance));
    assertEquals("half:" + Opcodes.LDC + "=0.5,", events());

    appfixture.NumericConstantHooks.events.setLength(0);
    Class<?> doubleHost = weave("quarter");
    Object doubleInstance = doubleHost.getDeclaredConstructor().newInstance();
    assertEquals(0.25, (double) doubleHost.getMethod("quarter").invoke(doubleInstance));
    assertEquals("quarter:" + Opcodes.LDC + "=0.25,", events());
  }

  @Test
  void aComputedConstantIsReportedAndTheArithmeticStillWorks() throws Exception {
    appfixture.NumericConstantHooks.events.setLength(0);
    Class<?> hostType = weave("computed");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(10, (int) hostType.getMethod("computed", int.class).invoke(instance, 3));
    assertEquals("computed:" + Opcodes.BIPUSH + "=7,", events());
  }

  @Test
  void aMethodWithoutNumericConstantsReportsNothing() throws Exception {
    appfixture.NumericConstantHooks.events.setLength(0);
    Class<?> hostType = weave("pass");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(3, (int) hostType.getMethod("pass", int.class).invoke(instance, 3));
    assertEquals("", events());
  }

  @Test
  void aMethodNoPlanSelectsIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.NumericConstantHost.class);
    byte[] woven =
        NumericConstantWeaver.weave(
            original,
            Collections.singletonList(
                new NumericConstantWeaver.Plan(
                    "doesNotExist",
                    null,
                    appfixture.NumericConstantHooks.class.getName().replace('.', '/'),
                    "constant")));
    assertArrayEquals(original, woven, "no plan, no rewrite");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.NumericConstantHost.class);
    assertArrayEquals(original, NumericConstantWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, NumericConstantWeaver.weave(original, null));
  }
}
