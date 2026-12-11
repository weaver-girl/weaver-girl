package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/**
 * Behavioural tests for instruction-level field access routing.
 *
 * <p>A method body that reads or writes a field directly cannot be observed by method advice; the
 * instruction itself has to be rewritten. These tests load such a class and call it, so a defect
 * shows as a verify error, a missing hook event, or a value that did not take effect.
 */
class FieldAccessWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        FieldAccessWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = FieldAccessWeaverTest.class.getClassLoader();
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

  private static Class<?> weaveHost() throws Exception {
    byte[] original = classBytes(appfixture.FieldHost.class);
    byte[] woven =
        FieldAccessWeaver.weave(
            original,
            Collections.singletonList(
                new FieldAccessWeaver.Plan(
                    appfixture.FieldHost.class,
                    "value",
                    appfixture.FieldHooks.class.getName().replace('.', '/'),
                    "readHook",
                    "writeHook")));
    return load("appfixture.FieldHost", woven);
  }

  @Test
  void aDirectFieldReadIsRoutedThroughTheHook() throws Exception {
    appfixture.FieldHooks.events.setLength(0);
    appfixture.FieldHooks.doubleOnWrite = false;
    Class<?> hostType = weaveHost();
    Object instance = hostType.getDeclaredConstructor().newInstance();

    // The hook answers 1 for every read, so both accessors see it regardless of what is stored.
    assertEquals(1, hostType.getMethod("read").invoke(instance));
    assertEquals(2, hostType.getMethod("plusOne").invoke(instance), "value + 1 from the hook");
    assertEquals(
        "r:appfixture/FieldHost.value;r:appfixture/FieldHost.value;",
        appfixture.FieldHooks.events.toString(),
        "each read must be observed with the field's identity");
  }

  @Test
  void aDirectFieldWriteIsRoutedAndTheHookCanReplaceTheValue() throws Exception {
    appfixture.FieldHooks.events.setLength(0);
    appfixture.FieldHooks.doubleOnWrite = true;
    Class<?> hostType = weaveHost();
    Object instance = hostType.getDeclaredConstructor().newInstance();

    hostType.getMethod("write", int.class).invoke(instance, 21);
    assertEquals(
        "w:appfixture/FieldHost.value;",
        appfixture.FieldHooks.events.toString(),
        "the write must be observed with the field's identity");
    // The hook doubled the value before it reached the store.
    assertEquals(42, hostType.getField("value").get(instance), "the hook's value must be stored");
    appfixture.FieldHooks.doubleOnWrite = false;
  }

  @Test
  void aStaticFieldReadIsRoutedAndTheHookCanReplaceTheValue() throws Exception {
    appfixture.FieldHooks.events.setLength(0);
    appfixture.FieldHooks.doubleOnWrite = false;
    byte[] woven =
        FieldAccessWeaver.weave(
            classBytes(appfixture.StaticFieldHost.class),
            Collections.singletonList(
                new FieldAccessWeaver.Plan(
                    appfixture.StaticFieldHost.class,
                    "counter",
                    appfixture.FieldHooks.class.getName().replace('.', '/'),
                    "readHook",
                    "writeHook")));
    Class<?> hostType = load("appfixture.StaticFieldHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();
    // The woven class is its own definition: its static field is not the one on the parent loader.
    java.lang.reflect.Field counter = hostType.getDeclaredField("counter");
    counter.setInt(null, 5);

    // readHook answers 1 regardless of what is stored; the field itself is untouched.
    assertEquals(1, hostType.getMethod("readStatic").invoke(instance));
    assertEquals(2, hostType.getMethod("bumpStatic").invoke(instance), "hook value + 1");
    assertEquals(5, counter.getInt(null), "a read hook must not write the field");
  }

  @Test
  void aStaticFieldWriteIsRoutedAndTheHookCanReplaceTheValue() throws Exception {
    appfixture.FieldHooks.events.setLength(0);
    appfixture.FieldHooks.doubleOnWrite = true;
    byte[] woven =
        FieldAccessWeaver.weave(
            classBytes(appfixture.StaticFieldHost.class),
            Collections.singletonList(
                new FieldAccessWeaver.Plan(
                    appfixture.StaticFieldHost.class,
                    "counter",
                    appfixture.FieldHooks.class.getName().replace('.', '/'),
                    "readHook",
                    "writeHook")));
    Class<?> hostType = load("appfixture.StaticFieldHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();

    hostType.getMethod("writeStatic", int.class).invoke(instance, 21);
    assertEquals(
        42,
        hostType.getDeclaredField("counter").getInt(null),
        "the hook's value must be stored");
    appfixture.FieldHooks.doubleOnWrite = false;
  }

  @Test
  void anObservedFieldReadIsReportedWithoutChangingTheValue() throws Exception {
    appfixture.FieldHooks.events.setLength(0);
    String holder = appfixture.FieldHooks.class.getName().replace('.', '/');
    byte[] woven =
        FieldAccessWeaver.weave(
            classBytes(appfixture.FieldHost.class),
            Collections.singletonList(
                new FieldAccessWeaver.Plan(
                    appfixture.FieldHost.class.getName().replace('.', '/'),
                    "value",
                    holder,
                    null,
                    null,
                    "observe")));
    Class<?> hostType = load("appfixture.FieldHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();
    java.lang.reflect.Field value = hostType.getDeclaredField("value");
    value.setInt(instance, 5);

    // The observation runs, the real value is untouched (not the hook's answer).
    assertEquals(5, hostType.getMethod("read").invoke(instance), "a read reports but does not replace");
    String events = appfixture.FieldHooks.events.toString();
    assertTrue(events.contains("o:" + org.objectweb.asm.Opcodes.GETFIELD + ":"), events);
    assertTrue(events.contains("=5;"), "the observed value must be the real value: " + events);
  }

  @Test
  void anObservedFieldWriteSeesTheValueThatIsStored() throws Exception {
    appfixture.FieldHooks.events.setLength(0);
    String holder = appfixture.FieldHooks.class.getName().replace('.', '/');
    byte[] woven =
        FieldAccessWeaver.weave(
            classBytes(appfixture.FieldHost.class),
            Collections.singletonList(
                new FieldAccessWeaver.Plan(
                    appfixture.FieldHost.class.getName().replace('.', '/'),
                    "value",
                    holder,
                    null,
                    null,
                    "observe")));
    Class<?> hostType = load("appfixture.FieldHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();

    hostType.getMethod("write", int.class).invoke(instance, 17);
    assertEquals(
        17, hostType.getField("value").get(instance), "the write must still store the value");
    String events = appfixture.FieldHooks.events.toString();
    assertTrue(events.contains("o:" + org.objectweb.asm.Opcodes.PUTFIELD + ":"), events);
    assertTrue(events.contains("value=17;"), "the observed write reports the stored value: " + events);
  }

  @Test
  void anUnrelatedFieldIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.FieldHost.class);
    byte[] woven =
        FieldAccessWeaver.weave(
            original,
            Collections.singletonList(
                new FieldAccessWeaver.Plan(
                    appfixture.FieldHost.class,
                    "doesNotExist",
                    appfixture.FieldHooks.class.getName().replace('.', '/'),
                    "readHook",
                    "writeHook")));
    assertArrayEquals(original, woven, "a plan that selects no field must change nothing");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.FieldHost.class);
    assertArrayEquals(original, FieldAccessWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, FieldAccessWeaver.weave(original, null));
  }
}
