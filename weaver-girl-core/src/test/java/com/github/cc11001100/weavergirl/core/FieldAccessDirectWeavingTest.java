package com.github.cc11001100.weavergirl.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.interceptor.FieldInterceptor;
import com.github.cc11001100.weavergirl.api.interceptor.FieldInvocation;
import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.FieldMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.FieldPointcut;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.sampling.SamplingController;
import com.github.cc11001100.weavergirl.core.switches.GlobalInterceptionSwitch;
import com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer;
import java.lang.instrument.Instrumentation;
import fieldaccessfixture.DirectFieldTarget;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * End-to-end proof that {@code -Dweavergirl.weave.fieldAccess=true} wires the instruction-level
 * field weaver into the engine path.
 *
 * <p>An accessor rewrite only sees {@code getX}/{@code setX}. This target reads and writes its
 * field <em>inside a plain method body</em>, so only a rewritten {@code getfield}/{@code putfield}
 * can observe it — which is what this test exercises through a real {@link WeaverTransformer}
 * install. Without the switch the same definition must leave the body alone, which is asserted too
 * so the opt-in is not accidentally always-on.
 */
class FieldAccessDirectWeavingTest {

  private static Instrumentation instrumentation;

  @BeforeAll
  static void attach() {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable failure) {
      System.out.println("FIELD-ACCESS-ATTACH-FAILED " + failure);
      instrumentation = null;
    }
    Assumptions.assumeTrue(instrumentation != null, "Byte Buddy attach unavailable");
  }

  private DefaultInterceptorRegistry registry;
  private WeaverTransformer installedTransformer;

  @BeforeEach
  void setUp() {
    registry = new DefaultInterceptorRegistry();
    InterceptorHolder.setRegistry(registry);
    resetGlobalInterceptionSwitch();
    SamplingController.getInstance().setSamplingRate(1);
    SamplingController.getInstance().resetCounter();
  }

  @AfterEach
  void tearDown() {
    if (installedTransformer != null) {
      installedTransformer.unweave();
      installedTransformer = null;
    }
    InterceptorHolder.setRegistry(null);
    resetGlobalInterceptionSwitch();
    SamplingController.getInstance().setSamplingRate(1);
    SamplingController.getInstance().resetCounter();
  }

  private static void resetGlobalInterceptionSwitch() {
    try {
      Field enabledField = GlobalInterceptionSwitch.class.getDeclaredField("enabled");
      enabledField.setAccessible(true);
      enabledField.setBoolean(null, true);
      Field toggleCountField = GlobalInterceptionSwitch.class.getDeclaredField("toggleCount");
      toggleCountField.setAccessible(true);
      ((java.util.concurrent.atomic.AtomicLong) toggleCountField.get(null)).set(0);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A field interceptor that counts reads and writes and can replace the read value. */
  private static class CountingFieldInterceptor implements Interceptor, FieldInterceptor {
    final AtomicInteger reads = new AtomicInteger();
    final AtomicInteger writes = new AtomicInteger();
    final Integer replacement;

    CountingFieldInterceptor(Integer replacement) {
      this.replacement = replacement;
    }

    @Override
    public FieldPointcut[] fieldPointcuts() {
      return new FieldPointcut[] {
        FieldPointcut.inClass(
            ClassMatcher.byName(DirectFieldTarget.class.getName()), FieldMatcher.byName("value"))
      };
    }

    @Override
    public int getPriority() {
      return 0;
    }

    @Override
    public void onFieldGet(FieldInvocation invocation, Object originalValue) {
      reads.incrementAndGet();
      if (replacement != null) {
        invocation.setReturnValue(replacement);
      }
    }

    @Override
    public void onFieldSet(FieldInvocation invocation, Object target, Object originalValue) {
      writes.incrementAndGet();
    }
  }

  private void install(CountingFieldInterceptor interceptor) {
    registry.register(
        new InterceptorDefinition(
            "direct-field",
            new Pointcut(ClassMatcher.byName(DirectFieldTarget.class.getName()), MethodMatcher.any()),
            interceptor,
            0,
            InterceptorDefinition.AdviceMode.FIELD));
    installedTransformer = new WeaverTransformer(registry);
    installedTransformer.install(instrumentation, true);
  }

  @Test
  void aDirectFieldReadIsObservedThroughTheEnginePath() throws Exception {
    System.setProperty("weavergirl.weave.fieldAccess", "true");
    try {
      CountingFieldInterceptor interceptor = new CountingFieldInterceptor(null);
      install(interceptor);

      DirectFieldTarget target = new DirectFieldTarget();
      target.value = 41;
      assertEquals(41, target.read(), "the value the hook did not replace must pass through");
      assertTrue(interceptor.reads.get() > 0, "a direct getfield must reach the interceptor");
    } finally {
      System.clearProperty("weavergirl.weave.fieldAccess");
    }
  }

  @Test
  void aDirectFieldWriteIsObservedThroughTheEnginePath() throws Exception {
    System.setProperty("weavergirl.weave.fieldAccess", "true");
    try {
      CountingFieldInterceptor interceptor = new CountingFieldInterceptor(null);
      install(interceptor);

      DirectFieldTarget target = new DirectFieldTarget();
      target.write(7);
      assertEquals(7, target.value, "the written value must still reach the field");
      assertTrue(interceptor.writes.get() > 0, "a direct putfield must reach the interceptor");
    } finally {
      System.clearProperty("weavergirl.weave.fieldAccess");
    }
  }

  @Test
  void aReadHookCanReplaceTheValueSeenByTheBody() throws Exception {
    System.setProperty("weavergirl.weave.fieldAccess", "true");
    try {
      CountingFieldInterceptor interceptor = new CountingFieldInterceptor(99);
      install(interceptor);

      DirectFieldTarget target = new DirectFieldTarget();
      target.value = 41;
      assertEquals(99, target.read(), "the hook's replacement must be what the body reads");
      assertEquals(41, target.value, "the field itself must be unchanged by a read hook");
    } finally {
      System.clearProperty("weavergirl.weave.fieldAccess");
    }
  }

  @Test
  void aTypeMatcherSelectsTheFieldByName() throws Exception {
    System.setProperty("weavergirl.weave.fieldAccess", "true");
    try {
      // The plan side of a byType matcher needs the loaded class to list its fields, so this also
      // covers that the retransform path is the one that resolves it.
      CountingFieldInterceptor interceptor =
          new CountingFieldInterceptor(null) {
            @Override
            public FieldPointcut[] fieldPointcuts() {
              return new FieldPointcut[] {
                FieldPointcut.inClass(
                    ClassMatcher.byName(DirectFieldTarget.class.getName()),
                    FieldMatcher.byType("int"))
              };
            }
          };
      install(interceptor);

      DirectFieldTarget target = new DirectFieldTarget();
      target.value = 41;
      assertEquals(41, target.read());
      assertTrue(interceptor.reads.get() > 0, "a byType matcher must plan the int field");
    } finally {
      System.clearProperty("weavergirl.weave.fieldAccess");
    }
  }

  @Test
  void withoutTheSwitchTheDirectAccessIsLeftAlone() throws Exception {
    System.clearProperty("weavergirl.weave.fieldAccess");
    CountingFieldInterceptor interceptor = new CountingFieldInterceptor(99);
    install(interceptor);

    DirectFieldTarget target = new DirectFieldTarget();
    target.value = 41;
    assertEquals(41, target.read(), "an opt-in rewrite must not be on by default");
    assertEquals(0, interceptor.reads.get());
    assertEquals(0, interceptor.writes.get());
  }
}
