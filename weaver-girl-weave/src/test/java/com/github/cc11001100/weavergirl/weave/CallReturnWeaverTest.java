package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/** Behavioural tests for call-site return-value capture. */
class CallReturnWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        CallReturnWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = CallReturnWeaverTest.class.getClassLoader();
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

  private static Class<?> weave(String method, String owner, String name, String desc)
      throws Exception {
    return load(
        "appfixture.CallReturnHost",
        CallReturnWeaver.weave(
            classBytes(appfixture.CallReturnHost.class),
            Collections.singletonList(new CallReturnWeaver.Target(method, null)),
            Collections.singletonList(
                new CallReturnWeaver.Plan(
                    owner,
                    name,
                    desc,
                    appfixture.CallReturnHooks.class.getName().replace('.', '/'),
                    "returned"))));
  }

  private static Class<?> weaveWithThrowHook(String method, String owner, String name,
      String desc) throws Exception {
    return load(
        "appfixture.CallReturnHost",
        CallReturnWeaver.weave(
            classBytes(appfixture.CallReturnHost.class),
            Collections.singletonList(new CallReturnWeaver.Target(method, null)),
            Collections.singletonList(
                new CallReturnWeaver.Plan(
                    owner,
                    name,
                    desc,
                    appfixture.CallReturnHooks.class.getName().replace('.', '/'),
                    "returned",
                    "thrown"))));
  }

  @Test
  void aThrowOutOfTheCalleeIsReportedAndRethrownUnchanged() throws Exception {
    appfixture.CallReturnHooks.events.setLength(0);
    Class<?> hostType =
        weaveWithThrowHook(
            "parseIntThatThrows", "java/lang/Integer", "parseInt", "(Ljava/lang/String;)I");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    java.lang.reflect.InvocationTargetException propagated = null;
    try {
      hostType.getMethod("parseIntThatThrows", String.class).invoke(instance, "not-a-number");
    } catch (java.lang.reflect.InvocationTargetException e) {
      propagated = e;
    }
    assertNotNull(propagated, "the throwing call must still throw");
    assertTrue(
        propagated.getCause() instanceof NumberFormatException,
        "the rethrown throwable must be the original one: " + propagated.getCause());
    assertTrue(
        appfixture.CallReturnHooks.events.toString().contains("java.lang.Integer.parseInt!"),
        "the throw out of the callee must be reported at the caller: "
            + appfixture.CallReturnHooks.events);
  }

  @Test
  void aTryAroundOneCallDoesNotSuppressReportingOfAnotherOutsideIt() throws Exception {
    appfixture.CallReturnHooks.events.setLength(0);
    Class<?> hostType =
        weaveWithThrowHook(
            "halfGuarded", "java/lang/Integer", "parseInt", "(Ljava/lang/String;)I");
    Object instance = hostType.getDeclaredConstructor().newInstance();
    java.lang.reflect.Method half =
        hostType.getMethod("halfGuarded", String.class, String.class);

    // The first call is inside the caller's try: its throw is the caller's to handle.
    try {
      half.invoke(instance, "bad", "7");
    } catch (java.lang.reflect.InvocationTargetException e) {
      // parseInt("7") succeeded, so this cannot throw; kept for the failure message.
      throw new AssertionError("halfGuarded must not throw here: " + e.getCause());
    }
    // The first call thrown away inside the caller's try leaves no throw report; the successful
    // second call reports its RETURN, which is expected.
    assertFalse(
        appfixture.CallReturnHooks.events.toString().contains("java.lang.Integer.parseInt!"),
        "a throw the caller's own try handles is not reported: "
            + appfixture.CallReturnHooks.events);

    // Now make the SECOND call (outside the caller's try) throw.
    appfixture.CallReturnHooks.events.setLength(0);
    try {
      half.invoke(instance, "bad", "also-bad");
    } catch (java.lang.reflect.InvocationTargetException expected) {
      assertTrue(
          expected.getCause() instanceof NumberFormatException,
          "the second call's throw must still propagate: " + expected.getCause());
    }
    assertTrue(
        appfixture.CallReturnHooks.events.toString().contains("java.lang.Integer.parseInt!"),
        "the call outside the caller's try must still report its throw: "
            + appfixture.CallReturnHooks.events);
  }

  @Test
  void aThrowTheCallerHandlesItselfLeavesTheCallersOwnCatchIntact() throws Exception {
    appfixture.CallReturnHooks.events.setLength(0);
    Class<?> hostType =
        weaveWithThrowHook(
            "catchTheThrow", "java/lang/Integer", "parseInt", "(Ljava/lang/String;)I");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(
        "caught",
        hostType.getMethod("catchTheThrow", String.class).invoke(instance, "not-a-number"));
    // The caller's own handler must still run: rewriting its exception table to observe the
    // throw would make its catch dead code. The reported boundary is the throw that ESCAPES.
    assertEquals(
        "",
        appfixture.CallReturnHooks.events.toString(),
        "a throw the caller handles is not reported as an escaped throw: "
            + appfixture.CallReturnHooks.events);
  }

  @Test
  void aReferenceReturnIsReportedAndStillReturned() throws Exception {
    appfixture.CallReturnHooks.events.setLength(0);
    Class<?> hostType =
        weave("substring", "java/lang/String", "substring", "(I)Ljava/lang/String;");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(
        "ello", hostType.getMethod("substring", String.class).invoke(instance, "hello"));
    assertTrue(
        appfixture.CallReturnHooks.events.toString().contains("java.lang.String.substring->ello;"),
        "the value a JDK call returned must be visible at the caller: "
            + appfixture.CallReturnHooks.events);
  }

  @Test
  void primitiveReturnsAreBoxed() throws Exception {
    appfixture.CallReturnHooks.events.setLength(0);
    Class<?> hostType = weave("parseInt", "java/lang/Integer", "parseInt", "(Ljava/lang/String;)I");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(42, (int) hostType.getMethod("parseInt", String.class).invoke(instance, "42"));
    assertTrue(
        appfixture.CallReturnHooks.events.toString().contains("java.lang.Integer.parseInt->42;"),
        "a primitive return is boxed for the report: " + appfixture.CallReturnHooks.events);

    appfixture.CallReturnHooks.events.setLength(0);
    Class<?> maxHost = weave("max", "java/lang/Math", "max", "(JJ)J");
    Object maxInstance = maxHost.getDeclaredConstructor().newInstance();
    assertEquals(
        9L,
        (long) maxHost.getMethod("max", long.class, long.class).invoke(maxInstance, 5L, 9L));
    assertTrue(
        appfixture.CallReturnHooks.events.toString().contains("java.lang.Math.max->9;"),
        "a category-2 return is boxed and reloaded: " + appfixture.CallReturnHooks.events);
  }

  @Test
  void aVoidCallIsReportedWithNullAndTheCallStillRuns() throws Exception {
    appfixture.CallReturnHooks.events.setLength(0);
    Class<?> hostType =
        weave(
            "copy",
            "java/lang/System",
            "arraycopy",
            "(Ljava/lang/Object;ILjava/lang/Object;II)V");
    Object instance = hostType.getDeclaredConstructor().newInstance();
    Object[] source = {"a", "b"};
    Object[] target = new Object[2];

    hostType
        .getMethod("copy", Object[].class, Object[].class)
        .invoke(instance, source, target);
    assertEquals("a", target[0], "the void call must still execute");
    assertEquals("b", target[1]);
    assertTrue(
        appfixture.CallReturnHooks.events.toString().contains("java.lang.System.arraycopy->null;"),
        "a void call reports null: " + appfixture.CallReturnHooks.events);
  }

  @Test
  void aCalleeNoPlanSelectsIsNotReported() throws Exception {
    appfixture.CallReturnHooks.events.setLength(0);
    Class<?> hostType = weave("untouched", "java/lang/Math", "max", "(JJ)J");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(3, (int) hostType.getMethod("untouched", String.class).invoke(instance, "abc"));
    assertEquals("", appfixture.CallReturnHooks.events.toString());
  }

  @Test
  void aMethodNoPlanSelectsIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.CallReturnHost.class);
    byte[] woven =
        CallReturnWeaver.weave(
            original,
            Collections.singletonList(new CallReturnWeaver.Target("doesNotExist", null)),
            Collections.singletonList(
                new CallReturnWeaver.Plan(
                    "java/lang/Math",
                    "max",
                    "(JJ)J",
                    appfixture.CallReturnHooks.class.getName().replace('.', '/'),
                    "returned")));
    assertArrayEquals(original, woven, "no plan, no rewrite");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.CallReturnHost.class);
    assertArrayEquals(
        original,
        CallReturnWeaver.weave(
            original, Collections.<CallReturnWeaver.Target>emptyList(), Collections.emptyList()));
    assertArrayEquals(original, CallReturnWeaver.weave(original, null, null));
  }
}
