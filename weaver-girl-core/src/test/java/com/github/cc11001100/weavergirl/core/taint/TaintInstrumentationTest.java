package com.github.cc11001100.weavergirl.core.taint;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.lang.instrument.Instrumentation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Tests for TaintInstrumentation bootstrap bridge installation and JDK advice wiring.
 *
 * <p>These tests verify the install guard, bridge append logic, and advice class structure
 * without actually instrumenting the JDK (which requires a real agent).
 */
class TaintInstrumentationTest {

  private Instrumentation mockInstrumentation;

  @BeforeEach
  void setUp() {
    mockInstrumentation = mock(Instrumentation.class);
    // Reset static state between tests
    resetStaticState();
  }

  @AfterEach
  void tearDown() {
    resetStaticState();
  }

  private void resetStaticState() {
    // The install state lives in TaintBridgeBootstrap now (TaintInstrumentation is a facade); reset
    // it there, or the flag leaks between tests and install() short-circuits.
    try {
      java.lang.reflect.Field installedField =
          TaintBridgeBootstrap.class.getDeclaredField("installed");
      installedField.setAccessible(true);
      installedField.set(null, false);

      java.lang.reflect.Field jdkInstrumentedField =
          TaintBridgeBootstrap.class.getDeclaredField("jdkInstrumented");
      jdkInstrumentedField.setAccessible(true);
      jdkInstrumentedField.set(null, false);

      java.lang.reflect.Field installFailureField =
          TaintBridgeBootstrap.class.getDeclaredField("installFailure");
      installFailureField.setAccessible(true);
      installFailureField.set(null, null);
    } catch (Exception e) {
      throw new IllegalStateException("cannot reset TaintBridgeBootstrap state", e);
    }
  }

  @Test
  void isJdkInstrumented_returnsFalseInitially() {
    assertFalse(TaintInstrumentation.isJdkInstrumented());
  }

  @Test
  void installFailure_returnsNullInitially() {
    assertNull(TaintInstrumentation.installFailure());
  }

  @Test
  void install_withNullInstrumentation_doesNotThrow() {
    assertDoesNotThrow(() -> TaintInstrumentation.install(null));
    assertFalse(TaintInstrumentation.isJdkInstrumented());
  }

  @Test
  void install_isIdempotent() {
    when(mockInstrumentation.getAllLoadedClasses()).thenReturn(new Class<?>[0]);

    TaintInstrumentation.install(mockInstrumentation);
    TaintInstrumentation.install(mockInstrumentation);

    // Should only attempt appendToBootstrapClassLoaderSearch once
    verify(mockInstrumentation, atMost(1))
        .appendToBootstrapClassLoaderSearch(any(java.util.jar.JarFile.class));
  }

  @Test
  void alreadyLoadedBridge_skipsAppend() {
    // Simulate TaintBridge already loaded by bootstrap (name matches BRIDGE constant)
    // We can't actually load the real bridge class in this test, so just verify
    // that install handles the case gracefully without crashing
    when(mockInstrumentation.getAllLoadedClasses()).thenReturn(new Class<?>[0]);

    assertDoesNotThrow(() -> TaintInstrumentation.install(mockInstrumentation));
  }

  @Test
  void adviceClasses_arePublicStatic() {
    // Verify advice classes exist and are properly structured
    assertTrue(
        java.lang.reflect.Modifier.isPublic(
            TaintAdvice.StringConcatAdvice.class.getModifiers()));
    assertTrue(
        java.lang.reflect.Modifier.isStatic(
            TaintAdvice.StringConcatAdvice.class.getModifiers()));

    assertTrue(
        java.lang.reflect.Modifier.isPublic(
            TaintAdvice.StringSubstringAdvice.class.getModifiers()));
    assertTrue(
        java.lang.reflect.Modifier.isStatic(
            TaintAdvice.StringSubstringAdvice.class.getModifiers()));

    assertTrue(
        java.lang.reflect.Modifier.isPublic(
            TaintAdvice.StringSubstringBeginAdvice.class.getModifiers()));
    assertTrue(
        java.lang.reflect.Modifier.isStatic(
            TaintAdvice.StringSubstringBeginAdvice.class.getModifiers()));

    assertTrue(
        java.lang.reflect.Modifier.isPublic(
            TaintAdvice.StringBuilderAppendStringAdvice.class.getModifiers()));
    assertTrue(
        java.lang.reflect.Modifier.isStatic(
            TaintAdvice.StringBuilderAppendStringAdvice.class.getModifiers()));

    assertTrue(
        java.lang.reflect.Modifier.isPublic(
            TaintAdvice.StringBuilderAppendCharSequenceAdvice.class.getModifiers()));
    assertTrue(
        java.lang.reflect.Modifier.isStatic(
            TaintAdvice.StringBuilderAppendCharSequenceAdvice.class.getModifiers()));

    assertTrue(
        java.lang.reflect.Modifier.isPublic(
            TaintAdvice.StringBuilderToStringAdvice.class.getModifiers()));
    assertTrue(
        java.lang.reflect.Modifier.isStatic(
            TaintAdvice.StringBuilderToStringAdvice.class.getModifiers()));

    assertTrue(
        java.lang.reflect.Modifier.isPublic(
            TaintAdvice.ProcessBuilderStartAdvice.class.getModifiers()));
    assertTrue(
        java.lang.reflect.Modifier.isStatic(
            TaintAdvice.ProcessBuilderStartAdvice.class.getModifiers()));

    assertTrue(
        java.lang.reflect.Modifier.isPublic(
            TaintAdvice.RuntimeExecAdvice.class.getModifiers()));
    assertTrue(
        java.lang.reflect.Modifier.isStatic(
            TaintAdvice.RuntimeExecAdvice.class.getModifiers()));
  }

  @Test
  void adviceClasses_haveRequiredAdviceMethods() throws Exception {
    // Verify StringConcatAdvice has enter/exit methods
    assertNotNull(
        TaintAdvice.StringConcatAdvice.class.getDeclaredMethod("enter"));
    assertNotNull(
        TaintAdvice.StringConcatAdvice.class.getDeclaredMethod(
            "exit", Throwable.class, String.class, String.class, String.class, boolean.class));

    // Verify RuntimeExecAdvice has enter/exit methods
    assertNotNull(
        TaintAdvice.RuntimeExecAdvice.class.getDeclaredMethod(
            "enter", Object[].class));
    assertNotNull(TaintAdvice.RuntimeExecAdvice.class.getDeclaredMethod("exit"));
  }
}
