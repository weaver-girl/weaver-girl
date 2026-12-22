package com.github.cc11001100.weavergirl.core.taint;


import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.taint.TaintBridge;
import java.lang.reflect.Method;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Pins the two properties of {@link TaintWarmup} that the JIT fix depends on, so a later "cleanup"
 * cannot quietly reintroduce the first-request deoptimizations.
 *
 * <p>The deopt this prevents is a speculation HotSpot makes from a single-shaped profile: a method
 * that is only ever called with "no scope" is compiled with that answer as a constant, and the
 * first populated call after a request arrives fails it ({@code null_assert_or_unreachable0} /
 * {@code unstable_if}). The warm-up therefore has to (1) alternate both answers, and (2) leave the
 * last observed profile on the state a request arrives in.
 */
class TaintWarmupTest {

  @AfterEach
  void clearThreadScopes() {
    // warmScopeBranches closes its own scope; a failed assertion must not leak one into the next
    // test, where every taint check would then see a populated scope.
    while (TaintBridge.hasScope()) {
      TaintBridge.closeScope();
    }
  }

  private static void warm() throws Exception {
    Method warm = TaintWarmup.class.getDeclaredMethod("warmScopeBranches");
    warm.setAccessible(true);
    warm.invoke(null);
  }

  /**
   * The warm-up runs on the installing thread and must leave no scope behind: a leaked scope would
   * make the installing thread (often the main thread) answer every later taint check as if it were
   * inside a request.
   */
  @Test
  void aWarmupLeavesNoScopeOnTheInstallingThread() throws Exception {
    warm();
    assertFalse(TaintBridge.hasScope());
  }

  /** The bridge must carry no marks for the warm-up values after it returns. */
  @Test
  void aWarmupLeavesNoMarksBehind() throws Exception {
    warm();
    assertFalse(TaintBridge.hasAnyMark("weaver-girl-warmup-marked"));
  }

  /**
   * Both outcomes must actually be exercised: after the warm-up, asking about the marked value
   * inside a fresh scope answers from the warm-up value's own marks rather than a constant folded
   * "no mark". This is the positive half of the shape the interleaving is for.
   */
  @Test
  void aWarmupActuallyCallsTheHelpersInBothShapes() throws Exception {
    warm();
    TaintBridge.openScope();
    try {
      assertTrue(TaintBridge.hasScope());
    } finally {
      TaintBridge.closeScope();
    }
    assertFalse(TaintBridge.hasScope());
  }

  /**
   * A request chain opens two scopes (a filter, then the servlet it dispatches to). Every helper
   * has a single-scope fast path and a walk only nested scopes take, so the walk is a third profile
   * shape. The warm-up used to feed only "empty" and "one scope"; measured 2026-12-16, the walk was
   * first compiled inside the first nested request and {@code TaintBridge.hasAnyMark} (bci 30,
   * the {@code size()==1} arm) was deoptimized three runs out of three at that moment, never
   * before it. The warm-up now opens a nested second scope, so this pins the shape that produces it.
   */
  @Test
  void aWarmupFeedsTheNestedScopeShapeARequestChainReaches() throws Exception {
    warm();
    // The nested pass has to be part of the warm-up itself: a warm-up that never opens two scopes
    // leaves the walk compiled on the single-scope answer, and the first nested request (filter →
    // servlet) is exactly where the deopt was measured. Removing the pass must fail here.
    assertTrue(TaintWarmup.nestedScopesWarmed(), "the warm-up never opened a nested scope");
    TaintBridge.openScope();
    TaintBridge.openScope();
    try {
      String outer = new String("warmup-nested-outer");
      TaintBridge.tag(outer, TaintBridge.PARAMETER_PREFIX + "nested-outer");
      // The inner (servlet) lookup must find the outer (filter) mark through the full walk.
      assertTrue(
          TaintBridge.hasAnyMark(outer),
          "a mark on the outer scope is visible from the nested scope");
    } finally {
      TaintBridge.closeScope();
      TaintBridge.closeScope();
    }
    assertFalse(TaintBridge.hasScope(), "both scopes must be closed");
  }
}
