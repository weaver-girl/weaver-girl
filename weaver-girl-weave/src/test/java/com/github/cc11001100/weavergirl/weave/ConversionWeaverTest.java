package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;

/** Behavioural tests for numeric-conversion reporting. */
class ConversionWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        ConversionWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = ConversionWeaverTest.class.getClassLoader();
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
        "appfixture.ConversionHost",
        ConversionWeaver.weave(
            classBytes(appfixture.ConversionHost.class),
            Collections.singletonList(
                new ConversionWeaver.Plan(
                    method,
                    null,
                    appfixture.ConversionHooks.class.getName().replace('.', '/'),
                    "converted"))));
  }

  private static String events() {
    return appfixture.ConversionHooks.events.toString();
  }

  @Test
  void aWideningConversionReportsBothValues() throws Exception {
    appfixture.ConversionHooks.events.setLength(0);
    Class<?> hostType = weave("widen");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(42L, (long) hostType.getMethod("widen", int.class).invoke(instance, 42));
    assertEquals("widen:" + Opcodes.I2L + ":42->42,", events());
  }

  @Test
  void aNarrowingConversionReportsTheTruncatedValue() throws Exception {
    appfixture.ConversionHooks.events.setLength(0);
    Class<?> hostType = weave("narrow");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(
        -1, (int) hostType.getMethod("narrow", long.class).invoke(instance, 4294967295L));
    assertEquals("narrow:" + Opcodes.L2I + ":4294967295->-1,", events());
  }

  @Test
  void aDoubleToIntConversionReportsTheTruncation() throws Exception {
    appfixture.ConversionHooks.events.setLength(0);
    Class<?> hostType = weave("truncate");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(3, (int) hostType.getMethod("truncate", double.class).invoke(instance, 3.99));
    assertEquals("truncate:" + Opcodes.D2I + ":3.99->3,", events());
  }

  @Test
  void anIntToByteConversionKeepsTheSourceWide() throws Exception {
    appfixture.ConversionHooks.events.setLength(0);
    Class<?> hostType = weave("toByte");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals((byte) -56, (byte) hostType.getMethod("toByte", int.class).invoke(instance, 200));
    assertTrue(
        events().contains("toByte:" + Opcodes.I2B + ":200->-56,"),
        "an int2byte reports the int source and the byte-wide result: " + events());
  }

  @Test
  void aMethodWithoutAConversionReportsNothing() throws Exception {
    appfixture.ConversionHooks.events.setLength(0);
    Class<?> hostType = weave("noConversion");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(3, (int) hostType.getMethod("noConversion", int.class).invoke(instance, 3));
    assertEquals("", events());
  }

  @Test
  void severalConversionsOfDifferentCategoriesDoNotShareASlot() throws Exception {
    // A class with an int->long and a double->int site in one method would fail verification if the
    // two sites shared a scratch slot; this method exercises both categories in sequence.
    byte[] original = classBytes(appfixture.ConversionHost.class);
    byte[] woven =
        ConversionWeaver.weave(
            original,
            Collections.singletonList(
                new ConversionWeaver.Plan(
                    null,
                    null,
                    appfixture.ConversionHooks.class.getName().replace('.', '/'),
                    "converted")));
    Class<?> hostType = load("appfixture.ConversionHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();
    appfixture.ConversionHooks.events.setLength(0);
    assertEquals(42L, (long) hostType.getMethod("widen", int.class).invoke(instance, 42));
    assertEquals(3, (int) hostType.getMethod("truncate", double.class).invoke(instance, 3.5));
    assertTrue(events().contains(Opcodes.I2L + ""), events());
    assertTrue(events().contains(Opcodes.D2I + ""), events());
  }

  @Test
  void aMethodNoPlanSelectsIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.ConversionHost.class);
    byte[] woven =
        ConversionWeaver.weave(
            original,
            Collections.singletonList(
                new ConversionWeaver.Plan(
                    "doesNotExist",
                    null,
                    appfixture.ConversionHooks.class.getName().replace('.', '/'),
                    "converted")));
    assertArrayEquals(original, woven, "no plan, no rewrite");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.ConversionHost.class);
    assertArrayEquals(original, ConversionWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, ConversionWeaver.weave(original, null));
  }
}
