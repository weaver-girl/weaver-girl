package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/** Behavioural tests for string-constant rewriting. */
class ConstantWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in = ConstantWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = ConstantWeaverTest.class.getClassLoader();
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

  @Test
  void aStringLiteralIsRoutedThroughTheHook() throws Exception {
    byte[] original = classBytes(appfixture.ConstantHost.class);
    byte[] woven =
        ConstantWeaver.weave(
            original,
            Collections.singletonList(
                new ConstantWeaver.Plan(
                    "secret",
                    null,
                    appfixture.ConstantHooks.class.getName().replace('.', '/'),
                    "rewrite")));
    Class<?> hostType = load("appfixture.ConstantHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(
        "password=***",
        hostType.getMethod("secret").invoke(instance),
        "the literal after '=' must be masked by the hook");
  }

  @Test
  void aNonStringConstantIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.ConstantHost.class);
    byte[] woven =
        ConstantWeaver.weave(
            original,
            Collections.singletonList(
                new ConstantWeaver.Plan(
                    "number",
                    null,
                    appfixture.ConstantHooks.class.getName().replace('.', '/'),
                    "rewrite")));
    Class<?> hostType = load("appfixture.ConstantHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(42, (int) hostType.getMethod("number").invoke(instance), "an int literal is not a string");
  }

  @Test
  void aMethodNoPlanSelectsIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.ConstantHost.class);
    byte[] woven =
        ConstantWeaver.weave(
            original,
            Collections.singletonList(
                new ConstantWeaver.Plan(
                    "doesNotExist",
                    null,
                    appfixture.ConstantHooks.class.getName().replace('.', '/'),
                    "rewrite")));
    assertArrayEquals(original, woven, "no plan, no rewrite");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.ConstantHost.class);
    assertArrayEquals(original, ConstantWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, ConstantWeaver.weave(original, null));
  }
}
