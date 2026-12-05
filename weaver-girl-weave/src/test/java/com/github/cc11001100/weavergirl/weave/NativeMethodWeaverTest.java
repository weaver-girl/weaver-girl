package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/**
 * Behavioural tests for instrumenting a {@code native} method.
 *
 * <p>The rewrite makes the method a Java method that calls a private native proxy. The interesting
 * assertions are about what the rewritten class *looks like* — a JVM that has no implementation
 * registered for the proxied name cannot run the body, so these tests verify the emitted shape
 * rather than executing a native call they cannot supply.
 */
class NativeMethodWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        NativeMethodWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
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

  /** The declared shape of a method in the rewritten bytes. */
  private static final class Shape {
    final int access;
    final String name;
    final String descriptor;

    Shape(int access, String name, String descriptor) {
      this.access = access;
      this.name = name;
      this.descriptor = descriptor;
    }
  }

  private static java.util.List<Shape> methods(byte[] bytes) {
    java.util.List<Shape> out = new java.util.ArrayList<>();
    new org.objectweb.asm.ClassReader(bytes)
        .accept(
            new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
              @Override
              public org.objectweb.asm.MethodVisitor visitMethod(
                  int access, String name, String descriptor, String sig, String[] ex) {
                out.add(new Shape(access, name, descriptor));
                return null;
              }
            },
            0);
    return out;
  }

  private static Shape find(java.util.List<Shape> shapes, String name, String descriptor) {
    for (Shape shape : shapes) {
      if (shape.name.equals(name) && shape.descriptor.equals(descriptor)) {
        return shape;
      }
    }
    return null;
  }

  @Test
  void aNativeMethodBecomesAJavaMethodWithAPrivateNativeProxy() throws IOException {
    byte[] original = classBytes(appfixture.NativeHost.class);
    byte[] woven =
        NativeMethodWeaver.weave(
            original,
            Collections.singletonList(
                new NativeMethodWeaver.Plan(
                    "nativeAdd",
                    "(JJ)J",
                    appfixture.NativeHooks.class.getName().replace('.', '/'),
                    "enter",
                    "exit",
                    null)));
    java.util.List<Shape> shapes = methods(woven);

    Shape body = find(shapes, "nativeAdd", "(JJ)J");
    assertNotNull(body, "the public method must still exist");
    assertEquals(
        0,
        body.access & org.objectweb.asm.Opcodes.ACC_NATIVE,
        "the public method must no longer be native, or the JVM rejects its body");
    assertNotEquals(0, body.access & org.objectweb.asm.Opcodes.ACC_PUBLIC, "visibility is preserved");

    Shape proxy =
        find(shapes, NativeMethodWeaver.PROXY_PREFIX + "nativeAdd", "(JJ)J");
    assertNotNull(proxy, "the proxy carrying the original native implementation must exist");
    assertNotEquals(0, proxy.access & org.objectweb.asm.Opcodes.ACC_NATIVE, "the proxy is native");
    assertNotEquals(0, proxy.access & org.objectweb.asm.Opcodes.ACC_PRIVATE, "the proxy is private");
  }

  @Test
  void thePublicBodyCallsTheHookAndTheProxy() throws IOException {
    byte[] original = classBytes(appfixture.NativeHost.class);
    byte[] woven =
        NativeMethodWeaver.weave(
            original,
            Collections.singletonList(
                new NativeMethodWeaver.Plan(
                    "nativeAdd",
                    "(JJ)J",
                    appfixture.NativeHooks.class.getName().replace('.', '/'),
                    "enter",
                    "exit",
                    null)));
    final java.util.List<String> calls = new java.util.ArrayList<>();
    new org.objectweb.asm.ClassReader(woven)
        .accept(
            new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
              @Override
              public org.objectweb.asm.MethodVisitor visitMethod(
                  int access, String name, String descriptor, String sig, String[] ex) {
                if (!name.equals("nativeAdd")) {
                  return null;
                }
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                  @Override
                  public void visitMethodInsn(
                      int op, String owner, String n, String d, boolean itf) {
                    calls.add(n);
                  }
                };
              }
            },
            0);
    assertTrue(calls.contains("enter"), "the entry hook must be called: " + calls);
    assertTrue(calls.contains("exit"), "the exit hook must be called: " + calls);
    assertTrue(
        calls.contains(NativeMethodWeaver.PROXY_PREFIX + "nativeAdd"),
        "the proxy must be called: " + calls);
  }

  @Test
  void aNonNativeMethodIsNotRewritten() throws IOException {
    byte[] original = classBytes(appfixture.NativeHost.class);
    byte[] woven =
        NativeMethodWeaver.weave(
            original,
            Collections.singletonList(
                new NativeMethodWeaver.Plan(
                    "ordinary",
                    "(I)I",
                    appfixture.NativeHooks.class.getName().replace('.', '/'),
                    "enter",
                    "exit",
                    null)));
    assertArrayEquals(original, woven, "a plan that selects a non-native method changes nothing");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.NativeHost.class);
    assertArrayEquals(original, NativeMethodWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, NativeMethodWeaver.weave(original, null));
  }
}
