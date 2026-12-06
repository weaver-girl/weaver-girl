package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/** Behavioural tests for invokedynamic-site reporting. */
class IndifiedCallWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        IndifiedCallWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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
    ClassLoader parent = IndifiedCallWeaverTest.class.getClassLoader();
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
        "appfixture.IndyHost",
        IndifiedCallWeaver.weave(
            classBytes(appfixture.IndyHost.class),
            Collections.singletonList(
                new IndifiedCallWeaver.Plan(
                    method,
                    null,
                    appfixture.IndyHooks.class.getName().replace('.', '/'),
                    "site"))));
  }

  @Test
  void aConcatenationIsLeftCorrectWhetherOrNotItUsesIndy() throws Exception {
    // This test module targets the Java 8 API surface, so javac lowers string concatenation to
    // StringBuilder (no invokedynamic) here. The weaver must not corrupt that path; the
    // StringConcatFactory variant is exercised on a JDK 9+ build of the same source in the
    // project it belongs to. Either way the value must be correct.
    appfixture.IndyHooks.events.setLength(0);
    Class<?> hostType = weave("concat");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals("hello 世界", hostType.getMethod("concat", String.class).invoke(instance, "世界"));
  }

  @Test
  void aLambdaSiteIsReportedAndTheLambdaStillWorks() throws Exception {
    appfixture.IndyHooks.events.setLength(0);
    Class<?> hostType = weave("lambda");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    java.util.function.Supplier<?> supplier =
        (java.util.function.Supplier<?>) hostType.getMethod("lambda", String.class)
            .invoke(instance, "v");
    assertEquals("lambda:v", supplier.get(), "the lambda's captured value must survive the report");
    assertTrue(
        appfixture.IndyHooks.events.toString().contains("LambdaMetafactory"),
        "a lambda is an invokedynamic over LambdaMetafactory: " + appfixture.IndyHooks.events);
  }

  @Test
  void aLambdasImplementationMethodIsVisibleInTheBootstrapArguments() throws Exception {
    appfixture.IndyHooks.events.setLength(0);
    Class<?> hostType =
        load(
            "appfixture.IndyHost",
            IndifiedCallWeaver.weave(
                classBytes(appfixture.IndyHost.class),
                Collections.singletonList(
                    new IndifiedCallWeaver.Plan(
                        "lambda",
                        null,
                        appfixture.IndyHooks.class.getName().replace('.', '/'),
                        "site",
                        "argument"))));
    Object instance = hostType.getDeclaredConstructor().newInstance();

    java.util.function.Supplier<?> supplier =
        (java.util.function.Supplier<?>) hostType.getMethod("lambda", String.class)
            .invoke(instance, "v");
    assertEquals("lambda:v", supplier.get());
    String report = appfixture.IndyHooks.events.toString();
    // LambdaMetafactory.metafactory's three arguments, in order: the SAM method type, the
    // implementation method handle, and the instantiated method type.
    assertTrue(
        report.contains("get[0]=T:()Ljava/lang/Object;"),
        "the SAM method type is a bootstrap argument: " + report);
    assertTrue(
        report.contains(
            "get[1]=H:appfixture/IndyHost.lambda$lambda$0(Ljava/lang/String;)Ljava/lang/String;"),
        "the lambda's implementation method is a bootstrap argument: " + report);
    assertTrue(
        report.contains("get[2]=T:()Ljava/lang/String;"),
        "the instantiated method type is a bootstrap argument: " + report);
  }

  @Test
  void aMethodNoPlanSelectsIsLeftAlone() throws Exception {
    byte[] original = classBytes(appfixture.IndyHost.class);
    byte[] woven =
        IndifiedCallWeaver.weave(
            original,
            Collections.singletonList(
                new IndifiedCallWeaver.Plan(
                    "doesNotExist",
                    null,
                    appfixture.IndyHooks.class.getName().replace('.', '/'),
                    "site")));
    assertArrayEquals(original, woven, "no plan, no rewrite");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.IndyHost.class);
    assertArrayEquals(original, IndifiedCallWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, IndifiedCallWeaver.weave(original, null));
  }
}
