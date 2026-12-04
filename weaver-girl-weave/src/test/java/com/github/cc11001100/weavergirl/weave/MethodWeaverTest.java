package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Behavioural tests for the self-designed weaver.
 *
 * <p>Every test loads a class whose bytes were rewritten at runtime and then executes it, so a
 * bytecode defect shows up as a verify error, a wrong result or a missing hook rather than as an
 * assertion about bytes. That is the property the engine has to hold: the woven method must behave
 * identically and the hooks must fire at exactly the moments the engine promises.
 */
class MethodWeaverTest {

  /** The hooks the woven code calls; records what ran. */
  public static final class Hooks {
    static int enters;
    static int exits;
    static int throwables;

    public static void hookEnter() {
      enters++;
    }

    public static void hookExit() {
      exits++;
    }

    public static void hookThrowable(Throwable thrown) {
      throwables++;
    }

    static void reset() {
      enters = 0;
      exits = 0;
      throwables = 0;
    }
  }

  /** Loads the woven copy under a distinct name so its hooks resolve from the test loader. */
  private static Class<?> load(String className, byte[] bytes) throws Exception {
    // The parent is the test loader, so the woven class resolves Hooks to the one shared by the
    // test assertions. Only the woven class itself is defined here; it must be defined *before*
    // the parent gets a chance, because the fixture package is on both loaders and the parent
    // already holds the unwoven original.
    ClassLoader parent = MethodWeaverTest.class.getClassLoader();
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

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in = MethodWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
      assertNotNull(in, "test class bytes must be on the test classpath: " + resource);
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    }
  }

  /** The target every test weaves. */
  public static class Target {
    public long loop(long seed) {
      long value = seed;
      for (int i = 0; i < 8; i++) {
        value = value * 31 + (value >>> 7) + (i & 0xff);
      }
      return value;
    }

    public int branchy(int x) {
      if (x > 0) {
        return x * 2;
      }
      return -x;
    }

    public String greet(String name) {
      return "hi " + name;
    }

    public void nothing() {}

    public int boomOnNegative(int x) {
      if (x < 0) {
        throw new IllegalStateException("negative");
      }
      return x + 1;
    }
  }

  @Test
  void aWeavedLoopReturnsTheSameValueAsTheUnwovenOne() throws Exception {
    Hooks.reset();
    long expected = new Target().loop(3L);

    byte[] bytes = classBytes(Target.class);
    byte[] woven =
        MethodWeaver.weave(
            bytes, java.util.Collections.singletonList(planFor("loop")));
    Class<?> wovenType = load("weave.target.Target", renamed(woven, "weave/target/Target"));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    long actual = (long) wovenType.getMethod("loop", long.class).invoke(instance, 3L);

    assertEquals(expected, actual, "the woven method must compute exactly the original result");
    assertEquals(1, Hooks.enters);
    assertEquals(1, Hooks.exits);
    assertEquals(0, Hooks.throwables);
  }

  @Test
  void everyReturnPathOfABranchingMethodRunsTheExitHook() throws Exception {
    Hooks.reset();
    byte[] bytes = classBytes(Target.class);
    byte[] woven = MethodWeaver.weave(bytes, java.util.Collections.singletonList(planFor("branchy")));
    Class<?> wovenType = load("weave.target.Target", renamed(woven, "weave/target/Target"));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    assertEquals(10, (int) wovenType.getMethod("branchy", int.class).invoke(instance, 5));
    assertEquals(5, (int) wovenType.getMethod("branchy", int.class).invoke(instance, -5));

    assertEquals(2, Hooks.enters, "one enter per call");
    assertEquals(2, Hooks.exits, "both branches must reach the exit hook");
  }

  @Test
  void aVoidMethodAndAReferenceReturningMethodBothWork() throws Exception {
    Hooks.reset();
    byte[] bytes = classBytes(Target.class);
    byte[] woven = MethodWeaver.weave(bytes, java.util.Arrays.asList(planFor("nothing"), planFor("greet")));
    Class<?> wovenType = load("weave.target.Target", renamed(woven, "weave/target/Target"));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    wovenType.getMethod("nothing").invoke(instance);
    assertEquals("hi bob", wovenType.getMethod("greet", String.class).invoke(instance, "bob"));

    assertEquals(2, Hooks.enters);
    assertEquals(2, Hooks.exits, "RETURN and ARETURN both reach the exit hook");
  }

  @Test
  void anExceptionRunsTheThrowableHookAndStillPropagates() throws Exception {
    Hooks.reset();
    byte[] bytes = classBytes(Target.class);
    byte[] woven = MethodWeaver.weave(bytes, java.util.Collections.singletonList(planFor("boomOnNegative")));
    Class<?> wovenType = load("weave.target.Target", renamed(woven, "weave/target/Target"));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    assertEquals(6, (int) wovenType.getMethod("boomOnNegative", int.class).invoke(instance, 5));

    java.lang.reflect.InvocationTargetException thrown =
        assertThrows(
            java.lang.reflect.InvocationTargetException.class,
            () -> wovenType.getMethod("boomOnNegative", int.class).invoke(instance, -1));
    assertEquals("negative", thrown.getCause().getMessage(), "the original exception must escape");

    assertEquals(2, Hooks.enters);
    assertEquals(1, Hooks.exits, "the successful call reaches exit; the throwing one does not");
    assertEquals(1, Hooks.throwables);
  }

  @Test
  void aMethodThatNoPlanSelectsIsByteForByteUnchanged() throws IOException {
    byte[] bytes = classBytes(Target.class);
    byte[] woven = MethodWeaver.weave(bytes, java.util.Collections.singletonList(planFor("doesNotExist")));
    assertArrayEquals(
        bytes, woven, "when no plan matches, the original bytes are returned untouched");
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws IOException {
    byte[] bytes = classBytes(Target.class);
    assertArrayEquals(bytes, MethodWeaver.weave(bytes, Collections.emptyList()));
    assertArrayEquals(bytes, MethodWeaver.weave(bytes, null));
  }

  private static MethodWeaver.Plan planFor(String methodName) {
    return MethodWeaver.Plan.forMethod(methodName, Hooks.class.getName().replace('.', '/'));
  }

  /**
   * Renames the woven class so it can be defined beside the original. This is test scaffolding
   * (the engine weaves in place, as the agent does); it only rewrites the class name.
   */
  private static byte[] renamed(byte[] woven, String to) {
    // COMPUTE_FRAMES: the class name changes, so frames captured against the old name are stale.
    org.objectweb.asm.ClassWriter writer =
        new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_FRAMES) {
          @Override
          protected String getCommonSuperClass(String a, String b) {
            return "java/lang/Object";
          }
        };
    new org.objectweb.asm.ClassReader(woven)
        .accept(
            new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
              @Override
              public void visit(
                  int version, int access, String name, String sig, String sup, String[] itf) {
                super.visit(version, access, to, sig, sup, itf);
              }
            },
            0);
    return writer.toByteArray();
  }

  @Test
  void aConstructorIsWovenWithoutATryCatch() throws Exception {
    // A try/catch around a constructor body is illegal: the super() call cannot be inside one.
    // Weaving a constructor with NO_THROWABLE must still run the hooks and construct the object.
    Hooks.reset();
    byte[] bytes = classBytes(appfixture.Constructed.class);
    MethodWeaver.Plan plan =
        MethodWeaver.Plan.forConstructors(Hooks.class.getName().replace('.', '/'));
    byte[] woven = MethodWeaver.weave(bytes, Collections.singletonList(plan));
    Class<?> wovenType = load("appfixture.Constructed", renamed(woven, "appfixture/Constructed"));

    Object instance = wovenType.getDeclaredConstructor(int.class).newInstance(7);
    assertEquals(7, wovenType.getField("value").getInt(instance), "the constructor must still run");
    assertEquals(1, Hooks.enters);
    assertEquals(1, Hooks.exits);
    assertEquals(0, Hooks.throwables, "a constructor must never be given a catch handler");
  }

  @Test
  void aClassInitializerIsWovenWithoutATryCatchOrBeingSkippable() throws Exception {
    Hooks.reset();
    byte[] bytes = classBytes(appfixture.WithStaticInit.class);
    MethodWeaver.Plan plan =
        MethodWeaver.Plan.forStaticInitializer(Hooks.class.getName().replace('.', '/'));
    byte[] woven = MethodWeaver.weave(bytes, Collections.singletonList(plan));
    Class<?> wovenType =
        load("appfixture.WithStaticInit", renamed(woven, "appfixture/WithStaticInit"));

    // Force initialization: the class initializer must run, and must have run the hooks.
    java.lang.reflect.Field field = wovenType.getField("initialized");
    assertEquals(42, field.getInt(null), "class initialization must complete");
    assertEquals(1, Hooks.enters);
    assertEquals(1, Hooks.exits);
    assertEquals(0, Hooks.throwables, "a class initializer must never be given a catch handler");
  }

  @Test
  void anEnterOnlyPlanEmitsTheEnterCallAndNoExitCall() throws IOException {
    // Asserted on the emitted bytecode, not by running it: the question is which calls the engine
    // emitted for this mode, and that is visible without a loader dance.
    byte[] bytes = classBytes(Target.class);
    String owner = Hooks.class.getName().replace('.', '/');
    byte[] woven =
        MethodWeaver.weave(
            bytes,
            Collections.singletonList(
                MethodWeaver.Plan.forMethod("loop", owner, MethodWeaver.Mode.ENTER_ONLY)));
    String body = callsIn(woven, "loop", "(J)J");
    assertTrue(body.contains(owner + ".hookEnter"), "ENTER_ONLY must emit the enter call:\n" + body);
    assertFalse(body.contains(owner + ".hookExit"), "ENTER_ONLY must not emit the exit call");
    assertFalse(body.contains(owner + ".hookThrowable"), "ENTER_ONLY must not emit a handler");
  }

  /** The method calls of one method, one per line, for asserting which calls were emitted. */
  private static String callsIn(byte[] classFile, String method, String descriptor) {
    final StringBuilder out = new StringBuilder();
    new org.objectweb.asm.ClassReader(classFile)
        .accept(
            new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
              @Override
              public org.objectweb.asm.MethodVisitor visitMethod(
                  int access, String name, String desc, String sig, String[] exceptions) {
                if (!name.equals(method) || !desc.equals(descriptor)) {
                  return null;
                }
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                  @Override
                  public void visitMethodInsn(
                      int opcode, String owner, String n, String d, boolean itf) {
                    out.append(owner).append('.').append(n).append('\n');
                  }
                };
              }
            },
            0);
    return out.toString();
  }
}
