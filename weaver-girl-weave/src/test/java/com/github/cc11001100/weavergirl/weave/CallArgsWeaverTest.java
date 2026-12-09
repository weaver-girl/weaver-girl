package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/** Behavioural tests for call-site argument capture. */
class CallArgsWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        CallArgsWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = CallArgsWeaverTest.class.getClassLoader();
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
        "appfixture.CallArgsHost",
        CallArgsWeaver.weave(
            classBytes(appfixture.CallArgsHost.class),
            Collections.singletonList(new CallArgsWeaver.Target(method, null)),
            Collections.singletonList(
                new CallArgsWeaver.Plan(
                    owner,
                    name,
                    desc,
                    appfixture.CallArgsHooks.class.getName().replace('.', '/'),
                    "call"))));
  }

  @Test
  void aStaticJdkCallReportsItsArgumentAndStillReturnsTheResult() throws Exception {
    appfixture.CallArgsHooks.events.setLength(0);
    Class<?> hostType = weave("parse", "java/lang/Integer", "parseInt", "(Ljava/lang/String;)I");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(42, (int) hostType.getMethod("parse", String.class).invoke(instance, "42"));
    assertTrue(
        appfixture.CallArgsHooks.events.toString().contains("java.lang.Integer.parseInt(42,);"),
        "the argument of a JDK call must be visible without weaving the JDK: "
            + appfixture.CallArgsHooks.events);
  }

  @Test
  void anInstanceJdkCallIsReportedWithItsReceiverRestored() throws Exception {
    appfixture.CallArgsHooks.events.setLength(0);
    Class<?> hostType = weave("length", "java/lang/String", "length", "()I");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(4, (int) hostType.getMethod("length", String.class).invoke(instance, "abcd"));
    assertTrue(
        appfixture.CallArgsHooks.events.toString().contains("java.lang.String.length();"),
        "an instance call reports no arguments but must still invoke on the receiver: "
            + appfixture.CallArgsHooks.events);
  }

  @Test
  void widePrimitiveArgumentsAreBoxedAndRestored() throws Exception {
    appfixture.CallArgsHooks.events.setLength(0);
    Class<?> hostType = weave("max", "java/lang/Math", "max", "(JJ)J");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(
        9L, (long) hostType.getMethod("max", long.class, long.class).invoke(instance, 5L, 9L));
    assertTrue(
        appfixture.CallArgsHooks.events.toString().contains("java.lang.Math.max(5,9,);"),
        "category-2 arguments are boxed for the report and reloaded for the call: "
            + appfixture.CallArgsHooks.events);
  }

  @Test
  void aConstructorCallReportsItsArgumentsWhenThePlanNamesInit() throws Exception {
    appfixture.CallArgsHooks.events.setLength(0);
    Class<?> hostType =
        weave(
            "construct",
            "java/lang/StringBuilder",
            "<init>",
            "(Ljava/lang/String;)V");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    Object result = hostType.getMethod("construct", String.class).invoke(instance, "hello");
    assertEquals("hello", result.toString(), "the constructor must still run with its arguments");
    assertTrue(
        appfixture.CallArgsHooks.events.toString()
            .contains("java.lang.StringBuilder.<init>(hello,);"),
        "a JDK constructor's arguments must be visible without weaving the JDK: "
            + appfixture.CallArgsHooks.events);
  }

  @Test
  void anInvokedynamicSiteReportsItsDynamicArguments() throws Exception {
    appfixture.CallArgsHooks.events.setLength(0);
    Class<?> hostType =
        weave(
            "lambdaSite",
            "java/lang/invoke/LambdaMetafactory",
            "get",
            "(Ljava/lang/String;)Ljava/util/function/Supplier;");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    java.util.function.Supplier<?> supplier =
        (java.util.function.Supplier<?>) hostType.getMethod("lambdaSite", String.class)
            .invoke(instance, "hello");
    assertEquals("hello", supplier.get(), "the captured value must survive the report");
    assertTrue(
        appfixture.CallArgsHooks.events.toString()
            .contains("java.lang.invoke.LambdaMetafactory.get(hello,);"),
        "an invokedynamic site's dynamic argument must be reported: "
            + appfixture.CallArgsHooks.events);
  }

  @Test
  void aWildcardPlanDoesNotStartReportingEveryAllocation() throws Exception {
    appfixture.CallArgsHooks.events.setLength(0);
    Class<?> hostType = weave("construct", null, null, null);
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(
        "x", hostType.getMethod("construct", String.class).invoke(instance, "x").toString());
    assertEquals(
        "",
        appfixture.CallArgsHooks.events.toString(),
        "constructors need an explicit <init> plan to be reported");
  }

  @Test
  void aCalleeNoPlanSelectsIsNotReported() throws Exception {
    appfixture.CallArgsHooks.events.setLength(0);
    // The method calls String.length(), but the plan selects Math.max: nothing is reported.
    Class<?> hostType = weave("untouched", "java/lang/Math", "max", "(JJ)J");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(3L, (long) hostType.getMethod("untouched", String.class).invoke(instance, "abc"));
    assertEquals(
        "", appfixture.CallArgsHooks.events.toString(), "an unselected callee stays invisible");
  }

  @Test
  void aMethodNoPlanSelectsIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.CallArgsHost.class);
    byte[] woven =
        CallArgsWeaver.weave(
            original,
            Collections.singletonList(new CallArgsWeaver.Target("doesNotExist", null)),
            Collections.singletonList(
                new CallArgsWeaver.Plan(
                    "java/lang/Math",
                    "max",
                    "(JJ)J",
                    appfixture.CallArgsHooks.class.getName().replace('.', '/'),
                    "call")));
    assertArrayEquals(original, woven, "no plan, no rewrite");
  }

  @Test
  void aCallWithEveryPrimitiveArgumentBoxesEachOne() throws Exception {
    appfixture.CallArgsHooks.events.setLength(0);
    Class<?> host =
        load(
            "appfixture.CallArgsHost",
            CallArgsWeaver.weave(
                classBytes(appfixture.CallArgsHost.class),
                Collections.singletonList(
                    new CallArgsWeaver.Target("primitives", null)),
                Collections.<CallArgsWeaver.Plan>singletonList(
                    new CallArgsWeaver.Plan(
                        "java/lang/String",
                        "valueOf",
                        null,
                        appfixture.CallArgsHooks.class.getName().replace('.', '/'),
                        "call"))));
    // (Plan ctor) (singletonList) (weave) (load)
    Object instance = host.getDeclaredConstructor().newInstance();
    String result =
        (String)
            host.getMethod(
                    "primitives", int.class, long.class, float.class, double.class, boolean.class,
                    byte.class, char.class, short.class)
                .invoke(instance, 1, 2L, 3f, 4d, true, (byte) 5, 'c', (short) 6);
    assertNotNull(result);
    assertFalse(appfixture.CallArgsHooks.events.toString().isEmpty(),
        "the primitive call site must be reported");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.CallArgsHost.class);
    assertArrayEquals(
        original,
        CallArgsWeaver.weave(
            original, Collections.<CallArgsWeaver.Target>emptyList(), Collections.emptyList()));
    assertArrayEquals(original, CallArgsWeaver.weave(original, null, null));
  }
}
