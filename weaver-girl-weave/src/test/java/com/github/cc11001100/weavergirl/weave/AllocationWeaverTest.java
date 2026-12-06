package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/** Behavioural tests for allocation reporting. */
class AllocationWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        AllocationWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = AllocationWeaverTest.class.getClassLoader();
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
        "appfixture.AllocationHost",
        AllocationWeaver.weave(
            classBytes(appfixture.AllocationHost.class),
            Collections.singletonList(
                new AllocationWeaver.Plan(
                    method,
                    null,
                    appfixture.AllocationHooks.class.getName().replace('.', '/'),
                    "allocated"))));
  }

  @Test
  void anObjectAllocationIsReportedWithItsType() throws Exception {
    appfixture.AllocationHooks.events.setLength(0);
    Class<?> hostType = weave("newInstance");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    Object result = hostType.getMethod("newInstance").invoke(instance);
    assertEquals("x", result.toString());
    assertTrue(
        appfixture.AllocationHooks.events.toString().contains("java.lang.StringBuilder:"),
        "the allocated type must be reported: " + appfixture.AllocationHooks.events);
  }

  @Test
  void anArrayAllocationIsReported() throws Exception {
    appfixture.AllocationHooks.events.setLength(0);
    Class<?> hostType = weave("newArray");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    int[] array = (int[]) hostType.getMethod("newArray", int.class).invoke(instance, 3);
    assertEquals(3, array.length, "the array must still be created and sized");
    assertTrue(
        appfixture.AllocationHooks.events.toString().contains("[I"),
        "an int array allocation must be reported: " + appfixture.AllocationHooks.events);
  }

  @Test
  void anAllocationDoesNotClobberALiveLocal() throws Exception {
    appfixture.AllocationHooks.events.setLength(0);
    Class<?> hostType = weave("markerSurvivesAllocation");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    int[] result =
        (int[]) hostType.getMethod("markerSurvivesAllocation", int.class).invoke(instance, 5);
    assertArrayEquals(new int[] {7, 5}, result, "the live local must keep its value");
    assertTrue(
        appfixture.AllocationHooks.events.toString().contains("[I"),
        "the allocation must still be reported: " + appfixture.AllocationHooks.events);
  }

  @Test
  void aConstructedObjectIsReportedWithItsIdentity() throws Exception {
    appfixture.AllocationHooks.events.setLength(0);
    appfixture.AllocationHooks.created.clear();
    Class<?> hostType = weaveWithConstruction("newInstance");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    Object result = hostType.getMethod("newInstance").invoke(instance);
    assertEquals("x", result.toString());
    assertEquals(1, appfixture.AllocationHooks.created.size());
    assertSame(
        result,
        appfixture.AllocationHooks.created.get(0),
        "the reported instance must be the one the caller received");
    assertTrue(
        appfixture.AllocationHooks.events.toString().contains("constructed:java.lang.StringBuilder,"),
        "the constructed instance must be reported: " + appfixture.AllocationHooks.events);
  }

  @Test
  void nestedAllocationsArePairedInConstructionOrder() throws Exception {
    appfixture.AllocationHooks.events.setLength(0);
    appfixture.AllocationHooks.created.clear();
    Class<?> hostType = weaveWithConstruction("nestedInstance");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    Object result = hostType.getMethod("nestedInstance").invoke(instance);
    assertEquals("x", result.toString());
    assertEquals(2, appfixture.AllocationHooks.created.size());
    assertTrue(
        appfixture.AllocationHooks.created.get(0) instanceof String,
        "the inner allocation completes first: " + appfixture.AllocationHooks.created);
    assertSame(
        result,
        appfixture.AllocationHooks.created.get(1),
        "the outer builder is the instance the caller received");
  }

  private static Class<?> weaveWithConstruction(String method) throws Exception {
    return load(
        "appfixture.AllocationHost",
        AllocationWeaver.weave(
            classBytes(appfixture.AllocationHost.class),
            Collections.singletonList(
                new AllocationWeaver.Plan(
                    method,
                    null,
                    appfixture.AllocationHooks.class.getName().replace('.', '/'),
                    "allocated",
                    "constructed"))));
  }

  @Test
  void aConstructedObjectAndAnArrayLengthShareTheScratchSlotWithoutClashing() throws Exception {
    appfixture.AllocationHooks.events.setLength(0);
    appfixture.AllocationHooks.created.clear();
    byte[] woven =
        AllocationWeaver.weave(
            classBytes(appfixture.AllocationSlotHost.class),
            Collections.singletonList(
                new AllocationWeaver.Plan(
                    "build",
                    null,
                    appfixture.AllocationHooks.class.getName().replace('.', '/'),
                    "allocated",
                    "constructed")));
    Class<?> hostType = load("appfixture.AllocationSlotHost", woven);
    Object instance = hostType.getDeclaredConstructor().newInstance();

    Object result = hostType.getMethod("build", int.class).invoke(instance, 3);
    assertEquals("", result.toString(), "the constructed object must be returned intact");
    assertTrue(
        appfixture.AllocationHooks.events.toString().contains("[I"),
        "the array allocation must still be reported: " + appfixture.AllocationHooks.events);
  }

  @Test
  void aMethodNoPlanSelectsIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.AllocationHost.class);
    byte[] woven =
        AllocationWeaver.weave(
            original,
            Collections.singletonList(
                new AllocationWeaver.Plan(
                    "doesNotExist",
                    null,
                    appfixture.AllocationHooks.class.getName().replace('.', '/'),
                    "allocated")));
    assertArrayEquals(original, woven, "no plan, no rewrite");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.AllocationHost.class);
    assertArrayEquals(original, AllocationWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, AllocationWeaver.weave(original, null));
  }
}
