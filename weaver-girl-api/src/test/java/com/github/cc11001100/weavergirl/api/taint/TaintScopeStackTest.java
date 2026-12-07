package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The scope stack is never null, so a thread that has not opened a scope yet and one that has closed
 * all its scopes are both simply "empty".
 *
 * <p>That is deliberate for the JIT: every taint helper branches on "is there a scope", and a thread
 * that only ran untainted work compiles those helpers with that answer always "no" (see
 * {@code docs/jit-regression.md}). Keeping the deque non-null removes the branch JIT then
 * speculates on, so this test pins the structural invariant the optimization rests on.
 */
class TaintScopeStackTest {

  @AfterEach
  void closeLeftoverScopes() {
    for (int i = 0; i < 8; i++) {
      Taint.closeScope();
    }
  }

  @Test
  void aThreadWithoutAScopeStillSeesANoneNullStack() {
    assertFalse(Taint.hasScope(), "a fresh thread has no open scope");
    assertTrue(TaintBridge.emptyStackIsNeverNull(), "the stack must be non-null even with no scope");
    assertFalse(Taint.isTainted("clean"), "no scope means no marks");
  }

  @Test
  void closingTheLastScopeLeavesAnEmptyStackRatherThanANullOne() {
    Taint.openScope();
    Taint.tag(new String("marked"), "source-a");
    assertTrue(Taint.hasScope());
    Taint.closeScope();
    assertFalse(Taint.hasScope());
    assertTrue(TaintBridge.emptyStackIsNeverNull(), "a closed scope must not null the stack");
  }

  @Test
  void captureAndRestoreKeepTheStackNonNullOnTheWorkerThread() throws Exception {
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Callable<Boolean> probe =
          new Callable<Boolean>() {
            @Override
            public Boolean call() {
              Taint.restoreContext(null);
              return Boolean.valueOf(TaintBridge.emptyStackIsNeverNull());
            }
          };
      Future<Boolean> result = pool.submit(probe);
      assertTrue(result.get(5, TimeUnit.SECONDS).booleanValue(), "restore must not remove the stack");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void aScopeOpenedAfterTheStackWasObservedStillMarksValues() {
    // The shape the warm-up exists for: observe the empty branch first, then open a scope. The
    // structural invariant must hold across the transition, which is what makes deopt impossible.
    assertFalse(Taint.hasScope());
    assertFalse(Taint.isTainted("clean"));
    Taint.openScope();
    try {
      String value = new String("late");
      Taint.tag(value, "late-source");
      assertTrue(Taint.hasSource(value, "late-source"), "the first scope after an idle period works");
    } finally {
      Taint.closeScope();
    }
    assertEquals(false, Taint.hasScope());
  }
}
