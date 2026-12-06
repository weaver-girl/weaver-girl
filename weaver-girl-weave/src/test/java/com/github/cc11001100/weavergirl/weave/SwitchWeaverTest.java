package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/** Behavioural tests for switch-key reporting. */
class SwitchWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        SwitchWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = SwitchWeaverTest.class.getClassLoader();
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
        "appfixture.SwitchHost",
        SwitchWeaver.weave(
            classBytes(appfixture.SwitchHost.class),
            Collections.singletonList(
                new SwitchWeaver.Plan(
                    method,
                    null,
                    appfixture.SwitchHooks.class.getName().replace('.', '/'),
                    "chosen"))));
  }

  @Test
  void aTableSwitchReportsItsKeyAndStillDispatches() throws Exception {
    appfixture.SwitchHooks.events.setLength(0);
    Class<?> hostType = weave("table");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(20, (int) hostType.getMethod("table", int.class).invoke(instance, 2));
    assertTrue(
        appfixture.SwitchHooks.events.toString().contains("table#0=2,"),
        "a tableswitch key must be reported: " + appfixture.SwitchHooks.events);

    appfixture.SwitchHooks.events.setLength(0);
    assertEquals(0, (int) hostType.getMethod("table", int.class).invoke(instance, 9));
    assertTrue(
        appfixture.SwitchHooks.events.toString().contains("table#0=9,"),
        "the default path reports the same key: " + appfixture.SwitchHooks.events);
  }

  @Test
  void aLookupSwitchReportsItsKey() throws Exception {
    appfixture.SwitchHooks.events.setLength(0);
    Class<?> hostType = weave("lookup");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(2, (int) hostType.getMethod("lookup", int.class).invoke(instance, 200));
    assertTrue(
        appfixture.SwitchHooks.events.toString().contains("lookup#0=200,"),
        "a lookupswitch key must be reported: " + appfixture.SwitchHooks.events);
  }

  @Test
  void aSwitchDoesNotClobberALiveLocal() throws Exception {
    appfixture.SwitchHooks.events.setLength(0);
    Class<?> hostType = weave("markerSurvivesSwitch");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(8, (int) hostType.getMethod("markerSurvivesSwitch", int.class).invoke(instance, 1));
    assertTrue(
        appfixture.SwitchHooks.events.toString().contains("markerSurvivesSwitch#0=1,"),
        "the switch key must still be reported: " + appfixture.SwitchHooks.events);
  }

  @Test
  void theArmThatRanIsReportedAfterTheDispatch() throws Exception {
    appfixture.SwitchHooks.events.setLength(0);
    Class<?> hostType = weaveWithArms("table");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(20, (int) hostType.getMethod("table", int.class).invoke(instance, 2));
    assertTrue(
        appfixture.SwitchHooks.events.toString().contains("table#0->1,"),
        "the second case's arm index must be reported: " + appfixture.SwitchHooks.events);

    appfixture.SwitchHooks.events.setLength(0);
    assertEquals(0, (int) hostType.getMethod("table", int.class).invoke(instance, 9));
    assertTrue(
        appfixture.SwitchHooks.events.toString().contains("table#0->-1,"),
        "the default arm is -1: " + appfixture.SwitchHooks.events);
  }

  @Test
  void aLookupSwitchReportsTheArmPosition() throws Exception {
    appfixture.SwitchHooks.events.setLength(0);
    Class<?> hostType = weaveWithArms("lookup");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(2, (int) hostType.getMethod("lookup", int.class).invoke(instance, 200));
    assertTrue(
        appfixture.SwitchHooks.events.toString().contains("lookup#0->1,"),
        "the matched arm's table position must be reported: " + appfixture.SwitchHooks.events);
  }

  private static Class<?> weaveWithArms(String method) throws Exception {
    return load(
        "appfixture.SwitchHost",
        SwitchWeaver.weave(
            classBytes(appfixture.SwitchHost.class),
            Collections.singletonList(
                new SwitchWeaver.Plan(
                    method,
                    null,
                    appfixture.SwitchHooks.class.getName().replace('.', '/'),
                    "chosen",
                    "arm"))));
  }

  @Test
  void aMethodWithNoSwitchReportsNothing() throws Exception {
    appfixture.SwitchHooks.events.setLength(0);
    Class<?> hostType = weave("noSwitch");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(4, (int) hostType.getMethod("noSwitch", int.class).invoke(instance, 3));
    assertEquals("", appfixture.SwitchHooks.events.toString());
  }

  @Test
  void aMethodNoPlanSelectsIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.SwitchHost.class);
    byte[] woven =
        SwitchWeaver.weave(
            original,
            Collections.singletonList(
                new SwitchWeaver.Plan(
                    "doesNotExist",
                    null,
                    appfixture.SwitchHooks.class.getName().replace('.', '/'),
                    "chosen")));
    assertArrayEquals(original, woven, "no plan, no rewrite");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.SwitchHost.class);
    assertArrayEquals(original, SwitchWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, SwitchWeaver.weave(original, null));
  }
}
