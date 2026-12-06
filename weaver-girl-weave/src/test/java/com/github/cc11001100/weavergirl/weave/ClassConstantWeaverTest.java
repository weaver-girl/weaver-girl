package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/** Behavioural tests for class-constant reporting. */
class ClassConstantWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        ClassConstantWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = ClassConstantWeaverTest.class.getClassLoader();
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
        "appfixture.ClassConstantHost",
        ClassConstantWeaver.weave(
            classBytes(appfixture.ClassConstantHost.class),
            Collections.singletonList(
                new ClassConstantWeaver.Plan(
                    method,
                    null,
                    appfixture.ClassConstantHooks.class.getName().replace('.', '/'),
                    "constant"))));
  }

  @Test
  void anObjectClassLiteralIsReportedAndStillLoaded() throws Exception {
    appfixture.ClassConstantHooks.events.setLength(0);
    Class<?> hostType = weave("stringClass");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertSame(String.class, hostType.getMethod("stringClass").invoke(instance));
    assertEquals("stringClass:Ljava/lang/String;,", appfixture.ClassConstantHooks.events.toString());
  }

  @Test
  void anArrayClassLiteralKeepsItsDescriptor() throws Exception {
    appfixture.ClassConstantHooks.events.setLength(0);
    Class<?> hostType = weave("intArrayClass");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertSame(int[].class, hostType.getMethod("intArrayClass").invoke(instance));
    assertEquals("intArrayClass:[I,", appfixture.ClassConstantHooks.events.toString());
  }

  @Test
  void aStringLiteralIsNotAClassConstant() throws Exception {
    appfixture.ClassConstantHooks.events.setLength(0);
    Class<?> hostType = weave("text");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals("hello", hostType.getMethod("text").invoke(instance));
    assertEquals("", appfixture.ClassConstantHooks.events.toString());
  }

  @Test
  void aMethodWithNoClassConstantReportsNothing() throws Exception {
    appfixture.ClassConstantHooks.events.setLength(0);
    Class<?> hostType = weave("noConstant");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(4, (int) hostType.getMethod("noConstant", int.class).invoke(instance, 3));
    assertEquals("", appfixture.ClassConstantHooks.events.toString());
  }

  @Test
  void anUnplannedOrEmptyPlanLeavesTheClassAlone() throws IOException {
    byte[] original = classBytes(appfixture.ClassConstantHost.class);
    assertArrayEquals(original, ClassConstantWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, ClassConstantWeaver.weave(original, null));
    assertArrayEquals(
        original,
        ClassConstantWeaver.weave(
            original,
            Collections.singletonList(
                new ClassConstantWeaver.Plan(
                    "doesNotExist",
                    null,
                    appfixture.ClassConstantHooks.class.getName().replace('.', '/'),
                    "constant"))));
  }
}
