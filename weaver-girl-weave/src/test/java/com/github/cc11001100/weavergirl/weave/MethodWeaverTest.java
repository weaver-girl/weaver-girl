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
    /** The class constant a class-identity enter/exit/throwable received. */
    static Class<?> identityClass;
    /** The class name a name-identity enter/exit/throwable received. */
    static String identityName;

    public static void hookEnter() {
      enters++;
    }

    public static void hookExit() {
      exits++;
    }

    public static void hookThrowable(Throwable thrown) {
      throwables++;
    }

    // Signatures the engine emits for the protocols that carry method identity.
    public static Object methodEnter(
        String c, String m, String d, Object target, Object[] args) {
      enters++;
      identityName = c;
      return null;
    }

    /** The class-identity enter: the engine emits this shape for a woven application method. */
    public static Object methodEnter(
        Class<?> c, String m, String d, Object target, Object[] args) {
      enters++;
      identityClass = c;
      return null;
    }

    /** Default skip check: nothing this test's hooks return asks for a skip. */
    public static boolean hookSkipCheck(Object carried) {
      return false;
    }

    public static Object[] methodExit(
        Object carried, String c, Throwable thrown, Object returned, String m, String d) {
      exits++;
      return new Object[] {thrown, returned};
    }

    /** The class-identity exit: same arity, the class constant in the name's position. */
    public static Object[] methodExit(
        Object carried, Class<?> c, Throwable thrown, Object returned, String m, String d) {
      exits++;
      identityClass = c;
      return new Object[] {thrown, returned};
    }

    public static Throwable methodThrowable(
        Object carried, Throwable thrown, String c, String m, String d) {
      throwables++;
      return thrown;
    }

    /** The class-identity throwable hook. */
    public static Throwable methodThrowable(
        Object carried, Throwable thrown, Class<?> c, String m, String d) {
      throwables++;
      identityClass = c;
      return thrown;
    }

    /** The catch protocol's class-identity handler: {@code [throwable, value]}. */
    static int catchCalls;

    public static Object[] catchHook(
        Class<?> c, String m, String d, Throwable thrown) {
      catchCalls++;
      identityClass = c;
      return new Object[] {thrown, null};
    }

    /** The constructor / class-initializer pair: enter(className), exitOnly(carried). */
    public static Object methodEnterOnly(String c) {
      enters++;
      return null;
    }

    public static void methodExitOnly(Object carried) {
      exits++;
    }

    /** The constructor variant: exit also receives the declaring class name. */
    public static void constructorExitOnly(Object carried, String className) {
      exits++;
    }

    /** The class-initializer pair: enter(className), exit(className). */
    public static Object staticInitEnterOnly(String className) {
      enters++;
      return null;
    }

    public static void staticInitExitOnly(Object carried) {
      exits++;
    }

    static void reset() {
      enters = 0;
      exits = 0;
      throwables = 0;
      identityClass = null;
      identityName = null;
      catchCalls = 0;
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
    String originalName = MethodWeaverTest.class.getName().replace('.', '/') + "$Target";
    Class<?> wovenType =
        load(originalName.replace('/', '.'), renamed(woven, originalName, true));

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
    String originalName = MethodWeaverTest.class.getName().replace('.', '/') + "$Target";
    Class<?> wovenType =
        load(originalName.replace('/', '.'), renamed(woven, originalName, true));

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
    String originalName = MethodWeaverTest.class.getName().replace('.', '/') + "$Target";
    Class<?> wovenType =
        load(originalName.replace('/', '.'), renamed(woven, originalName, true));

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
    String originalName = MethodWeaverTest.class.getName().replace('.', '/') + "$Target";
    Class<?> wovenType =
        load(originalName.replace('/', '.'), renamed(woven, originalName, true));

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
  void theClassIdentityFormHandsTheHookTheWovenClassItself() throws Exception {
    Hooks.reset();
    byte[] bytes = classBytes(Target.class);
    byte[] woven =
        MethodWeaver.weave(
            bytes,
            java.util.Collections.singletonList(
                new MethodWeaver.Plan(
                    "loop",
                    null,
                    Hooks.class.getName().replace('.', '/'),
                    MethodWeaver.Mode.CARRY,
                    new MethodWeaver.HookNames(
                        "methodEnter", "methodExit", "methodThrowable",
                        MethodWeaver.SKIP_CHECK, MethodWeaver.IDENTITY_CLASS))));
    String originalName = MethodWeaverTest.class.getName().replace('.', '/') + "$Target";
    Class<?> wovenType =
        load(originalName.replace('/', '.'), renamed(woven, originalName, true));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    wovenType.getMethod("loop", long.class).invoke(instance, 3L);

    // The hook must receive the class the method actually runs in, as an ldc constant, not a name
    // it has to resolve. The two are not interchangeable: a generated or isolated class has no
    // name a class loader could resolve — and resolving it cost ~165 ns per call.
    assertSame(wovenType, Hooks.identityClass, "the enter hook receives the woven class itself");
    assertNull(Hooks.identityName, "the class-identity form never passes a name");
    assertEquals(1, Hooks.enters);
    assertEquals(1, Hooks.exits, "the class-identity exit hook is reached and receives the class");
  }

  @Test
  void theNameIdentityFormStillResolvesFromItsName() throws Exception {
    Hooks.reset();
    byte[] bytes = classBytes(Target.class);
    byte[] woven =
        MethodWeaver.weave(
            bytes,
            java.util.Collections.singletonList(
                new MethodWeaver.Plan(
                    "loop",
                    null,
                    Hooks.class.getName().replace('.', '/'),
                    MethodWeaver.Mode.CARRY,
                    new MethodWeaver.HookNames("methodEnter", "methodExit", "methodThrowable"))));
    String originalName = MethodWeaverTest.class.getName().replace('.', '/') + "$Target";
    Class<?> wovenType =
        load(originalName.replace('/', '.'), renamed(woven, originalName, true));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    wovenType.getMethod("loop", long.class).invoke(instance, 3L);

    // A custom holder that only offers the name signatures keeps working unchanged: the default
    // identity form must stay the name, so this is the compatibility half of the same switch.
    assertEquals(originalName, Hooks.identityName, "the name form passes the internal name");
    assertNull(Hooks.identityClass, "the name form passes no class");
    assertEquals(1, Hooks.enters);
    assertEquals(1, Hooks.exits);
  }

  @Test
  void theCatchIdentityFormHandsTheHandlerTheWovenClass() throws Exception {
    Hooks.reset();
    byte[] bytes = classBytes(Target.class);
    byte[] woven =
        MethodWeaver.weave(
            bytes,
            java.util.Collections.singletonList(
                new MethodWeaver.Plan(
                    "boomOnNegative",
                    null,
                    Hooks.class.getName().replace('.', '/'),
                    MethodWeaver.Mode.CATCH,
                    new MethodWeaver.HookNames(
                        "unusedEnter", "unusedExit", "catchHook",
                        MethodWeaver.SKIP_CHECK, MethodWeaver.IDENTITY_CLASS))));
    String originalName = MethodWeaverTest.class.getName().replace('.', '/') + "$Target";
    Class<?> wovenType =
        load(originalName.replace('/', '.'), renamed(woven, originalName, true));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    assertThrows(
        java.lang.reflect.InvocationTargetException.class,
        () -> wovenType.getMethod("boomOnNegative", int.class).invoke(instance, -1));

    assertSame(wovenType, Hooks.identityClass, "the catch handler receives the woven class itself");
    assertEquals(1, Hooks.catchCalls);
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
    // The identity-carrying trio: these tests exercise the same protocol the production hooks use.
    return new MethodWeaver.Plan(
        methodName,
        null,
        Hooks.class.getName().replace('.', '/'),
        MethodWeaver.Mode.CARRY,
        new MethodWeaver.HookNames("methodEnter", "methodExit", "methodThrowable"));
  }

  /**
   * Renames the woven class so it can be defined beside the original. This is test scaffolding
   * (the engine weaves in place, as the agent does); it only rewrites the class name.
   */
  private static byte[] renamed(byte[] woven, String to) {
    return renamed(woven, to, false);
  }

  /**
   * Renames the class. {@code keepName} is for the CARRY path, whose handler frame names the
   * receiver's class: renaming would leave a frame that describes a class the method does not
   * belong to, and the verifier rejects it.
   */
  private static byte[] renamed(byte[] woven, String to, boolean keepName) {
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
                super.visit(version, access, keepName ? name : to, sig, sup, itf);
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
        new MethodWeaver.Plan(
            "<init>", null, Hooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.NO_THROWABLE,
            new MethodWeaver.HookNames("methodEnter", "constructorExitOnly", "unusedThrowable"));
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
        new MethodWeaver.Plan(
            "<clinit>", null, Hooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.NO_THROWABLE,
            new MethodWeaver.HookNames("staticInitEnterOnly", "staticInitExitOnly", "unusedThrowable"));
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
                new MethodWeaver.Plan(
            "loop", null, owner, MethodWeaver.Mode.ENTER_ONLY,
            new MethodWeaver.HookNames("hookEnter", "unusedExit", "unusedThrowable"))));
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

  /** Hooks for the argument-rewrite tests: each leaves a changed array behind. */
  public static final class RewriteHooks {
    public static void rewriteArguments(String c, String m, String d, Object[] arguments) {
      if (arguments.length > 0) {
        arguments[0] = rewritten(arguments[0]);
      }
    }

    private static Object args0(Object original) {
      return original;
    }

    private static Object rewritten(Object original) {
      if (original instanceof Integer) {
        return (Integer) original + 100;
      }
      if (original instanceof String) {
        return original + "-changed";
      }
      if (original instanceof Long) {
        return (Long) original + 1000L;
      }
      if (original instanceof Byte) {
        return (byte) ((Byte) original + 100);
      }
      return original;
    }
  }

  @Test
  void argumentRewriteComposesWithACarryProtocolThatStillRunsItsExitHook() throws Exception {
    // Reactor's subscribe is the real-world shape: an ARGUMENT_REWRITE definition (context
    // propagation) and a CARRY definition (timing) select the same method, so the planner folds
    // them into one rewrite plan whose follow-on is the carry protocol. The weave must run the
    // rewrite, the carry enter, AND the carry exit: the exit used to be emitted from the outer
    // rewrite plan (whose hook name is the engine's no-op placeholder), so the woven method had an
    // enter and no exit — a timing hook then never started or finished, and every nested call
    // silently published nothing.
    byte[] bytes = classBytes(appfixture.RewriteTarget.class);
    MethodWeaver.Plan rewrite =
        new MethodWeaver.Plan(
            "echoRef", null, RewriteHooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.REWRITE_ARGUMENTS,
            new MethodWeaver.HookNames("rewriteArguments", "unusedExit", "unusedThrowable"));
    MethodWeaver.Plan carry =
        new MethodWeaver.Plan(
            "echoRef", null, Hooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.CARRY,
            new MethodWeaver.HookNames("methodEnter", "methodExit", "methodThrowable"));
    MethodWeaver.Plan composed =
        new MethodWeaver.Plan(
            "echoRef", null, rewrite.hookOwner(), MethodWeaver.Mode.REWRITE_ARGUMENTS,
            rewrite.hookNames(), carry);
    byte[] woven = MethodWeaver.weave(bytes, Collections.singletonList(composed));
    Class<?> wovenType = load("appfixture.RewriteComposed", renamed(woven, "appfixture/RewriteComposed"));

    Hooks.reset();
    Object instance = wovenType.getDeclaredConstructor().newInstance();
    String result = (String) wovenType.getMethod("echoRef", String.class).invoke(instance, "x");

    assertEquals("x-changed", result, "the rewrite must still reach the body");
    assertEquals(1, Hooks.enters, "the composed carry enter must run");
    assertEquals(1, Hooks.exits, "the composed carry exit must run; it used to be lost");
  }

  @Test
  void aComposedCarryProtocolAlsoSeesAThrownBody() throws Exception {
    byte[] bytes = classBytes(appfixture.ThrowingShapes.class);
    MethodWeaver.Plan rewrite =
        new MethodWeaver.Plan(
            "boomVoid", null, RewriteHooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.REWRITE_ARGUMENTS,
            new MethodWeaver.HookNames("rewriteArguments", "unusedExit", "unusedThrowable"));
    MethodWeaver.Plan carry =
        new MethodWeaver.Plan(
            "boomVoid", null, Hooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.CARRY,
            new MethodWeaver.HookNames("methodEnter", "methodExit", "methodThrowable"));
    MethodWeaver.Plan composed =
        new MethodWeaver.Plan(
            "boomVoid", null, rewrite.hookOwner(), MethodWeaver.Mode.REWRITE_ARGUMENTS,
            rewrite.hookNames(), carry);
    byte[] woven = MethodWeaver.weave(bytes, Collections.singletonList(composed));
    Class<?> wovenType = load("appfixture.ComposedThrow", renamed(woven, "appfixture/ComposedThrow"));

    Hooks.reset();
    try {
      wovenType.getMethod("boomVoid").invoke(wovenType.getDeclaredConstructor().newInstance());
    } catch (java.lang.reflect.InvocationTargetException expected) {
      // The body threw, as it must.
    }
    assertEquals(1, Hooks.throwables, "the composed carry throwable hook must run");
  }

  @Test
  void argumentRewriteReplacesPrimitiveAndReferenceArguments() throws Exception {
    // The engine must box every argument, hand the hook a writable Object[], and unbox the result
    // back into the parameter slots. A failure here shows up as the body seeing the original value.
    byte[] bytes = classBytes(appfixture.RewriteTarget.class);
    MethodWeaver.Plan plan =
        new MethodWeaver.Plan(
            "echoInt", null, RewriteHooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.REWRITE_ARGUMENTS,
            new MethodWeaver.HookNames("rewriteArguments", "unusedExit", "unusedThrowable"));
    byte[] woven =
        MethodWeaver.weave(bytes, Collections.singletonList(plan));
    Class<?> wovenType = load("appfixture.RewriteInt", renamed(woven, "appfixture/RewriteInt"));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    int result = (int) wovenType.getMethod("echoInt", int.class).invoke(instance, 5);
    assertEquals(105, result, "the rewritten int must reach the body");
  }

  @Test
  void argumentRewriteReplacesAReferenceArgument() throws Exception {
    byte[] bytes = classBytes(appfixture.RewriteTarget.class);
    MethodWeaver.Plan plan =
        new MethodWeaver.Plan(
            "echoRef", null, RewriteHooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.REWRITE_ARGUMENTS,
            new MethodWeaver.HookNames("rewriteArguments", "unusedExit", "unusedThrowable"));
    byte[] woven = MethodWeaver.weave(bytes, Collections.singletonList(plan));
    Class<?> wovenType = load("appfixture.RewriteRef", renamed(woven, "appfixture/RewriteRef"));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    String result = (String) wovenType.getMethod("echoRef", String.class).invoke(instance, "x");
    assertEquals("x-changed", result, "the rewritten reference must reach the body");
  }

  @Test
  void argumentRewriteHandlesMixedWidthArguments() throws Exception {
    // long + String + boolean exercises a two-slot argument followed by a reference and a narrow
    // primitive: the slot arithmetic for boxing and write-back has to stay aligned across both.
    byte[] bytes = classBytes(appfixture.RewriteTarget.class);
    MethodWeaver.Plan plan =
        new MethodWeaver.Plan(
            "echoMixed", null, RewriteHooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.REWRITE_ARGUMENTS,
            new MethodWeaver.HookNames("rewriteArguments", "unusedExit", "unusedThrowable"));
    byte[] woven = MethodWeaver.weave(bytes, Collections.singletonList(plan));
    Class<?> wovenType = load("appfixture.RewriteMixed", renamed(woven, "appfixture/RewriteMixed"));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    long result =
        (long)
            wovenType
                .getMethod("echoMixed", long.class, String.class, boolean.class)
                .invoke(instance, 0L, "t", true);
    assertTrue(result >= 1000L, "the rewritten long must reach the body, result=" + result);
  }

  @Test
  void argumentRewriteHandlesEveryPrimitiveSort() throws Exception {
    // byte/char/short/float/double each take a distinct boxing and unboxing branch; a rewrite that
    // covered only int/long/boolean would leave five branches — exactly the gap that pushed the
    // module's branch ratio under its floor — and silently pass the narrow sorts through unboxed.
    byte[] bytes = classBytes(appfixture.RewriteTarget.class);
    MethodWeaver.Plan plan =
        new MethodWeaver.Plan(
            "echoAllPrimitives", null, RewriteHooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.REWRITE_ARGUMENTS,
            new MethodWeaver.HookNames("rewriteArguments", "unusedExit", "unusedThrowable"));
    byte[] woven = MethodWeaver.weave(bytes, Collections.singletonList(plan));
    Class<?> wovenType =
        load("appfixture.RewriteAll", renamed(woven, "appfixture/RewriteAll"));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    double result =
        (double)
            wovenType
                .getMethod(
                    "echoAllPrimitives",
                    byte.class, char.class, short.class, float.class, double.class,
                    boolean.class, int.class)
                .invoke(instance, (byte) 1, 'a', (short) 2, 3.5f, 4.5d, true, 6);
    assertEquals(
        215.0d,
        result,
        "every parameter must reach the body: the byte is rewritten to 101, the rest pass through"
            + " (101 + 'a' 97 + 2 + 3.5 + 4.5 + 1 + 6)");
  }

  /** Hooks for the catch tests: one replaces the exception, one swallows it. */
  public static final class CatchHooks {
    static volatile boolean swallow;

    public static Object[] hookThrowable(
        String className, String methodName, String descriptor, Throwable thrown) {
      return swallow
          ? new Object[] {null, null}
          : new Object[] {new IllegalStateException("replaced: " + thrown.getMessage()), null};
    }
  }

  @Test
  void catchModeCanReplaceTheThrownException() throws Exception {
    CatchHooks.swallow = false;
    byte[] bytes = classBytes(Target.class);
    MethodWeaver.Plan plan =
        new MethodWeaver.Plan(
            "boomOnNegative", null, CatchHooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.CATCH,
            new MethodWeaver.HookNames("unusedEnter", "unusedExit", "hookThrowable"));
    byte[] woven = MethodWeaver.weave(bytes, Collections.singletonList(plan));
    Class<?> wovenType = load("weave.target.CatchReplaced", renamed(woven, "weave/target/CatchReplaced"));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    java.lang.reflect.InvocationTargetException thrown =
        assertThrows(
            java.lang.reflect.InvocationTargetException.class,
            () -> wovenType.getMethod("boomOnNegative", int.class).invoke(instance, -1));
    assertEquals(
        "replaced: negative",
        thrown.getCause().getMessage(),
        "the hook's replacement exception must be thrown instead of the original");
  }

  @Test
  void catchModeCanSwallowTheExceptionAndReturnTheDefaultValue() throws Exception {
    CatchHooks.swallow = true;
    byte[] bytes = classBytes(Target.class);
    MethodWeaver.Plan plan =
        new MethodWeaver.Plan(
            "boomOnNegative", null, CatchHooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.CATCH,
            new MethodWeaver.HookNames("unusedEnter", "unusedExit", "hookThrowable"));
    byte[] woven = MethodWeaver.weave(bytes, Collections.singletonList(plan));
    Class<?> wovenType = load("weave.target.CatchSwallowed", renamed(woven, "weave/target/CatchSwallowed"));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    int result = (int) wovenType.getMethod("boomOnNegative", int.class).invoke(instance, -1);
    assertEquals(0, result, "a swallowed exception must let the method return its default value");

    // A normal return must be untouched by the catch protocol.
    assertEquals(
        6, (int) wovenType.getMethod("boomOnNegative", int.class).invoke(instance, 5));
  }

  @Test
  void catchModeReturnsTheDefaultForEveryReturnShape() throws Exception {
    CatchHooks.swallow = true;
    byte[] bytes = classBytes(appfixture.ThrowingShapes.class);
    String owner = CatchHooks.class.getName().replace('.', '/');
    byte[] woven =
        MethodWeaver.weave(
            bytes,
            Collections.singletonList(new MethodWeaver.Plan(
            "boomString", null, owner, MethodWeaver.Mode.CATCH,
            new MethodWeaver.HookNames("unusedEnter", "unusedExit", "hookThrowable"))));
    Class<?> wovenType =
        load("appfixture.ThrowingShapes", renamed(woven, "appfixture/ThrowingShapes"));
    Object instance = wovenType.getDeclaredConstructor().newInstance();
    assertNull(
        wovenType.getMethod("boomString").invoke(instance),
        "a reference return type must default to null when the exception is swallowed");

    // A long return goes through the wide-slot default (LCONST_0 / LRETURN), and a void return
    // through the empty one; both matter because a default written for the wrong width fails
    // verification the first time the catch path actually fires.
    byte[] longWoven =
        MethodWeaver.weave(
            bytes,
            Collections.singletonList(new MethodWeaver.Plan(
            "boomLong", null, owner, MethodWeaver.Mode.CATCH,
            new MethodWeaver.HookNames("unusedEnter", "unusedExit", "hookThrowable"))));
    Class<?> longType =
        load("appfixture.BoomLong", renamed(longWoven, "appfixture/BoomLong"));
    Object longInstance = longType.getDeclaredConstructor().newInstance();
    assertEquals(
        0L,
        (long) longType.getMethod("boomLong").invoke(longInstance),
        "a long return must default to zero when the exception is swallowed");

    byte[] voidWoven =
        MethodWeaver.weave(
            bytes,
            Collections.singletonList(new MethodWeaver.Plan(
            "boomVoid", null, owner, MethodWeaver.Mode.CATCH,
            new MethodWeaver.HookNames("unusedEnter", "unusedExit", "hookThrowable"))));
    Class<?> voidType =
        load("appfixture.BoomVoid", renamed(voidWoven, "appfixture/BoomVoid"));
    Object voidInstance = voidType.getDeclaredConstructor().newInstance();
    voidType.getMethod("boomVoid").invoke(voidInstance);
  }

  /** Accessor hooks: the write is replaced on entry, the read on exit. */
  public static final class FieldHooks {
    public static Object fieldEnter(
        String c, String m, String d, Object[] arguments, Object target) {
      if (arguments.length > 0 && arguments[0] instanceof Integer) {
        arguments[0] = (Integer) arguments[0] + 10;
      }
      return null;
    }

    public static Object fieldExit(
        Object carried, Object returned, String className, String methodName) {
      return returned instanceof Integer ? (Integer) returned + 100 : returned;
    }
  }

  @Test
  void aFieldSetterIsGivenTheRewrittenValueOnEntry() throws Exception {
    byte[] bytes = classBytes(appfixture.FieldTarget.class);
    MethodWeaver.Plan plan =
        new MethodWeaver.Plan(
            "setValue", null, FieldHooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.FIELD_ACCESSOR,
            new MethodWeaver.HookNames("fieldEnter", "fieldExit", "unusedThrowable"));
    byte[] woven = MethodWeaver.weave(bytes, Collections.singletonList(plan));
    // Defined under the fixture's own name in a private loader: the woven class references its own
    // field by the original name, so renaming the class would break the getfield.
    Class<?> wovenType = load("appfixture.FieldTarget", woven);

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    wovenType.getMethod("setValue", int.class).invoke(instance, 5);
    // The stored value must be the rewritten one, visible through the (unwoven) getter.
    assertEquals(
        15, (int) wovenType.getMethod("getValue").invoke(instance), "the write must be rewritten");
  }

  @Test
  void aFieldGetterReturnIsReplacedOnExit() throws Exception {
    byte[] bytes = classBytes(appfixture.FieldTarget.class);
    MethodWeaver.Plan plan =
        new MethodWeaver.Plan(
            "getValue", null, FieldHooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.FIELD_ACCESSOR,
            new MethodWeaver.HookNames("fieldEnter", "fieldExit", "unusedThrowable"));
    byte[] woven = MethodWeaver.weave(bytes, Collections.singletonList(plan));
    Class<?> wovenType = load("appfixture.FieldTarget", woven);

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    wovenType.getMethod("setValue", int.class).invoke(instance, 5);
    assertEquals(
        105,
        (int) wovenType.getMethod("getValue").invoke(instance),
        "the read must be replaced by the hook");
  }

  /** Hooks for the skip test: enter always asks for a skip. */
  public static final class SkipHooks {
    public static final StringBuilder bodyRuns = new StringBuilder();

    public static Object hookEnter(String c, String m, String d, Object t, Object[] a) {
      return "SKIP"; // a value the skip check recognises
    }

    public static boolean hookSkipCheck(Object carried) {
      return "SKIP".equals(carried);
    }

    public static Object[] hookExit(
        Object carried, String c, Throwable th, Object ret, String m, String d) {
      return new Object[] {null, "skipped-result"};
    }

    public static void hookThrowable(
        Object carried, Throwable th, String c, String m, String d) {}
  }

  @Test
  void aSkipSignalJumpsPastTheBodyAndReturnsTheHooksValue() throws Exception {
    // The engine has no skipOn annotation; it asks the holder to classify the enter result. A true
    // answer must leave the body unexecuted — not merely overwrite what the body returned, which is
    // what a hook that guards a side effect (@DenyAll, a cache hit) actually needs.
    SkipHooks.bodyRuns.setLength(0);
    byte[] bytes = classBytes(appfixture.SkipBody.class);
    MethodWeaver.Plan plan =
        new MethodWeaver.Plan(
            "work", null, SkipHooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.CARRY,
            new MethodWeaver.HookNames("hookEnter", "hookExit", "hookThrowable", "hookSkipCheck"));
    byte[] woven = MethodWeaver.weave(bytes, Collections.singletonList(plan));
    Class<?> wovenType = load("appfixture.SkipBody", renamed(woven, "appfixture/SkipBody"));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    String result = (String) wovenType.getMethod("work", String.class).invoke(instance, "x");
    assertEquals("skipped-result", result, "the hook's value must be returned");
    assertEquals(0, SkipHooks.bodyRuns.length(), "the body must not have run");
  }

  @Test
  void aFalseSkipCheckLetsTheBodyRunNormally() throws Exception {
    // The same weaving, with the check answering false: this is the every-call path, and it must
    // still compute the method's real result.
    Hooks.reset();
    byte[] bytes = classBytes(appfixture.SkipBody.class);
    MethodWeaver.Plan plan =
        new MethodWeaver.Plan(
            "work", null, Hooks.class.getName().replace('.', '/'),
            MethodWeaver.Mode.CARRY,
            new MethodWeaver.HookNames("methodEnter", "methodExit", "methodThrowable",
                "hookSkipCheck"));
    byte[] woven = MethodWeaver.weave(bytes, Collections.singletonList(plan));
    Class<?> wovenType = load("appfixture.SkipBody", renamed(woven, "appfixture/SkipBody"));

    Object instance = wovenType.getDeclaredConstructor().newInstance();
    assertEquals("real:x", wovenType.getMethod("work", String.class).invoke(instance, "x"));
  }

  @Test
  void aWildcardPlanDoesNotWeaveTheProcessEntryPoint() throws Exception {
    byte[] bytes = classBytes(appfixture.MainHost.class);
    String hookOwner = Hooks.class.getName().replace('.', '/');
    // A wildcard plan (no method name) would otherwise select main(String[]). The constructor is
    // still woven by it (a constructor hook is legitimate), so the assertion is on main's code,
    // not on the whole file.
    byte[] woven =
        MethodWeaver.weave(
            bytes,
            java.util.Collections.singletonList(MethodWeaver.Plan.forMethod(null, hookOwner)));
    java.util.List<String> callsInMain = new java.util.ArrayList<>();
    new org.objectweb.asm.ClassReader(woven)
        .accept(
            new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
              @Override
              public org.objectweb.asm.MethodVisitor visitMethod(
                  int access, String name, String descriptor, String sig, String[] ex) {
                if (!"main".equals(name)) {
                  return null;
                }
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                  @Override
                  public void visitMethodInsn(
                      int op, String owner, String n, String d, boolean itf) {
                    callsInMain.add(owner + "#" + n);
                  }
                };
              }
            },
            0);
    assertFalse(
        callsInMain.contains(hookOwner + "#hookEnter"),
        "a wildcard plan must not weave static void main(String[]): " + callsInMain);
  }

  @Test
  void anExplicitPlanStillWeavesTheProcessEntryPoint() throws Exception {
    byte[] bytes = classBytes(appfixture.MainHost.class);
    byte[] woven =
        MethodWeaver.weave(
            bytes,
            java.util.Collections.singletonList(
                MethodWeaver.Plan.forMethod("main", Hooks.class.getName().replace('.', '/'))));
    assertNotEquals(
        bytes.length, woven.length, "a plan naming main explicitly is honoured");
  }

  @Test
  void aWildcardPlanDoesNotSelectAGeneratedType() throws Exception {
    assertTrue(SelfTransformer.isGeneratedType("com/example/Foo$$Lambda$1"));
    assertTrue(SelfTransformer.isGeneratedType("com/example/Foo$$EnhancerByCGLIB$$1"));
    assertFalse(SelfTransformer.isGeneratedType("com/example/OrderService"));
  }
}
