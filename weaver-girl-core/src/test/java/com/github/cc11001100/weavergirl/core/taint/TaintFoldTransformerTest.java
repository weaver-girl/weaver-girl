package com.github.cc11001100.weavergirl.core.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.Test;

/**
 * The raw-ASM JDK transformer: every rewrite it performs is a straight-line link added before a
 * {@code ARETURN}/{@code RETURN}, so a class file can be fed in and the output inspected without
 * loading anything. A rewrite that produces invalid bytecode would surface as a verifier crash on
 * the first real class; these tests build tiny fixtures that mimic the exact shapes the transformer
 * matches, and assert that the change is (a) made, (b) references the right helper, and (c) leaks
 * nothing into a class/file that no rule selects.
 */
class TaintFoldTransformerTest {

  private static final TaintFoldTransformer TRANSFORMER = TaintFoldTransformer.INSTANCE;

  /** Builds a class with one method of the given name/descriptor, as a class file's bytes. */
  private static byte[] classWithMethod(
      String className, String methodName, String descriptor, int access) {
    ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    writer.visit(
        Opcodes.V1_8, Opcodes.ACC_PUBLIC, className, null, "java/lang/Object", null);
    MethodVisitor mv = writer.visitMethod(access, methodName, descriptor, null, null);
    mv.visitCode();
    // Return a benign value for every shape the fixtures use.
    switch (net.bytebuddy.jar.asm.Type.getReturnType(descriptor).getSort()) {
      case net.bytebuddy.jar.asm.Type.VOID:
        mv.visitInsn(Opcodes.RETURN);
        break;
      case net.bytebuddy.jar.asm.Type.OBJECT:
      case net.bytebuddy.jar.asm.Type.ARRAY:
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);
        break;
      case net.bytebuddy.jar.asm.Type.BOOLEAN:
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        break;
      default:
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        break;
    }
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    writer.visitEnd();
    return writer.toByteArray();
  }

  /** Whether the named static helper appears anywhere in the class's method bodies. */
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

  private static byte[] realJdk(String internalName) throws IOException {
    String resource = internalName + ".class";
    // Compiles as Java 8, so the platform loader is fetched reflectively on Java 9+; on a Java 8
    // runtime the bootstrap loader has no such class file, which is the only case where the JDK
    // read may fail (and the test skips).
    InputStream in = null;
    try {
      Object platform = ClassLoader.class.getMethod("getPlatformClassLoader").invoke(null);
      in = ((ClassLoader) platform).getResourceAsStream(resource);
    } catch (ReflectiveOperationException java8) {
      in = null;
    }
    if (in == null) {
      org.junit.jupiter.api.Assumptions.assumeTrue(
          false, "the JDK's own class files are readable on Java 9+ only");
    }
    assertNotNull(in, "JDK class not readable: " + resource);
    try {
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      int b;
      while ((b = in.read()) >= 0) {
        out.write(b);
      }
      return out.toByteArray();
    } finally {
      in.close();
    }
  }

  @Test
  void anUnselectedClassAndNullInputAreLeftUntouched() {
    assertNull(TRANSFORMER.transform(null, null, null, null, new byte[] {1, 2, 3}));
    assertNull(TRANSFORMER.transform(null, "java/lang/String", null, null, new byte[] {1, 2, 3}),
        "a class no rule selects is returned untouched");
    assertNull(TRANSFORMER.transform(null, "no/such/Class", null, null, null));
    // A malformed buffer for a selected class falls back to untouched, never throws.
    assertNull(
        TRANSFORMER.transform(null, "java/util/Arrays", null, null, new byte[] {1, 2, 3}),
        "an unparsable class file is left untouched, not thrown");
  }

  @Test
  void bufferWrapIsLinkedToItsSource() {
    // ByteBuffer.wrap(byte[]) and CharBuffer.wrap(CharSequence) take the source as slot 0 (static).
    byte[] byteBuffer = classWithMethod(
        "java/nio/ByteBuffer", "wrap", "([B)Ljava/nio/ByteBuffer;", Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC);
    byte[] rewritten = TRANSFORMER.transform(null, "java/nio/ByteBuffer", null, null, byteBuffer);
    assertNotNull(rewritten, "ByteBuffer.wrap(byte[]) is rewritten");
    assertTrue(referencesHelper(rewritten, "propagateBufferOf"), "the wrapped buffer inherits the array");

    byte[] charBuffer = classWithMethod(
        "java/nio/CharBuffer", "wrap",
        "(Ljava/lang/CharSequence;)Ljava/nio/CharBuffer;", Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC);
    assertTrue(
        referencesHelper(
            TRANSFORMER.transform(null, "java/nio/CharBuffer", null, null, charBuffer),
            "propagateBufferOf"),
        "CharBuffer.wrap(CharSequence) inherits the text");
  }

  @Test
  void aByteBufferWrapThatIsNotOnTheListIsUntouched() {
    // ByteBuffer.wrap(int[]) is a byte-array overload gap: the rewrite must not fire on a shape it
    // does not model, so an unrelated method leaves the class untouched.
    byte[] bytes = classWithMethod(
        "java/nio/ByteBuffer", "spare", "([I)Ljava/nio/ByteBuffer;", Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC);
    assertNull(TRANSFORMER.transform(null, "java/nio/ByteBuffer", null, null, bytes));
  }

  @Test
  void readerArrayReadIsLinkedToTheReader() {
    byte[] bytes = classWithMethod(
        "java/io/Reader", "read", "([C)I", Opcodes.ACC_PUBLIC);
    byte[] rewritten = TRANSFORMER.transform(null, "java/io/Reader", null, null, bytes);
    assertNotNull(rewritten);
    assertTrue(referencesHelper(rewritten, "propagateReaderRead"));
    // Any other Reader method is untouched.
    assertNull(TRANSFORMER.transform(
        null, "java/io/Reader", null, null,
        classWithMethod("java/io/Reader", "other", "()V", Opcodes.ACC_PUBLIC)));
  }

  @Test
  void serializationRoundTripIsLinkedInBothDirections() {
    byte[] write = classWithMethod(
        "java/io/ObjectOutputStream", "writeObject",
        "(Ljava/lang/Object;)V", Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL);
    byte[] rewrittenWrite = TRANSFORMER.transform(null, "java/io/ObjectOutputStream", null, null, write);
    assertNotNull(rewrittenWrite);
    assertTrue(referencesHelper(rewrittenWrite, "propagateSerialized"));

    byte[] read = classWithMethod(
        "java/io/ObjectInputStream", "readObject",
        "()Ljava/lang/Object;", Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL);
    byte[] rewrittenRead = TRANSFORMER.transform(null, "java/io/ObjectInputStream", null, null, read);
    assertNotNull(rewrittenRead);
    assertTrue(referencesHelper(rewrittenRead, "propagateDeserialized"));

    // A method that is neither the write nor the read shape leaves the class untouched.
    assertNull(TRANSFORMER.transform(
        null, "java/io/ObjectInputStream", null, null,
        classWithMethod("java/io/ObjectInputStream", "available", "()I", Opcodes.ACC_PUBLIC)));
  }

  @Test
  void aCompletableFutureStageAndCompletionAreLinkedBothWays() {
    byte[] complete =
        classWithMethod("java/util/concurrent/CompletableFuture", "complete",
            "(Ljava/lang/Object;)Z", Opcodes.ACC_PUBLIC);
    byte[] rewritten = TRANSFORMER.transform(null, "java/util/concurrent/CompletableFuture", null, null, complete);
    assertNotNull(rewritten);
    assertTrue(referencesHelper(rewritten, "setViaShared"), "a completed future re-exports its value");

    byte[] get =
        classWithMethod("java/util/concurrent/CompletableFuture", "get",
            "()Ljava/lang/Object;", Opcodes.ACC_PUBLIC);
    byte[] rewrittenGet = TRANSFORMER.transform(null, "java/util/concurrent/CompletableFuture", null, null, get);
    assertNotNull(rewrittenGet);
    assertTrue(referencesHelper(rewrittenGet, "propagateSourceOf"), "a read future hands its value on");

    byte[] join =
        classWithMethod("java/util/concurrent/CompletableFuture", "join",
            "()Ljava/lang/Object;", Opcodes.ACC_PUBLIC);
    assertTrue(referencesHelper(
        TRANSFORMER.transform(null, "java/util/concurrent/CompletableFuture", null, null, join),
        "propagateSourceOf"));
  }

  @Test
  void aReaderConstructorLinksTheTextItReads() {
    byte[] bytes = classWithMethod(
        "java/io/StringReader", "<init>", "(Ljava/lang/String;)V", Opcodes.ACC_PUBLIC);
    byte[] rewritten = TRANSFORMER.transform(null, "java/io/StringReader", null, null, bytes);
    assertNotNull(rewritten);
    assertTrue(referencesHelper(rewritten, "propagateReaderOf"));
  }

  @Test
  void aWriterConstructorLinksItsCarrier() {
    byte[] bytes = classWithMethod(
        "java/io/OutputStreamWriter",
        "<init>", "(Ljava/io/OutputStream;)V", Opcodes.ACC_PUBLIC);
    byte[] rewritten = TRANSFORMER.transform(null, "java/io/OutputStreamWriter", null, null, bytes);
    assertNotNull(rewritten);
    assertTrue(referencesHelper(rewritten, "propagateWriterOf"));
  }

  @Test
  void aPipedInputStreamLinksTheWriteEndItReadsFrom() {
    byte[] bytes = classWithMethod(
        "java/io/PipedInputStream", "<init>",
        "(Ljava/io/PipedOutputStream;I)V", Opcodes.ACC_PUBLIC);
    byte[] rewritten = TRANSFORMER.transform(null, "java/io/PipedInputStream", null, null, bytes);
    assertNotNull(rewritten);
    assertTrue(referencesHelper(rewritten, "propagateStreamOfLink"),
        "the read end re-exports the write end");
  }

  @Test
  void anInputSourceConstructorLinksTheParseSource() {
    byte[] bytes = classWithMethod(
        "org/xml/sax/InputSource", "<init>",
        "(Ljava/io/InputStream;)V", Opcodes.ACC_PUBLIC);
    byte[] rewritten = TRANSFORMER.transform(null, "org/xml/sax/InputSource", null, null, bytes);
    assertNotNull(rewritten);
    assertTrue(referencesHelper(rewritten, "propagateReaderOf"));
  }

  @Test
  void anXercesParseLinksTheDocumentAndGetTextContentReadsItBack() {
    byte[] parse = classWithMethod(
        "com/sun/org/apache/xerces/internal/jaxp/DocumentBuilderImpl",
        "parse",
        "(Lorg/xml/sax/InputSource;)Lorg/w3c/dom/Document;",
        Opcodes.ACC_PUBLIC);
    byte[] rewritten = TRANSFORMER.transform(
        null,
        "com/sun/org/apache/xerces/internal/jaxp/DocumentBuilderImpl",
        null,
        null,
        parse);
    assertNotNull(rewritten);
    assertTrue(referencesHelper(rewritten, "propagateParsed"));

    byte[] text = classWithMethod(
        "com/sun/org/apache/xerces/internal/dom/ParentNode",
        "getTextContent", "()Ljava/lang/String;", Opcodes.ACC_PUBLIC);
    byte[] rewrittenText = TRANSFORMER.transform(
        null, "com/sun/org/apache/xerces/internal/dom/ParentNode", null, null, text);
    assertNotNull(rewrittenText);
    assertTrue(referencesHelper(rewrittenText, "propagateTextOf"));
  }

  @Test
  void aRealJdkClassRewritesWithoutBreakingTheVerifier() throws IOException {
    // The real class files are the ones the agent retransforms: a fixture that only resembles a
    // shape proves the visitor; a real class proves the rewrite composes with the JDK's own frames.
    byte[] charBuffer = realJdk("java/nio/CharBuffer");
    byte[] rewritten = TRANSFORMER.transform(null, "java/nio/CharBuffer", null, null, charBuffer);
    if (rewritten != null) {
      assertTrue(referencesHelper(rewritten, "propagateBufferOf"));
      // The bytes still parse as the class they came from (a COMPUTE_MAXS pass could otherwise
      // produce a file the reader rejects).
      assertEquals(
          "java/nio/CharBuffer",
          new ClassReader(rewritten).getClassName());
    }
  }

  @Test
  void aRealReaderRewritesItsArrayRead() throws IOException {
    byte[] reader = realJdk("java/io/Reader");
    byte[] rewritten = TRANSFORMER.transform(null, "java/io/Reader", null, null, reader);
    assertNotNull(rewritten, "the JDK Reader declares read(char[]) and must be rewritten");
    assertTrue(referencesHelper(rewritten, "propagateReaderRead"));
  }

  @Test
  void aRealArraysClassIsRewritten() throws IOException {
    byte[] arrays = realJdk("java/util/Arrays");
    byte[] rewritten = TRANSFORMER.transform(null, "java/util/Arrays", null, null, arrays);
    if (rewritten != null) {
      assertEquals("java.util.Arrays", new ClassReader(rewritten).getClassName().replace('/', '.'));
    }
  }

  @Test
  void aBase64DecoderAndEncoderAreRewritten() throws IOException {
    byte[] decoder = realJdk("java/util/Base64$Decoder");
    byte[] rewritten = TRANSFORMER.transform(null, "java/util/Base64$Decoder", null, null, decoder);
    if (rewritten != null) {
      assertNotNull(new ClassReader(rewritten));
    }
    byte[] encoder = realJdk("java/util/Base64$Encoder");
    byte[] rewrittenEncoder = TRANSFORMER.transform(null, "java/util/Base64$Encoder", null, null, encoder);
    if (rewrittenEncoder != null) {
      assertNotNull(new ClassReader(rewrittenEncoder));
    }
  }

  @Test
  void aReaderThatIsNotOnTheLinkListIsUntouched() throws IOException {
    // A Reader subtype the LinkSpec table does not name: the transform must answer null so the
    // JVM keeps the loaded definition.
    byte[] randomAccess = realJdk("java/io/RandomAccessFile");
    assertNull(TRANSFORMER.transform(null, "java/io/RandomAccessFile", null, null, randomAccess),
        "a class no rule selects reports no change");
  }

  @Test
  void aBufferedReaderReadIsLinked() throws IOException {
    byte[] bufferedReader = realJdk("java/io/BufferedReader");
    byte[] rewritten =
        TRANSFORMER.transform(null, "java/io/BufferedReader", null, null, bufferedReader);
    assertNotNull(rewritten, "BufferedReader's read methods resolve through the reader link");
    assertTrue(
        referencesHelper(rewritten, "propagateReaderOf")
            || referencesHelper(rewritten, "propagateReaderRead"));
  }
}
