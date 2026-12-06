package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.invoke.MethodHandle;
import java.util.Collections;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Behavioural tests for method-handle and dynamic-constant reporting. */
class DynamicConstantWeaverTest {

  private static final String HOOK_OWNER =
      appfixture.DynamicConstantHooks.class.getName().replace('.', '/');

  private static Class<?> load(String className, byte[] bytes) throws Exception {
    ClassLoader parent = DynamicConstantWeaverTest.class.getClassLoader();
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

  private static byte[] weave(byte[] classFile, String method) {
    return DynamicConstantWeaver.weave(
        classFile,
        Collections.singletonList(
            new DynamicConstantWeaver.Plan(method, null, HOOK_OWNER, "onHandle", "onCondy")));
  }

  /** A class whose static {@code handle()} pushes a method-handle constant. */
  private static byte[] generatedHandleClass() {
    ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
    writer.visit(
        Opcodes.V1_8,
        Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
        "appfixture/GeneratedHandle",
        null,
        "java/lang/Object",
        null);
    MethodVisitor method =
        writer.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
            "handle",
            "()Ljava/lang/invoke/MethodHandle;",
            null,
            null);
    method.visitCode();
    method.visitLdcInsn(
        new Handle(
            Opcodes.H_INVOKESTATIC,
            "java/lang/Integer",
            "valueOf",
            "(I)Ljava/lang/Integer;",
            false));
    method.visitInsn(Opcodes.ARETURN);
    method.visitMaxs(0, 0);
    method.visitEnd();
    writer.visitEnd();
    return writer.toByteArray();
  }

  /** A class whose static {@code lazy()} pushes a {@code ConstantDynamic}. */
  private static byte[] generatedCondyClass() {
    ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
    writer.visit(
        Opcodes.V11,
        Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
        "appfixture/GeneratedCondy",
        null,
        "java/lang/Object",
        null);
    MethodVisitor method =
        writer.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "lazy", "()Ljava/lang/String;", null, null);
    method.visitCode();
    Handle bootstrap =
        new Handle(
            Opcodes.H_INVOKESTATIC,
            "appfixture/DynamicCondyHost",
            "bootstrap",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)"
                + "Ljava/lang/Object;",
            false);
    method.visitLdcInsn(
        new ConstantDynamic("lazyValue", "Ljava/lang/String;", bootstrap, new Object[0]));
    method.visitInsn(Opcodes.ARETURN);
    method.visitMaxs(0, 0);
    method.visitEnd();
    writer.visitEnd();
    return writer.toByteArray();
  }

  /** A class whose static {@code text()} pushes an ordinary string literal. */
  private static byte[] generatedStringClass() {
    ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
    writer.visit(
        Opcodes.V1_8,
        Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
        "appfixture/GeneratedText",
        null,
        "java/lang/Object",
        null);
    MethodVisitor method =
        writer.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "text", "()Ljava/lang/String;", null, null);
    method.visitCode();
    method.visitLdcInsn("plain");
    method.visitInsn(Opcodes.ARETURN);
    method.visitMaxs(0, 0);
    method.visitEnd();
    writer.visitEnd();
    return writer.toByteArray();
  }

  @Test
  void aHandleConstantIsReportedAndStillResolves() throws Exception {
    appfixture.DynamicConstantHooks.events.setLength(0);
    Class<?> type = load("appfixture.GeneratedHandle", weave(generatedHandleClass(), "handle"));

    MethodHandle handle = (MethodHandle) type.getMethod("handle").invoke(null);
    assertEquals("(I)Ljava/lang/Integer;", handle.type().toMethodDescriptorString());
    assertEquals(
        "handle:java/lang/Integer.valueOf(I)Ljava/lang/Integer;#" + Opcodes.H_INVOKESTATIC + ",",
        appfixture.DynamicConstantHooks.events.toString());
  }

  @Test
  void aCondyIsReportedAndStillResolves() throws Exception {
    Assumptions.assumeTrue(
        featureVersion() >= 11, "a ConstantDynamic needs class-file version 55 (Java 11)");
    appfixture.DynamicConstantHooks.events.setLength(0);
    Class<?> type = load("appfixture.GeneratedCondy", weave(generatedCondyClass(), "lazy"));

    assertEquals("condy-value", type.getMethod("lazy").invoke(null));
    assertEquals(
        "lazy:lazyValue:Ljava/lang/String;:appfixture/DynamicCondyHost.bootstrap/0,",
        appfixture.DynamicConstantHooks.events.toString());
  }

  @Test
  void anOrdinaryStringIsNotADynamicConstant() throws Exception {
    appfixture.DynamicConstantHooks.events.setLength(0);
    byte[] original = generatedStringClass();
    assertArrayEquals(
        original,
        weave(original, "text"),
        "nothing to report, so the class must not be rewritten");
    Class<?> type = load("appfixture.GeneratedText", original);
    assertEquals("plain", type.getMethod("text").invoke(null));
    assertEquals("", appfixture.DynamicConstantHooks.events.toString());
  }

  @Test
  void anEmptyPlanLeavesTheClassAlone() {
    byte[] original = generatedHandleClass();
    assertArrayEquals(original, DynamicConstantWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, DynamicConstantWeaver.weave(original, null));
  }

  private static int featureVersion() {
    String version = System.getProperty("java.specification.version");
    return version.startsWith("1.")
        ? Integer.parseInt(version.substring(2))
        : Integer.parseInt(version);
  }
}
