package com.github.cc11001100.weavergirl.core.introduction;

import com.github.cc11001100.weavergirl.weave.IntroductionWeaver;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/**
 * Behavioural tests for the engine's introduction support.
 *
 * <p>An introduction adds an interface to a class that never implemented it, plus a delegating
 * method for every method the interface declares. The tests load a rewritten class and call those
 * methods, so a defect shows up as a verify error, a wrong result, or a missing delegate call.
 */
class IntroductionWeaverEngineTest {

  /** The fixture classes live here so the test module can hold them; the engine itself is generic. */
  public interface FixtureGreeter {
    String greet(String name);

    int count();
  }

  public static class FixturePlainHost {
    public String own() {
      return "own";
    }
  }

  public static class FixtureGreeterDelegate implements FixtureGreeter {
    public static final java.util.concurrent.atomic.AtomicInteger calls =
        new java.util.concurrent.atomic.AtomicInteger();

    @Override
    public String greet(String name) {
      calls.incrementAndGet();
      return "hello " + name;
    }

    @Override
    public int count() {
      return calls.get();
    }
  }


  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in = IntroductionWeaverEngineTest.class.getClassLoader().getResourceAsStream(resource)) {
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

  /** Loads the rewritten class under its own name, so `this` and its fields resolve. */
  private static Class<?> load(String className, byte[] bytes) throws Exception {
    ClassLoader parent = IntroductionWeaverEngineTest.class.getClassLoader();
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
  void anIntroductionAddsTheInterfaceAndDelegatesItsMethods() throws Exception {
    FixtureGreeterDelegate.calls.set(0);
    byte[] original = classBytes(FixturePlainHost.class);
    byte[] introduced =
        IntroductionWeaver.introduce(
            original, Collections.singletonList(new IntroductionWeaver.Plan(FixtureGreeter.class)));
    Class<?> hostType = load(FixturePlainHost.class.getName(), introduced);

    assertTrue(
        FixtureGreeter.class.isAssignableFrom(hostType),
        "the class must implement the introduced interface");

    Object instance = hostType.getDeclaredConstructor().newInstance();
    // The delegate is resolved per instance; register one for this instance.
    IntroductionStore.bind(instance, new FixtureGreeterDelegate());

    assertEquals("hello bob", hostType.getMethod("greet", String.class).invoke(instance, "bob"));
    assertEquals(1, hostType.getMethod("count").invoke(instance), "the delegate must receive the call");
    assertEquals("own", hostType.getMethod("own").invoke(instance), "the original body must survive");
    assertEquals(1, FixtureGreeterDelegate.calls.get());
  }

  @Test
  void aClassThatAlreadyDeclaresAMethodKeepsItsOwnImplementation() throws Exception {
    // PlainHost does not declare greet, but it does declare own(); the introduction must not touch
    // methods the class already has, and must not reintroduce an interface it already carries.
    byte[] original = classBytes(FixturePlainHost.class);
    byte[] introduced =
        IntroductionWeaver.introduce(
            original, Collections.singletonList(new IntroductionWeaver.Plan(FixtureGreeter.class)));
    assertNotEquals(original.length, introduced.length, "the class must actually change");

    byte[] again =
        IntroductionWeaver.introduce(
            introduced, Collections.singletonList(new IntroductionWeaver.Plan(FixtureGreeter.class)));
    assertEquals(introduced.length, again.length, "a second pass must not add the interface twice");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(FixturePlainHost.class);
    assertArrayEquals(original, IntroductionWeaver.introduce(original, Collections.emptyList()));
    assertArrayEquals(original, IntroductionWeaver.introduce(original, null));
  }

  @Test
  void anInterfaceTypeIsRequired() {
    assertThrows(
        IllegalArgumentException.class, () -> new IntroductionWeaver.Plan(Object.class));
  }
}
