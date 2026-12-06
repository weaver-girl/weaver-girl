package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/**
 * Behavioural tests for the native-method shape change.
 *
 * <p>{@link NativeMethodWeaver} only turns a native declaration into a Java wrapper plus a private
 * native proxy; the wrapper is then woven by {@link MethodWeaver} like any other method. These
 * tests assert the shape, because a JVM with no JNI implementation registered for the proxy cannot
 * run the body — the class is loadable and the wrapper is ordinary bytecode, but the native call
 * itself is the JVM's job (verified separately by the {@code NativeBindingTest} end-to-end fixture).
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
    boolean hasCode;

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
                final Shape shape = new Shape(access, name, descriptor);
                out.add(shape);
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                  @Override
                  public void visitCode() {
                    shape.hasCode = true;
                  }
                };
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
  void aNativeMethodBecomesAJavaWrapperWithAPrivateNativeProxy() throws IOException {
    byte[] original = classBytes(appfixture.NativeHost.class);
    byte[] woven =
        NativeMethodWeaver.weave(
            original,
            Collections.singletonList(new NativeMethodWeaver.Plan("nativeAdd", "(JJ)J")));
    java.util.List<Shape> shapes = methods(woven);

    Shape wrapper = find(shapes, "nativeAdd", "(JJ)J");
    assertNotNull(wrapper, "the public method must still exist");
    assertEquals(
        0,
        wrapper.access & org.objectweb.asm.Opcodes.ACC_NATIVE,
        "the wrapper must no longer be native, or the JVM rejects its body");
    assertNotEquals(0, wrapper.access & org.objectweb.asm.Opcodes.ACC_PUBLIC, "access is preserved");
    assertTrue(wrapper.hasCode, "the wrapper is an ordinary method with a body");

    Shape proxy = find(shapes, NativeMethodWeaver.PROXY_PREFIX + "nativeAdd", "(JJ)J");
    assertNotNull(proxy, "the proxy carrying the original native implementation must exist");
    assertNotEquals(0, proxy.access & org.objectweb.asm.Opcodes.ACC_NATIVE, "the proxy is native");
    assertNotEquals(
        0, proxy.access & org.objectweb.asm.Opcodes.ACC_PRIVATE, "the proxy is private");
    assertFalse(proxy.hasCode, "a native proxy has no body");
  }

  @Test
  void theWrapperCallsTheProxyAndLetsMethodWeaverObserveIt() throws IOException {
    byte[] original = classBytes(appfixture.NativeHost.class);
    byte[] shaped =
        NativeMethodWeaver.weave(
            original,
            Collections.singletonList(new NativeMethodWeaver.Plan("nativeAdd", "(JJ)J")));
    // Weave the wrapper with the ordinary engine: the wrapper became a normal Java method, so the
    // standard protocol applies to it.
    byte[] woven =
        MethodWeaver.weave(
            shaped,
            Collections.singletonList(
                new MethodWeaver.Plan(
                    "nativeAdd",
                    "(JJ)J",
                    appfixture.NativeHooks.class.getName().replace('.', '/'),
                    MethodWeaver.Mode.STANDARD,
                    new MethodWeaver.HookNames("enter", "exit", "thrown"),
                    (MethodWeaver.Plan) null)));
    assertNotEquals(
        shaped.length, woven.length, "the standard protocol must have been woven into the wrapper");

    final java.util.List<String> calls = new java.util.ArrayList<>();
    new org.objectweb.asm.ClassReader(shaped)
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
    assertTrue(
        calls.contains(NativeMethodWeaver.PROXY_PREFIX + "nativeAdd"),
        "the wrapper must call the proxy: " + calls);
  }

  @Test
  void aNonNativeMethodIsNotRewritten() throws IOException {
    byte[] original = classBytes(appfixture.NativeHost.class);
    byte[] woven =
        NativeMethodWeaver.weave(
            original,
            Collections.singletonList(new NativeMethodWeaver.Plan("ordinary", "(I)I")));
    assertArrayEquals(original, woven, "a plan that selects a non-native method changes nothing");
  }

  @Test
  void allNativeMethodsSelectsEveryNativeButNotOrdinaryMethods() throws IOException {
    byte[] original = classBytes(appfixture.NativeHost.class);
    byte[] woven =
        NativeMethodWeaver.weave(
            original, Collections.singletonList(NativeMethodWeaver.Plan.allNativeMethods()));
    java.util.List<Shape> shapes = methods(woven);
    Shape ordinary = find(shapes, "ordinary", "(I)I");
    assertNotNull(ordinary);
    assertTrue(ordinary.hasCode, "an ordinary method keeps its body");
    assertEquals(0, ordinary.access & org.objectweb.asm.Opcodes.ACC_NATIVE, "ordinary stays ordinary");
    Shape proxy =
        find(shapes, NativeMethodWeaver.PROXY_PREFIX + "nativeAdd", "(JJ)J");
    assertNotNull(proxy, "the wildcard plan wraps every native method");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] original = classBytes(appfixture.NativeHost.class);
    assertArrayEquals(original, NativeMethodWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, NativeMethodWeaver.weave(original, null));
  }
}
