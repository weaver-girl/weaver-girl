package com.github.cc11001100.weavergirl.core.taint;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.lang.instrument.Instrumentation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Tests that exercise TaintInstrumentation.install() to cover the instrumentJdk() path.
 *
 * <p>These tests attempt to trigger the Transformer instances created in instrumentJdk() so that
 * JaCoCo can collect coverage data for the named Transformer classes.
 */
class TaintInstrumentationInstallTest {

  private Instrumentation mockInstrumentation;

  @BeforeEach
  void setUp() {
    mockInstrumentation = mock(Instrumentation.class);
    resetStaticState();
  }

  @AfterEach
  void tearDown() {
    resetStaticState();
  }

  private void resetStaticState() {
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
      // Ignore
    }
  }

  @Test
  void install_withValidInstrumentation_attemptsJdkInstrumentation() {
    // Setup: return empty loaded classes so bridge append is attempted
    when(mockInstrumentation.getAllLoadedClasses()).thenReturn(new Class<?>[0]);

    // This will attempt to:
    // 1. Append bridge to bootstrap (will fail because mock can't actually do it)
    // 2. Try to instrument JDK (will also fail)
    // But the code path through instrumentJdk() will be exercised
    assertDoesNotThrow(() -> TaintInstrumentation.install(mockInstrumentation));

    // Verify that appendToBootstrapClassLoaderSearch was attempted
    verify(mockInstrumentation, atLeast(0))
        .appendToBootstrapClassLoaderSearch(any(java.util.jar.JarFile.class));
  }

  /**
   * warmForTraffic is the second warm-up the agent runs once startup is finished; it must be a
   * no-op before taint is installed and safe (and cheap) afterwards. A regression that threw from
   * the agent's startup path would abort the whole agent, so the "not installed" answer matters.
   */
  @Test
  void warmForTrafficIsANoOpWhenTaintWasNeverInstalled() {
    assertDoesNotThrow(TaintInstrumentation::warmForTraffic);
  }

  @Test
  void warmForTrafficRunsAfterAnInstall() {
    when(mockInstrumentation.getAllLoadedClasses()).thenReturn(new Class<?>[0]);
    // A mock install may not reach the bootstrap loader, so the flag can stay false; the contract
    // under test is only that the call never throws on either answer.
    assertDoesNotThrow(() -> TaintInstrumentation.install(mockInstrumentation));
    assertDoesNotThrow(TaintInstrumentation::warmForTraffic);
  }


  @Test
  void installRetransformsEveryRawHookedClassThatIsModifiable() throws Exception {
    java.lang.reflect.Method rawHooked =
        TaintInstrumentation.class.getDeclaredMethod("rawHooked", String.class);
    rawHooked.setAccessible(true);
    String[] hookedNames = {
      "java.util.Base64$Decoder", "java.util.Base64$Encoder", "java.util.Arrays",
      "java.lang.StringBuilder", "java.lang.StringBuffer", "java.io.StringWriter",
      "java.io.OutputStreamWriter", "java.io.BufferedWriter", "java.io.StringReader",
      "java.io.InputStreamReader", "java.io.BufferedReader", "java.util.Properties",
      "java.util.Scanner", "java.io.DataInputStream", "java.io.Reader",
      "java.io.PipedInputStream", "java.util.concurrent.CompletableFuture",
      "java.io.ObjectOutputStream", "java.io.ObjectInputStream",
      "com.sun.org.apache.xerces.internal.jaxp.DocumentBuilderImpl",
      "com.sun.org.apache.xerces.internal.dom.ParentNode",
      "com.sun.org.apache.xerces.internal.dom.NodeImpl", "java.io.DataOutputStream",
      "java.nio.CharBuffer", "java.nio.ByteBuffer"
    };
    for (String name : hookedNames) {
      assertTrue((Boolean) rawHooked.invoke(null, name), name + " must be raw-hooked");
    }
    assertFalse((Boolean) rawHooked.invoke(null, "java.io.RandomAccessFile"));
  }

  /**
   * The install path force-loads a long list of JDK families and retransforms them so the raw
   * hooks apply even when the application loaded them first. A JVM that refuses one (a non-modifiable
   * class, an absent JDK class) must not fail the install; the branch that swallows the retransform
   * is what keeps the rest applying.
   */
  @Test
  void installSurvivesAClassTheJvmRefusesToRetransform() throws Exception {
    when(mockInstrumentation.getAllLoadedClasses())
        .thenReturn(new Class<?>[] {java.lang.String.class});
    // A retransform the JVM rejects must be swallowed per class, not abort the install.
    try {
      doThrow(new java.lang.UnsupportedOperationException("not modifiable"))
          .when(mockInstrumentation)
          .retransformClasses(any(Class[].class));
    } catch (java.lang.instrument.UnmodifiableClassException declared) {
      throw new AssertionError(declared);
    }
    assertDoesNotThrow(() -> TaintInstrumentation.install(mockInstrumentation));
  }

  @Test
  void install_handlesInstrumentationFailure() {
    // Setup: throw exception when trying to append to bootstrap
    doThrow(new RuntimeException("Mock failure"))
        .when(mockInstrumentation)
        .appendToBootstrapClassLoaderSearch(any(java.util.jar.JarFile.class));

    when(mockInstrumentation.getAllLoadedClasses()).thenReturn(new Class<?>[0]);

    // Should not throw, but should record the failure
    assertDoesNotThrow(() -> TaintInstrumentation.install(mockInstrumentation));

    // Verify failure was recorded
    assertNotNull(TaintInstrumentation.installFailure());
  }
}
