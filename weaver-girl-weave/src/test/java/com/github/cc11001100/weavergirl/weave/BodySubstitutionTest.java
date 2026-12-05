package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/**
 * Behavioural tests for whole-method body replacement.
 *
 * <p>Each test loads a class whose body was replaced and calls the method, so a defect shows as a
 * verify error or a value the substitution did not produce.
 */
class BodySubstitutionTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        BodySubstitutionTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = BodySubstitutionTest.class.getClassLoader();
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
  void aMethodCanBeReplacedWithAConstant() throws Exception {
    byte[] original = classBytes(appfixture.SubstitutionHost.class);
    byte[] woven =
        BodySubstitution.substitute(
            original, java.util.Collections.singletonList(
                BodySubstitution.returning("describe", "fixed")));
    Class<?> hostType = load("appfixture.SubstitutionHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals("fixed", hostType.getMethod("describe").invoke(instance));
    // A method no plan selects keeps its own body.
    assertEquals(7, hostType.getMethod("number").invoke(instance));
  }

  @Test
  void aGetterCanBeReplacedWithAFieldRead() throws Exception {
    byte[] original = classBytes(appfixture.SubstitutionHost.class);
    byte[] woven =
        BodySubstitution.substitute(
            original, java.util.Collections.singletonList(
                BodySubstitution.readingField("get", "value")));
    Class<?> hostType = load("appfixture.SubstitutionHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals("original", hostType.getMethod("get").invoke(instance), "reads the real field");
  }

  @Test
  void aSetterCanBeReplacedWithAFieldWrite() throws Exception {
    byte[] original = classBytes(appfixture.SubstitutionHost.class);
    byte[] woven =
        BodySubstitution.substitute(
            original, java.util.Collections.singletonList(
                BodySubstitution.writingField("set", "value")));
    Class<?> hostType = load("appfixture.SubstitutionHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();

    hostType.getMethod("set", String.class).invoke(instance, "replaced");
    assertEquals("replaced", hostType.getField("value").get(instance), "the store reached the field");
  }

  @Test
  void aNoOpOrDefaultBodyIsApplied() throws Exception {
    byte[] original = classBytes(appfixture.SubstitutionHost.class);
    byte[] woven =
        BodySubstitution.substitute(
            original,
            Arrays.asList(
                BodySubstitution.noOp("describe"),
                BodySubstitution.returningDefault("number")));
    Class<?> hostType = load("appfixture.SubstitutionHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertNull(hostType.getMethod("describe").invoke(instance), "no-op returns the type default");
    assertEquals(0, hostType.getMethod("number").invoke(instance));
  }

  @Test
  void aPlanThatSelectsNothingChangesNothing() throws Exception {
    byte[] original = classBytes(appfixture.SubstitutionHost.class);
    byte[] woven =
        BodySubstitution.substitute(
            original, Collections.singletonList(BodySubstitution.returning("nope", "x")));
    assertArrayEquals(original, woven);
  }
}
