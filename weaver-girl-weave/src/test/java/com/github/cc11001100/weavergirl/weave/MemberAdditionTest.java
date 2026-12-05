package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/**
 * Behavioural tests for adding fields and methods to a class as it is defined.
 *
 * <p>Each test loads the rewritten class, then reads the field or calls the method, so a defect
 * shows as a missing member, a wrong constant, or a verify error.
 */
class MemberAdditionTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        MemberAdditionTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = MemberAdditionTest.class.getClassLoader();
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
  void aFieldCanBeAddedToAClassThatDoesNotDeclareIt() throws Exception {
    byte[] original = classBytes(appfixture.SubstitutionHost.class);
    byte[] woven =
        MemberAddition.add(
            original,
            Collections.singletonList(
                new MemberAddition.FieldPlan("added", String.class, true, "initial")),
            null);
    Class<?> hostType = load("appfixture.SubstitutionHost", woven);

    // A static field is the shape ConstantValue initialises; that is what the engine supports.
    assertEquals(
        "initial", hostType.getField("added").get(null), "the added static field must carry its value");
  }

  @Test
  void aFieldTheClassAlreadyDeclaresIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.SubstitutionHost.class);
    byte[] woven =
        MemberAddition.add(
            original,
            Collections.singletonList(
                new MemberAddition.FieldPlan("value", String.class, false, "ignored")),
            null);
    assertArrayEquals(original, woven, "an existing field must not be redefined");

    Class<?> hostType = load("appfixture.SubstitutionHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();
    assertEquals("original", hostType.getField("value").get(instance));
  }

  @Test
  void aStaticConstantMethodCanBeAdded() throws Exception {
    byte[] original = classBytes(appfixture.SubstitutionHost.class);
    byte[] woven =
        MemberAddition.add(
            original,
            null,
            Collections.singletonList(
                new MemberAddition.MethodPlan("answer", int.class, null, true, 42)));
    Class<?> hostType = load("appfixture.SubstitutionHost", woven);

    assertEquals(42, hostType.getMethod("answer").invoke(null), "the added method must return 42");
    // The class's own methods are untouched.
    assertEquals(7, hostType.getMethod("number").invoke(
        hostType.getDeclaredConstructor().newInstance()));
  }

  @Test
  void anInstanceMethodWithParametersCanBeAdded() throws Exception {
    byte[] original = classBytes(appfixture.SubstitutionHost.class);
    byte[] woven =
        MemberAddition.add(
            original,
            null,
            Collections.singletonList(
                new MemberAddition.MethodPlan("echo", String.class, new Class<?>[] {String.class},
                    false, "constant")));
    Class<?> hostType = load("appfixture.SubstitutionHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals("constant", hostType.getMethod("echo", String.class).invoke(instance, "in"));
  }

  @Test
  void anEmptyAdditionChangesNothing() throws IOException {
    byte[] original = classBytes(appfixture.SubstitutionHost.class);
    assertArrayEquals(original, MemberAddition.add(original, null, null));
    assertArrayEquals(
        original, MemberAddition.add(original, Collections.emptyList(), Collections.emptyList()));
  }
}
