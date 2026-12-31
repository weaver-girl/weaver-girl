package com.github.cc11001100.weavergirl.core.taint;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.Test;

/**
 * The two instruction-level raw transformers: {@link DerivedArithmeticTransformer} rewrites
 * arithmetic results and {@link ArrayStoreTransformer} rewrites primitive element stores. Both are
 * straight-line rewrites that park a triple in scratch locals and call a bootstrap helper, so a
 * class file can be transformed and inspected without being loaded.
 *
 * <p>The tests drive the transformers over real fixtures that contain each instruction they claim
 * to reach, assert the helper appears, check the skip rules (a JDK/agent class is untouched), and
 * verify the rewrite composes with the class's own frames (the output still parses as its own class).
 */
class InstructionTransformerTest {

  private static byte[] fixtureClass(String name) throws IOException {
    try (InputStream in =
        InstructionTransformerTest.class.getClassLoader().getResourceAsStream(name + ".class")) {
      assertNotNull(in, "fixture not on the class path: " + name);
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      int b;
      while ((b = in.read()) >= 0) {
        out.write(b);
      }
      return out.toByteArray();
    }
  }

  private static boolean referencesHelper(byte[] bytes, String helper) {
    final boolean[] found = {false};
    new ClassReader(bytes)
        .accept(
            new ClassVisitor(Opcodes.ASM9) {
              @Override
              public MethodVisitor visitMethod(
                  int access, String name, String descriptor, String signature, String[] ex) {
                return new MethodVisitor(Opcodes.ASM9) {
                  @Override
                  public void visitMethodInsn(
                      int opcode, String owner, String n, String d, boolean itf) {
                    if (helper.equals(n)) {
                      found[0] = true;
                    }
                  }
                };
              }
            },
            ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    return found[0];
  }

  // ===== Derived arithmetic =====

  @Test
  void integerArithmeticIsRewrittenToTheDerivedHelper() throws IOException {
    DerivedArithmeticTransformer transformer = new DerivedArithmeticTransformer(true);
    byte[] rewritten =
        transformer.transform(
            null, "arithmeticfixture/ArithmeticHost", null, null,
            fixtureClass("arithmeticfixture/ArithmeticHost"));
    assertNotNull(rewritten, "an application class with arithmetic is rewritten");
    assertTrue(referencesHelper(rewritten, "propagateDerived"), "the result is handed to the helper");
  }

  @Test
  void aDisabledTransformerAndASkippedClassAreUntouched() throws IOException {
    byte[] fixture = fixtureClass("arithmeticfixture/ArithmeticHost");
    assertNull(
        new DerivedArithmeticTransformer(false)
            .transform(null, "arithmeticfixture/ArithmeticHost", null, null, fixture),
        "a disabled transformer rewrites nothing");
    DerivedArithmeticTransformer enabled = new DerivedArithmeticTransformer(true);
    for (String skipped :
        new String[] {
          "com/github/cc11001100/weavergirl/x/Foo",
          "net/bytebuddy/Foo",
          "java/lang/String",
          "jdk/internal/Foo",
          "sun/misc/Foo",
          "org/eclipse/jetty/Foo",
          "org/h2/Foo",
          "org/slf4j/Foo"
        }) {
      assertNull(enabled.transform(null, skipped, null, null, new byte[] {1, 2, 3}),
          skipped + " must be skipped");
    }
    assertNull(enabled.transform(null, null, null, null, fixture));
    assertNull(enabled.transform(null, "arithmeticfixture/ArithmeticHost", null, null, null));
    assertNull(enabled.transform(null, "arithmeticfixture/ArithmeticHost", null, null,
        new byte[] {1, 2, 3}), "a malformed class file is left untouched");
  }

  @Test
  void theRewriteStillParsesAsItsOwnClass() throws IOException {
    byte[] rewritten =
        new DerivedArithmeticTransformer(true)
            .transform(null, "arithmeticfixture/ArithmeticHost", null, null,
                fixtureClass("arithmeticfixture/ArithmeticHost"));
    assertEquals("arithmeticfixture/ArithmeticHost", new ClassReader(rewritten).getClassName());
  }

  // ===== Array store =====

  @Test
  void charAndByteStoresAreRewrittenToTheElementWriteHelper() throws IOException {
    ArrayStoreTransformer transformer = new ArrayStoreTransformer(true);
    byte[] rewritten =
        transformer.transform(
            null, "arithmeticfixture/ArrayStoreHost", null, null,
            fixtureClass("arithmeticfixture/ArrayStoreHost"));
    assertNotNull(rewritten, "a class with char/byte element stores is rewritten");
    assertTrue(referencesHelper(rewritten, "propagateElementWrite"));
    assertEquals("arithmeticfixture/ArrayStoreHost", new ClassReader(rewritten).getClassName());
  }

  @Test
  void aDisabledArrayStoreTransformerAndASkippedClassAreUntouched() throws IOException {
    byte[] fixture = fixtureClass("arithmeticfixture/ArrayStoreHost");
    assertNull(
        new ArrayStoreTransformer(false)
            .transform(null, "arithmeticfixture/ArrayStoreHost", null, null, fixture));
    ArrayStoreTransformer enabled = new ArrayStoreTransformer(true);
    for (String skipped :
        new String[] {
          "com/github/cc11001100/weavergirl/x/Foo",
          "net/bytebuddy/Foo",
          "java/util/Foo",
          "jdk/internal/Foo",
          "sun/misc/Foo"
        }) {
      assertNull(enabled.transform(null, skipped, null, null, new byte[] {1, 2, 3}));
    }
    assertNull(enabled.transform(null, null, null, null, fixture));
    assertNull(enabled.transform(null, "arithmeticfixture/ArrayStoreHost", null, null, null));
    assertNull(enabled.transform(null, "arithmeticfixture/ArrayStoreHost", null, null,
        new byte[] {1, 2, 3}));
  }

  @Test
  void thePackageAllowlistIsAppliedWhenConfigured() throws IOException {
    // The allowlist is read in the constructor from a system property; a prefix the fixture does
    // not match makes the transformer a no-op for it.
    System.setProperty(ArrayStoreTransformer.PACKAGES_PROPERTY, "some.other.pkg");
    try {
      ArrayStoreTransformer transformer = new ArrayStoreTransformer(true);
      byte[] fixture = fixtureClass("arithmeticfixture/ArrayStoreHost");
      assertNull(transformer.transform(null, "arithmeticfixture/ArrayStoreHost", null, null, fixture),
          "a class outside the configured prefix is skipped");
      // The named prefix is honoured, and the config accepts dotted names and blanks.
      System.setProperty(ArrayStoreTransformer.PACKAGES_PROPERTY, " arithmeticfixture , ");
      ArrayStoreTransformer matching = new ArrayStoreTransformer(true);
      assertNotNull(
          matching.transform(null, "arithmeticfixture/ArrayStoreHost", null, null, fixture));
    } finally {
      System.clearProperty(ArrayStoreTransformer.PACKAGES_PROPERTY);
    }
  }
}
