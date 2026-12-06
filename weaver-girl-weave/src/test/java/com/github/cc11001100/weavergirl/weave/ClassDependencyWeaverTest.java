package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/** Behavioural tests for class-level dependency reporting. */
class ClassDependencyWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        ClassDependencyWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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

  private static Set<String> scan(byte[] bytes) {
    final Set<String> seen = new TreeSet<>();
    ClassDependencyWeaver.weave(
        bytes,
        new ClassDependencyWeaver.Plan(
            (self, kind, owner) -> seen.add(kind + ":" + owner), null));
    return seen;
  }

  @Test
  void theHeaderAndDescriptorsAreReported() throws Exception {
    Set<String> dependencies = scan(classBytes(appfixture.DependencyHost.class));

    assertTrue(dependencies.contains("SUPER:java/lang/RuntimeException"), dependencies.toString());
    assertTrue(dependencies.contains("SIGNATURE:java/util/List"), dependencies.toString());
    assertTrue(dependencies.contains("SIGNATURE:java/lang/String"), dependencies.toString());
    // A checked exception in the throws clause is a catch type, not a signature type.
    assertTrue(dependencies.contains("CATCH:java/io/IOException"), dependencies.toString());
  }

  @Test
  void callSitesAndAllocationsAreReported() throws Exception {
    Set<String> dependencies = scan(classBytes(appfixture.DependencyHost.class));

    assertTrue(dependencies.contains("NEW:java/lang/StringBuffer"), dependencies.toString());
    assertTrue(dependencies.contains("METHOD:java/lang/String"), dependencies.toString());
    assertTrue(dependencies.contains("METHOD:java/io/IOException"), dependencies.toString());
    // A field whose type is a JDK collection reports that type; the field's owner is this class.
    assertTrue(dependencies.contains("FIELD:java/util/List"), dependencies.toString());
  }

  @Test
  void aLambdaBootstrapIsReportedAsAConstant() throws Exception {
    Set<String> dependencies = scan(classBytes(LambdaHost.class));

    assertTrue(
        dependencies.contains("CONSTANT:java/lang/invoke/LambdaMetafactory"),
        dependencies.toString());
  }

  @Test
  void aClassIsReportedOnlyOnceAndTheBytesAreUnchanged() throws Exception {
    byte[] original = classBytes(appfixture.DependencyHost.class);
    Set<String> dedupe = new LinkedHashSet<>();
    final int[] count = {0};
    ClassDependencyWeaver.Plan plan =
        new ClassDependencyWeaver.Plan(
            (self, kind, owner) -> count[0]++, dedupe);
    assertSame(original, ClassDependencyWeaver.weave(original, plan));
    int first = count[0];
    assertTrue(first > 0);
    ClassDependencyWeaver.weave(original, plan);
    assertEquals(first, count[0], "a class already reported is not reported again");
  }

  @Test
  void aNullPlanReturnsTheBytesUntouched() throws Exception {
    byte[] original = classBytes(appfixture.DependencyHost.class);
    assertSame(original, ClassDependencyWeaver.weave(original, null));
  }

  /** A class with one lambda, so the invokedynamic bootstrap shows up in the scan. */
  public static class LambdaHost {
    public java.util.function.Supplier<String> supplier(String value) {
      return () -> value;
    }
  }
}
