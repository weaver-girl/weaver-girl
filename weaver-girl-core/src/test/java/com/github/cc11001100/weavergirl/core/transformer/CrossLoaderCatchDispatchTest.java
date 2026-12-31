package com.github.cc11001100.weavergirl.core.transformer;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.interceptor.CatchInterceptor;
import com.github.cc11001100.weavergirl.api.interceptor.CatchInvocation;
import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.CatchPointcut;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.sampling.SamplingController;
import com.github.cc11001100.weavergirl.weave.SelfTransformer;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * End-to-end proof that two isolated loaders defining the same class name each dispatch against
 * <em>their own</em> class.
 *
 * <p>Before the engine keyed its woven-class record by (loader, name), the second weave replaced
 * the first. The carry and catch hooks pass the class as a constant, so the dispatch itself was
 * right — but everything that resolves the woven class from its name (a constructor, a class
 * initializer, a field accessor, and the {@code SelfWeaveHooks.loadClass} fallback) got whichever
 * loader was woven last. This test calls a woven method through a class the isolated loader
 * defined and asserts the catch interceptor sees that loader's class.
 */
class CrossLoaderCatchDispatchTest {

  private static Instrumentation instrumentation;

  @BeforeAll
  static void attach() throws Exception {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable failure) {
      System.out.println("CROSS-LOADER-ATTACH-FAILED " + failure);
      instrumentation = null;
    }
    Assumptions.assumeTrue(instrumentation != null, "Byte Buddy attach unavailable");
  }

  private DefaultInterceptorRegistry registry;

  @BeforeEach
  void setUp() {
    registry = new DefaultInterceptorRegistry();
    InterceptorHolder.setRegistry(registry);
    SamplingController.getInstance().setSamplingRate(1);
    SamplingController.getInstance().resetCounter();
    com.github.cc11001100.weavergirl.core.switches.GlobalInterceptionSwitch.setEnabled(
        true, "test");
  }

  @AfterEach
  void tearDown() {
    InterceptorHolder.setRegistry(null);
    SamplingController.getInstance().setSamplingRate(1);
    SamplingController.getInstance().resetCounter();
    com.github.cc11001100.weavergirl.core.switches.GlobalInterceptionSwitch.setEnabled(
        true, "test");
  }

  @Test
  void eachLoadersThrowDispatchesAgainstItsOwnClass() throws Exception {
    byte[] bytes = bytesOf("com/example/identity/ThrowingTarget");
    Class<?> firstType = new DefiningLoader(bytes).defineTarget();
    Class<?> secondType = new DefiningLoader(bytes).defineTarget();
    ClassLoader first = firstType.getClassLoader();
    ClassLoader second = secondType.getClassLoader();

    List<ClassLoader> seenLoaders = new CopyOnWriteArrayList<>();
    registry.register(
        new InterceptorDefinition(
            "cross-loader-catch",
            new Pointcut(ClassMatcher.byName("com.example.identity.ThrowingTarget"), MethodMatcher.any()),
            new AbstractCatchInterceptor() {
              @Override
              public void onCatch(CatchInvocation invocation) {
                // The invocation's target class is the woven class constant: the class the
                // method's own loader defined, not the other loader's.
                seenLoaders.add(
                    invocation.getTargetClass() == null
                        ? null
                        : invocation.getTargetClass().getClassLoader());
              }

              @Override
              public CatchPointcut[] catchPointcuts() {
                return new CatchPointcut[] {
                  CatchPointcut.inClass(ClassMatcher.any(), IllegalStateException.class)
                };
              }
            },
            0,
            InterceptorDefinition.AdviceMode.CATCH,
            false,
            null,
            IllegalStateException.class.getName()));

    WeaverTransformer transformer = new WeaverTransformer(registry);
    transformer.install(instrumentation, true);
    try {
      Throwable firstThrown = invokeBoom(firstType);
      Throwable secondThrown = invokeBoom(secondType);
      assertNotNull(firstThrown, "the woven call must still throw the target's exception");
      assertNotNull(secondThrown);
      assertEquals(
          2,
          seenLoaders.size(),
          "one dispatch per woven call, each against its own class: " + seenLoaders);
      assertSame(
          first,
          seenLoaders.get(0),
          "the first loader's call must dispatch against its own class");
      assertSame(
          second,
          seenLoaders.get(1),
          "the second loader's call must dispatch against its own class");
    } finally {
      transformer.unweave();
    }
  }

  @Test
  void theWovenRecordAnswersBothLoadersAtOnce() throws Exception {
    byte[] bytes = bytesOf("com/example/identity/ThrowingTarget");
    Class<?> firstType = new DefiningLoader(bytes).defineTarget();
    Class<?> secondType = new DefiningLoader(bytes).defineTarget();
    ClassLoader first = firstType.getClassLoader();
    ClassLoader second = secondType.getClassLoader();

    registry.register(
        new InterceptorDefinition(
            "cross-loader-record",
            new Pointcut(ClassMatcher.byName("com.example.identity.ThrowingTarget"), MethodMatcher.any()),
            new AbstractCatchInterceptor() {
              @Override
              public void onCatch(CatchInvocation invocation) {
                // nothing: the test only needs the weave to be recorded
              }

              @Override
              public CatchPointcut[] catchPointcuts() {
                return new CatchPointcut[] {
                  CatchPointcut.inClass(ClassMatcher.any(), IllegalStateException.class)
                };
              }
            },
            0,
            InterceptorDefinition.AdviceMode.CATCH,
            false,
            null,
            IllegalStateException.class.getName()));

    WeaverTransformer transformer = new WeaverTransformer(registry);
    transformer.install(instrumentation, true);
    try {
      invokeBoom(firstType);
      invokeBoom(secondType);
      Class<?> fromFirst =
          SelfTransformer.wovenClass(first, "com/example/identity/ThrowingTarget");
      Class<?> fromSecond =
          SelfTransformer.wovenClass(second, "com/example/identity/ThrowingTarget");
      assertNotNull(fromFirst, "the first loader's woven class must still be recorded");
      assertNotNull(fromSecond, "the second loader's woven class must still be recorded");
      assertNotSame(fromFirst, fromSecond);
      assertSame(first, fromFirst.getClassLoader());
      assertSame(second, fromSecond.getClassLoader());
      assertTrue(SelfTransformer.isWoven(fromFirst));
      assertTrue(SelfTransformer.isWoven(fromSecond));
    } finally {
      transformer.unweave();
    }
  }

  /** A loader of its own that answers class-file reads from the bytes it was given. */
  private static final class DefiningLoader extends URLClassLoader {
    private final byte[] bytes;

    DefiningLoader(byte[] bytes) {
      // The parent is the test's own loader so the woven advice's helper classes resolve; the
      // target itself is defined here anyway, giving each loader its own distinct Class.
      super(new URL[0], CrossLoaderCatchDispatchTest.class.getClassLoader());
      this.bytes = bytes;
    }

    Class<?> defineTarget() {
      return defineClass("com.example.identity.ThrowingTarget", bytes, 0, bytes.length);
    }

    @Override
    public InputStream getResourceAsStream(String name) {
      if ("com/example/identity/ThrowingTarget.class".equals(name)) {
        return new java.io.ByteArrayInputStream(bytes);
      }
      return null;
    }
  }

  private static byte[] bytesOf(String internalName) throws Exception {
    try (InputStream in =
        com.example.identity.ThrowingTarget.class
            .getClassLoader()
            .getResourceAsStream(internalName + ".class")) {
      assertNotNull(in);
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    }
  }

  /** Instantiates the isolated loader's class and calls {@code boom}, returning the thrown error. */
  private static Throwable invokeBoom(Class<?> target) throws Exception {
    Object instance = target.getDeclaredConstructor().newInstance();
    try {
      target.getMethod("boom").invoke(instance);
      return null;
    } catch (java.lang.reflect.InvocationTargetException wrapped) {
      return wrapped.getCause();
    }
  }

  private abstract static class AbstractCatchInterceptor implements Interceptor, CatchInterceptor {}
}
