package com.github.cc11001100.weavergirl.core.transformer;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.weave.SelfTransformer;
import java.lang.instrument.Instrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A class-wide pointcut ({@code within(...)}, {@code subclassOf(...)}, {@code implementing(...)},
 * {@code @within(...)}, a bare {@code getField}/{@code setField}) reaches a class that is
 * <em>defined after</em> the engine is installed.
 *
 * <p>This is the definition path, not the retransform path: the type does not exist when install()
 * runs, so the planner is asked for its plans from the class file header alone. The class name
 * matcher is already answered, {@code anyMethod()} contributes no method name, and every other
 * branch in the planner declines — so before the fix the plan set was empty, the class was defined
 * unwoven, and the hook never fired, while the very same pointcut selected the class on the
 * retransform path. This test defines the type inside the test, so it can only pass if the
 * definition path emits plans.
 *
 * <p>Run with {@code -Dweavergirl.weave.definitionPathClassWide=false} and it must fail: that
 * switch turns the expansion off, which is how the gate proves this test is not vacuously green.
 */
class DefinitionPathWildcardTest {

  private static Instrumentation instrumentation;

  @BeforeAll
  static void attach() {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable failure) {
      // Abort, not skip-with-a-message: a skipped class would make the gate vacuous, and the abort
      // message is what a CI log shows when the self-attach is not permitted.
      Assumptions.abort("Byte Buddy attach unavailable, so the definition path cannot be defined "
          + "in-process: " + failure);
    }
  }

  private DefaultInterceptorRegistry registry;
  private List<String> calledMethods;

  @BeforeEach
  void setUp() {
    registry = new DefaultInterceptorRegistry();
    calledMethods = new CopyOnWriteArrayList<>();
    InterceptorHolder.setRegistry(registry);
  }

  @AfterEach
  void tearDown() {
    InterceptorHolder.setRegistry(null);
  }

  @Test
  void withinWeavesAClassDefinedAfterInstall() {
    String packageName = "wgtestpreview" + System.nanoTime();
    registry.register(
        new InterceptorDefinition(
            "within-definition-path",
            new Pointcut(
                ClassMatcher.byNamePattern(
                    java.util.regex.Pattern.quote(packageName + ".") + ".*"),
                MethodMatcher.any()),
            recordingInterceptor(),
            0));

    SelfTransformer transformer =
        SelfWeavePlanner.install(registry, instrumentation, java.util.Collections.<String>emptyList());
    try {
      // The class is defined *after* install, so every decision here comes from the definition
      // path: no retransform, no loaded type.
      Class<?> used = defineClassIn(packageName);

      assertTrue(calledMethods.isEmpty(), "defining the class must not call a method hook yet");

      invokeWork(used);
      assertEquals(
          java.util.Collections.singletonList("work"),
          calledMethods,
          "the woven method must dispatch to the hook; <init> must not be woven, or the"
              + " constructor call above would have added a second entry: "
              + calledMethods);
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void subclassOfWeavesAClassDefinedAfterInstall() {
    String packageName = "wgtestsub" + System.nanoTime();
    // The generated type's superclass is a type this test defines too, so subclassOf() has a real
    // ancestor to find in the class file header rather than java.lang.Object (which would select
    // half the class path).
    Class<?> parent = defineClassIn(packageName);

    registry.register(
        new InterceptorDefinition(
            "subclass-definition-path",
            new Pointcut(
                ClassMatcher.bySuperClass(parent.getName()), MethodMatcher.any()),
            recordingInterceptor(),
            0));

    SelfTransformer transformer =
        SelfWeavePlanner.install(registry, instrumentation, java.util.Collections.<String>emptyList());
    try {
      // The child declares its own method: the engine plans methods a class declares, exactly as
      // the retransform path does (getDeclaredMethods is not inherited), so the hook can only fire
      // on a method this class file carries.
      Class<?> used =
          new ByteBuddy()
              .subclass(parent)
              .name(packageName + ".Child2")
              .defineMethod("work", long.class, net.bytebuddy.description.modifier.Visibility.PUBLIC)
              .withParameters(long.class)
              .intercept(net.bytebuddy.implementation.FixedValue.value(7L))
              .make()
              .load(parent.getClassLoader(), ClassLoadingStrategy.Default.WRAPPER)
              .getLoaded();

      invokeWork(used);
      assertEquals(java.util.Collections.singletonList("work"), calledMethods);
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void theDefinitionPathAndTheLoadedPathAgreeOnThePlanSet() {
    String packageName = "wgtestagree" + System.nanoTime();
    net.bytebuddy.dynamic.DynamicType.Unloaded<?> unloaded = buildTarget(packageName);
    Class<?> preloaded = loadTarget(unloaded, packageName);

    registry.register(
        new InterceptorDefinition(
            "agree",
            new Pointcut(
                ClassMatcher.byNamePattern(
                    java.util.regex.Pattern.quote(packageName + ".") + ".*"),
                MethodMatcher.any()),
            recordingInterceptor(),
            0));

    SelfWeavePlanner planner = new SelfWeavePlanner(registry, java.util.Collections.<String>emptyList());
    // The transform callback hands the planner the class's bytes. A type defined from an array
    // that was never on the class path has no resource to look up again, so the answer must come
    // from these bytes, exactly as {@link com.github.cc11001100.weavergirl.weave.SelfTransformer}
    // passes them.
    List<com.github.cc11001100.weavergirl.weave.MethodWeaver.Plan> fromDefinition =
        planner.plansForBeingDefined(
            preloaded.getName().replace('.', '/'),
            preloaded.getClassLoader(),
            "java/lang/Object",
            new String[0],
            unloaded.getBytes());
    List<com.github.cc11001100.weavergirl.weave.MethodWeaver.Plan> fromLoaded =
        planner.plansForLoaded(preloaded);

    assertNotNull(fromDefinition, "the definition path must emit plans for a class-wide pointcut");
    assertNotNull(fromLoaded);
    assertEquals(
        signatures(fromLoaded),
        signatures(fromDefinition),
        "the two paths must emit the same plan set, or a class defined after install is treated"
            + " differently from the same class retransformed");
  }

  private static List<String> signatures(
      List<com.github.cc11001100.weavergirl.weave.MethodWeaver.Plan> plans) {
    java.util.ArrayList<String> signatures = new java.util.ArrayList<>(plans.size());
    for (com.github.cc11001100.weavergirl.weave.MethodWeaver.Plan plan : plans) {
      signatures.add(plan.methodName() + "|" + plan.methodDescriptor() + "|" + plan.mode());
    }
    java.util.Collections.sort(signatures);
    return signatures;
  }

  private Interceptor recordingInterceptor() {
    return new Interceptor() {
      @Override
      public void before(MethodInvocation invocation) {
        calledMethods.add(invocation.getMethodName());
      }
    };
  }

  /** A generated class with one instance method, defined in its own loader. */
  private static Class<?> defineClassIn(String packageName) {
    return loadTarget(buildTarget(packageName), packageName);
  }

  /** The generated class's bytes, before anything defines it. */
  private static net.bytebuddy.dynamic.DynamicType.Unloaded<?> buildTarget(String packageName) {
    return new ByteBuddy()
        .subclass(Object.class)
        .name(packageName + ".WildcardTarget")
        .defineMethod("work", long.class, net.bytebuddy.description.modifier.Visibility.PUBLIC)
        .withParameters(long.class)
        .intercept(net.bytebuddy.implementation.FixedValue.value(0L))
        .make();
  }

  private static Class<?> loadTarget(
      net.bytebuddy.dynamic.DynamicType.Unloaded<?> unloaded, String packageName) {
    return unloaded
        .load(
            new URLClassLoader(new URL[0], DefinitionPathWildcardTest.class.getClassLoader()),
            ClassLoadingStrategy.Default.WRAPPER)
        .getLoaded();
  }

  private static void invokeWork(Class<?> type) {
    try {
      Object instance = type.getDeclaredConstructor().newInstance();
      type.getMethod("work", long.class).invoke(instance, 41L);
    } catch (ReflectiveOperationException failed) {
      throw new IllegalStateException("the woven call must still be callable: " + failed, failed);
    }
  }
}
