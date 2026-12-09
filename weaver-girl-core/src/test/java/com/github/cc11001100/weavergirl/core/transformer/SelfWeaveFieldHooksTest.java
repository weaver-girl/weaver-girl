package com.github.cc11001100.weavergirl.core.transformer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.cc11001100.weavergirl.api.interceptor.FieldInterceptor;
import com.github.cc11001100.weavergirl.api.interceptor.FieldInvocation;
import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.FieldMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.FieldPointcut;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.switches.GlobalInterceptionSwitch;
import java.lang.reflect.Field;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The self engine's field hooks ({@link SelfWeaveHooks#fieldEnter}/{@link
 * SelfWeaveHooks#fieldExit}) must honour an interceptor's override or reject decision.
 *
 * <p>Both once computed the decision and then read it back <em>after</em> the invocation was
 * released to the pool, whose {@code release} clears it: a getter's replaced return and a setter's
 * replaced value were silently discarded and the woven method returned / stored the original value.
 * These tests pin the corrected ordering.
 */
class SelfWeaveFieldHooksTest {

  private static final String TARGET = FieldTarget.class.getName();

  @BeforeEach
  void setUp() {
    InterceptorHolder.setRegistry(new DefaultInterceptorRegistry());
    setSwitch(true);
  }

  @AfterEach
  void tearDown() {
    InterceptorHolder.setRegistry(null);
  }

  private static void setSwitch(boolean enabled) {
    try {
      Field f = GlobalInterceptionSwitch.class.getDeclaredField("enabled");
      f.setAccessible(true);
      f.setBoolean(null, enabled);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private void register(FieldInterceptor callbacks) {
    // InterceptorDefinition takes an Interceptor and dispatchEnter casts it to FieldInterceptor;
    // a field plugin is both. dispatchEnter asks fieldPointcuts() before invoking any callback.
    registry().register(
        new InterceptorDefinition(
            "value",
            new Pointcut(ClassMatcher.byName(TARGET), MethodMatcher.any()),
            new FieldPlugin(callbacks),
            0,
            InterceptorDefinition.AdviceMode.FIELD));
  }

  private DefaultInterceptorRegistry registry() {
    return (DefaultInterceptorRegistry) InterceptorHolder.getRegistry();
  }

  @Test
  void aGetterReplacementIsHonoured() {
    setSwitch(true);
    register(
        new ReplacingFieldInterceptor() {
          @Override
          public void onFieldGet(FieldInvocation invocation, Object originalValue) {
            invocation.setReturnValue("masked");
          }
        });
    Object invocation =
        SelfWeaveHooks.fieldEnter(
            TARGET, "getValue", "()Ljava/lang/String;", new Object[0], new FieldTarget());
    Object result = SelfWeaveHooks.fieldExit(invocation, "original", TARGET, "getValue");
    assertEquals("masked", result, "a getter's onGet replacement must reach the woven return");
  }

  @Test
  void aSetterReplacementLandsInTheParameterSlot() {
    setSwitch(true);
    register(
        new ReplacingFieldInterceptor() {
          @Override
          public void onFieldSet(FieldInvocation invocation, Object target, Object originalValue) {
            invocation.setWriteValue("replaced");
          }
        });
    Object[] arguments = {"original"};
    SelfWeaveHooks.fieldEnter(
        TARGET, "setValue", "(Ljava/lang/String;)V", arguments, new FieldTarget());
    assertEquals(
        "replaced", arguments[0], "a setter's onSet replacement must reach the write-back slot");
  }

  @Test
  void aRejectedWriteLeavesTheFieldValueInTheParameterSlot() {
    setSwitch(true);
    register(
        new ReplacingFieldInterceptor() {
          @Override
          public void onFieldSet(FieldInvocation invocation, Object target, Object originalValue) {
            invocation.skipWrite();
          }
        });
    FieldTarget target = new FieldTarget();
    target.value = "kept";
    Object[] arguments = {"next"};
    SelfWeaveHooks.fieldEnter(TARGET, "setValue", "(Ljava/lang/String;)V", arguments, target);
    assertEquals(
        "kept",
        arguments[0],
        "a rejected write must write the field's current value back, leaving it unchanged");
    assertEquals("kept", target.value, "the field itself stays untouched by the hook");
  }

  @Test
  void aGetterReturnWithoutAnOverrideIsTheOriginal() {
    setSwitch(true);
    register(new ReplacingFieldInterceptor());
    Object invocation =
        SelfWeaveHooks.fieldEnter(
            TARGET, "getValue", "()Ljava/lang/String;", new Object[0], new FieldTarget());
    assertEquals(
        "original",
        SelfWeaveHooks.fieldExit(invocation, "original", TARGET, "getValue"),
        "a getter with no override returns the value it was handed");
  }

  /** A field target the hooks can resolve {@code getValue}/{@code setValue} against. */
  public static class FieldTarget {
    public String value = "original";

    public String getValue() {
      return value;
    }

    public void setValue(String next) {
      this.value = next;
    }
  }

  /** A minimal field interceptor; subclasses override the one callback they exercise. */
  private static class ReplacingFieldInterceptor implements FieldInterceptor {
    @Override
    public void onFieldGet(FieldInvocation invocation, Object originalValue) {}

    @Override
    public void onFieldSet(FieldInvocation invocation, Object target, Object originalValue) {}

    @Override
    public FieldPointcut[] fieldPointcuts() {
      return new FieldPointcut[0];
    }
  }

  /** The Interceptor + FieldInterceptor pair a field definition is dispatched as. */
  private static final class FieldPlugin implements Interceptor, FieldInterceptor {
    private final FieldInterceptor callbacks;

    FieldPlugin(FieldInterceptor callbacks) {
      this.callbacks = callbacks;
    }

    @Override
    public void onFieldGet(FieldInvocation invocation, Object originalValue) {
      callbacks.onFieldGet(invocation, originalValue);
    }

    @Override
    public void onFieldSet(FieldInvocation invocation, Object target, Object originalValue) {
      callbacks.onFieldSet(invocation, target, originalValue);
    }

    @Override
    public FieldPointcut[] fieldPointcuts() {
      return new FieldPointcut[] {
        FieldPointcut.inClass(ClassMatcher.byName(TARGET), FieldMatcher.byName("value"))
      };
    }
  }
}
