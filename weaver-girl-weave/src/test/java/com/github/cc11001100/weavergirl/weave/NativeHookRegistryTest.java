package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The Java side of the native hook layer: registration, binding by method identity, and the
 * enter/exit protocol a native dispatcher calls. No JVMTI is needed — these are the registry's
 * own contract points, exercised directly.
 */
class NativeHookRegistryTest {

  @AfterEach
  void clean() {
    NativeHookRegistry.clear();
  }

  @Test
  void registerBindsByExactIdentityAndStartsWithAFreshVersion() {
    long v0 = NativeHookRegistry.version();
    long id =
        NativeHookRegistry.register(
            "com/example/Host", "nativeAdd", "(II)I", recordingHook());
    assertEquals(v0 + 1, NativeHookRegistry.version(), "register bumps the version");
    assertEquals(id, NativeHookRegistry.bind("com/example/Host", "nativeAdd", "(II)I"));
    assertEquals(-1L, NativeHookRegistry.bind("com/example/Host", "nativeAdd", "(JJ)J"),
        "a different descriptor does not bind");
    assertEquals(-1L, NativeHookRegistry.bind("com/example/Other", "nativeAdd", "(II)I"));
  }

  @Test
  void aNullDescriptorBindsAnyOverload() {
    long id =
        NativeHookRegistry.register("com/example/Host", "nativeX", null, recordingHook());
    assertEquals(id, NativeHookRegistry.bind("com/example/Host", "nativeX", "(I)V"));
    assertEquals(id, NativeHookRegistry.bind("com/example/Host", "nativeX", "()V"));
  }

  @Test
  void anUnknownIdEntersAndExitsWithNoEffect() {
    assertNull(NativeHookRegistry.enter(9999L, "o", "n", "()V", new Object[0], null));
    Object[] replaced = NativeHookRegistry.exit(9999L, Boolean.TRUE, "r", null);
    assertArrayEquals(new Object[] {null, "r"}, replaced);
  }

  @Test
  void enterPassesTheMethodAndArgumentsAndCarriesItsAnswer() {
    final Object[] seen = new Object[3];
    long id =
        NativeHookRegistry.register(
            "o", "n", "()V",
            new NativeHookRegistry.NativeCallHook() {
              @Override
              public Object enter(String owner, String name, String descriptor, Object[] arguments,
                  Object target) {
                seen[0] = name;
                seen[1] = arguments.length;
                seen[2] = target;
                return "carried";
              }

              @Override
              public Object[] exit(Object carried, Object returned, Throwable thrown) {
                return new Object[] {thrown, "exit:" + carried};
              }
            });
    Object carried =
        NativeHookRegistry.enter(id, "o", "n", "()V", new Object[] {"a", "b"}, "target");
    assertEquals("carried", carried);
    assertEquals("n", seen[0]);
    assertEquals(2, seen[1]);
    assertEquals("target", seen[2]);

    Object[] replaced = NativeHookRegistry.exit(id, carried, "ret", null);
    assertArrayEquals(new Object[] {null, "exit:carried"}, replaced);
  }

  @Test
  void enterReturnsTrueForACarryingHookThatAnswerNull() {
    long id =
        NativeHookRegistry.register(
            "o", "n", "()V",
            new NativeHookRegistry.NativeCallHook() {
              @Override
              public Object enter(String owner, String name, String descriptor, Object[] arguments,
                  Object target) {
                return null;
              }

              @Override
              public Object[] exit(Object carried, Object returned, Throwable thrown) {
                return null;
              }
            });
    // A null carry becomes a truthy sentinel so the exit hook still runs (only SKIP is special).
    assertEquals(Boolean.TRUE, NativeHookRegistry.enter(id, "o", "n", "()V", new Object[0], null));
    Object[] replaced = NativeHookRegistry.exit(id, Boolean.TRUE, "ret", null);
    assertArrayEquals(new Object[] {null, "ret"}, replaced, "a null exit answer is ignored");
  }

  @Test
  void aSkippedEnterDoesNotRunTheImplementationButStillRunsExit() {
    long id =
        NativeHookRegistry.register(
            "o", "n", "()V",
            new NativeHookRegistry.NativeCallHook() {
              @Override
              public Object enter(String owner, String name, String descriptor, Object[] arguments,
                  Object target) {
                return NativeHookRegistry.SKIP;
              }

              @Override
              public Object[] exit(Object carried, Object returned, Throwable thrown) {
                return new Object[] {null, "default"};
              }
            });
    assertTrue(NativeHookRegistry.isSkip(NativeHookRegistry.enter(id, "o", "n", "()V",
        new Object[0], null)));
    assertFalse(NativeHookRegistry.isSkip(Boolean.TRUE));
    Object[] replaced = NativeHookRegistry.exit(id, NativeHookRegistry.SKIP, null, null);
    assertArrayEquals(new Object[] {null, "default"}, replaced);
  }

  @Test
  void aThrowingEnterIsSwallowedAndTheCallProceeds() {
    long id =
        NativeHookRegistry.register(
            "o", "n", "()V",
            new NativeHookRegistry.NativeCallHook() {
              @Override
              public Object enter(String owner, String name, String descriptor, Object[] arguments,
                  Object target) {
                throw new IllegalStateException("boom");
              }

              @Override
              public Object[] exit(Object carried, Object returned, Throwable thrown) {
                throw new IllegalStateException("exit boom");
              }
            });
    assertEquals(Boolean.TRUE, NativeHookRegistry.enter(id, "o", "n", "()V", new Object[0], null));
    Object[] replaced = NativeHookRegistry.exit(id, Boolean.TRUE, "ret", null);
    assertArrayEquals(new Object[] {null, "ret"}, replaced,
        "a throwing exit hook keeps the native result");
  }

  @Test
  void unregisterUnknownIdIsANoOpAndClearResets() {
    long v0 = NativeHookRegistry.version();
    NativeHookRegistry.unregister(123456L);
    assertEquals(v0, NativeHookRegistry.version(), "removing a missing id does not bump");

    long id = NativeHookRegistry.register("o", "n", "()V", recordingHook());
    NativeHookRegistry.unregister(id);
    assertEquals(-1L, NativeHookRegistry.bind("o", "n", "()V"));
    assertNotEquals(v0, NativeHookRegistry.version());

    NativeHookRegistry.clear();
    assertEquals(-1L, NativeHookRegistry.bind("o", "n", "()V"));
  }

  private static NativeHookRegistry.NativeCallHook recordingHook() {
    return new NativeHookRegistry.NativeCallHook() {
      @Override
      public Object enter(String owner, String name, String descriptor, Object[] arguments,
          Object target) {
        return Boolean.TRUE;
      }

      @Override
      public Object[] exit(Object carried, Object returned, Throwable thrown) {
        return new Object[] {thrown, returned};
      }
    };
  }
}
