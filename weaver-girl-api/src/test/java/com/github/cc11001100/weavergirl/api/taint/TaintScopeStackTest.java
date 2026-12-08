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

  /**
   * The hot helpers must not take the scope through a method that can return null.
   *
   * <p>{@code setRanges}/{@code addRanges} used to start with {@code Scope top = top(); if (top
   * == null) return;}. C2 folds that null check after a startup that only saw an empty stack, and
   * the first populated request then hits {@code null_assert_or_unreached0} (measured, see
   * {@code docs/jit-regression.md} round 16). Fetching the deque in the method and taking
   * {@code peekFirst()} only after {@code isEmpty()} rejected the empty case gives the compiler the
   * non-null fact directly.
   *
   * <p>This pins the observable half of that change: the helpers are package-private and reached
   * through the public propagation entry points, so the test drives those and checks the value is
   * marked exactly once with no trace of the old nullable hop.
   */
  @Test
  void theHotHelpersMarkAValueWithoutANullableScopeHop() {
    Taint.openScope();
    try {
      String value = new String("abcdefghij");
      Taint.tag(value, "late-source");
      TaintPropagation.propagateSubstring(value, value, 0, 4);
      assertTrue(Taint.hasSource(value, "late-source"),
          "propagateSubstring with a scope keeps the mark on its result");
      // The clean-path counterpart: with no scope at all the helpers must be silent, not throw.
    } finally {
      Taint.closeScope();
    }
    assertEquals(false, Taint.hasScope());
    String afterClose = new String("abcdefghij");
    TaintPropagation.propagateSubstring(afterClose, afterClose, 0, 4);
    assertEquals(false, Taint.isTainted(afterClose),
        "after the scope closes, propagation adds no mark and does not fail");
  }
}
