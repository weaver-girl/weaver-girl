package com.github.cc11001100.weavergirl.weave.nativehook;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.weave.NativeHookRegistry;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * End-to-end test of the native hook layer on the host JVM.
 *
 * <p>It loads the bridge directly, points a rule at a real native method of a fixture library, and
 * asserts that the native call went through the dispatcher and still returned the implementation's
 * value. That proves the whole chain: {@code NativeMethodBind} fired, the C side replaced the
 * entry with its libffi closure, the closure called back into Java, and the result the original
 * implementation produced came back to the caller.
 */
class NativeBridgeSmokeTest {

  private static final String HOST = "com/github/cc11001100/weavergirl/weave/nativehook/NativeFixture$NativeFixtureHost";
  private static final String DESC = "(II)I";

  @Test
  void aRealNativeCallIsObservedAndStillReturnsItsResult() {
    Assumptions.assumeTrue(NativeBridge.load(), "native bridge not buildable on this host");
    Assumptions.assumeTrue(NativeBridge.isSupported(), "JVMTI not available");
    NativeFixture fixture = NativeFixture.build();
    Assumptions.assumeTrue(fixture != null, "JNI fixture not buildable on this host");

    final AtomicReference<String> entered = new AtomicReference<>();
    final java.util.concurrent.atomic.AtomicInteger exits =
        new java.util.concurrent.atomic.AtomicInteger();
    // Register the method before the library is loaded, so the bind callback sees the rule.
    long id =
        NativeHookRegistry.register(
            HOST,
            "add",
            DESC,
            new NativeHookRegistry.NativeCallHook() {
              @Override
              public Object enter(
                  String owner, String name, String descriptor, Object[] arguments, Object target) {
                entered.set(owner + "#" + name + "(" + arguments[0] + "," + arguments[1] + ")");
                return Boolean.TRUE;
              }

              @Override
              public Object[] exit(Object carried, Object returned, Throwable thrown) {
                exits.incrementAndGet();
                return new Object[] {thrown, returned};
              }
            });
    // The C side consults its own rule table at bind time, so it must be told too.
    NativeBridge.register(HOST, "add", DESC);
    try {
      fixture.load();
      int result = NativeFixture.NativeFixtureHost.add(2, 3);
      assertEquals(5, result, "the hooked native must still compute its real result");
      assertEquals(
          "com/github/cc11001100/weavergirl/weave/nativehook/NativeFixture$NativeFixtureHost#add(2,3)",
          entered.get(),
          "the enter hook must run before the implementation, with its arguments");
      assertEquals(1, exits.get(), "the exit hook must run once after the implementation");
    } finally {
      NativeBridge.clear();
      NativeHookRegistry.unregister(id);
    }
  }
}
