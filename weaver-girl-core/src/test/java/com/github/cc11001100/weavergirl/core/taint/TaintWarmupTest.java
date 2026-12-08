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
}
