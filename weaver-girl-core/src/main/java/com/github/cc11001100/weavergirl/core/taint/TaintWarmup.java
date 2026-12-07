package com.github.cc11001100.weavergirl.core.taint;

import com.github.cc11001100.weavergirl.api.taint.TaintBridge;
import com.github.cc11001100.weavergirl.api.taint.TaintConcat;
import com.github.cc11001100.weavergirl.api.taint.TaintPropagation;

/**
 * Runs the taint helpers against both of their states once, before the first request arrives.
 *
 * <p>The question the helpers ask first is "is there a scope, and does it hold a mark for this
 * value". A JVM whose startup work is entirely untainted — health checks, wiring, framework scans —
 * compiles those helpers with "no scope" as the only observed answer, and HotSpot then optimises
 * for that branch. When the first real request opens a scope the branch flips. Measured on the
 * first request a few seconds after startup: {@code TaintBridge.setRanges}, {@code addRanges},
 * {@code lookup}, {@code top} and {@code lookupNumber} were each made not entrant in the same
 * millisecond, and that request paid for the recompilation.
 *
 * <p>The fix is not to make the branch cheaper — it is to make both outcomes observable before the
 * flip matters. Calling the helpers with an empty scope and with a populated one during install
 * leaves the compiler with both profiles, so the later transition is not an instability. Measured
 * on a minimal reproduction of the shape: a method warmed only with the empty branch deoptimized
 * twice on the first populated call; the same method warmed by interleaving both states did not.
 *
 * <p>Keep it small and side-effect free: what matters is the call shape, not the work. The scope
 * is closed before returning, so nothing stays marked on the installing thread.
 */
final class TaintWarmup {

  /** Failing this is safe but wasteful, so it is controllable while it is being measured. */
  private static final boolean ENABLED = !Boolean.getBoolean("weavergirl.taint.noWarmup");

  /** How many calls per shape. Comfortably past the C1 count threshold, not a benchmark. */
  private static final int CALLS = Integer.getInteger("weavergirl.taint.warmupCalls", 800);

  private TaintWarmup() {}

  /**
   * Runs the lookup and propagation entry points with and without a scope.
   *
   * <p>Called once, from the install path, after the bridge is on the bootstrap loader. A failure
   * is harmless — an un-warmed JVM behaves exactly as before (a first-request deopt, not a wrong
   * answer) — so no exception from here may abort the install.
   */
  static void warmScopeBranches() {
    if (!ENABLED) {
      return;
    }
    // Two distinct values: the empty scope answers "no mark" for both, the populated scope marks
    // one so a lookup sees a hit and the other stays a miss.
    String marked = new String("weaver-girl-warmup-marked");
    String clean = new String("weaver-girl-warmup-clean");
    try {
      exercise(marked, clean);
      TaintBridge.openScope();
      try {
        TaintBridge.tag(marked, TaintBridge.PARAMETER_PREFIX + "warmup");
        exercise(marked, clean);
      } finally {
        TaintBridge.closeScope();
      }
      exercise(marked, clean);
    } catch (Throwable ignored) {
      // Warming is an optimisation; an un-warmed JVM still behaves correctly.
    }
  }

  /** Calls each helper in the shapes a request reaches first. */
  private static void exercise(String marked, String clean) {
    // A builder that is appended to repeatedly: the second append takes addRanges' "the value
    // already has a mark" branch, which a single append per builder never reaches.
    StringBuilder repeated = new StringBuilder();
    for (int i = 0; i < CALLS; i++) {
      TaintBridge.hasScope();
      TaintBridge.hasAnyMark(clean);
      TaintBridge.hasAnyMark(marked);
      TaintBridge.lookup(clean);
      TaintBridge.lookup(marked);
      TaintBridge.lookupNumber(i);
      TaintBridge.isTainted(marked);
      // The propagation paths every request reaches first: substring, append, toString, concat.
      // Both a marked and a clean appended value: an append of a clean value produces an empty
      // range list, which takes addRanges' "nothing to add" branch — the branch a request hits
      // whenever it appends an unmarked string, and which a marked-only warm-up never observes.
      TaintPropagation.propagateSubstring(marked, marked, 0, marked.length());
      TaintPropagation.propagateAppend(repeated, marked, repeated.length());
      TaintPropagation.propagateAppend(repeated, clean, repeated.length());
      if (i % 8 == 0) {
        // Bound the builder; propagating toString on it exercises the read-back shape.
        TaintPropagation.propagateToString(marked, repeated);
        repeated.setLength(0);
      }
      StringBuilder fresh = new StringBuilder();
      TaintPropagation.propagateAppend(fresh, marked, 0);
      TaintPropagation.propagateToString(marked, fresh);
      TaintConcat.propagate(marked, "\u0001", new Object[] {clean});
      // A two-part concat exercises the multi-argument copy and setRanges shape.
      TaintPropagation.propagateConcat(marked, marked, clean);
    }
  }
}
