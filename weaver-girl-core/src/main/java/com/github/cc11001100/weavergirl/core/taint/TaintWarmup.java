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
      // Interleaved, and ending with a scope still open, for two separate reasons:
      //
      // * Interleaved. C2 compiles a method once its invocation profile is hot. If the profile
      //   it saw was entirely "no scope", the compiled body carries that answer as a constant
      //   and the first populated call after a request arrives fails the speculation. Alternating
      //   both answers inside one loop never lets one answer be the only one on record.
      //
      // * Ending open. The last shape the compiler observes is the shape the first real request
      //   arrives in. A run that ends closed leaves "no scope" as the most recent answer, and a
      //   recompile triggered just after that optimises for it again.
      //
      // The final exercise runs inside the same try, so the scope is closed before returning and
      // the installing thread leaves no marks behind. Measured on the ScopeLate scenario (three
      // scope-free seconds, then a request): taint deoptimizations went 7 -> 2, and the two left
      // happen while the install's own warm-up is still running, not on the request.
      TaintBridge.tag(marked, TaintBridge.PARAMETER_PREFIX + "warmup");
      for (int i = 0; i < CALLS; i++) {
        withScope(marked, clean, i);
        exercise(marked, clean, i);
      }
      withScope(marked, clean, CALLS);
    } catch (Throwable ignored) {
      // Warming is an optimisation; an un-warmed JVM still behaves correctly.
    }
  }

  private static void withScope(String marked, String clean, int i) {
    TaintBridge.openScope();
    try {
      TaintBridge.tag(marked, TaintBridge.PARAMETER_PREFIX + "warmup");
      exercise(marked, clean, i);
    } finally {
      TaintBridge.closeScope();
    }
  }

  /** Calls each helper in the shapes a request reaches first. */
  private static void exercise(String marked, String clean, int i) {
    // A builder that is appended to repeatedly: the second append takes addRanges' "the value
    // already has a mark" branch, which a single append per builder never reaches.
    StringBuilder repeated = new StringBuilder();
    TaintBridge.hasScope();
    TaintBridge.hasAnyMark(clean);
    TaintBridge.hasAnyMark(marked);
    TaintBridge.lookup(clean);
    TaintBridge.lookup(marked);
    TaintBridge.lookupNumber(i);
    // The per-scope number table is probed twice in lookupNumber: once finding a mark (a value
    // the request parsed) and once not. lookupNumber(i) alone always misses, so the "found" arm
    // stays uncultivated and the first request that parses a parameter flips it (measured:
    // lookupNumber's unstable_if trap). Tag the same value first, then look it up: both arms.
    TaintBridge.tagNumber(i, java.util.Collections.singletonList(TaintBridge.PARAMETER_PREFIX + "warmup-number"));
    TaintBridge.lookupNumber(i);
    TaintBridge.lookupNumber(i + 1);
    TaintBridge.isTainted(marked);
    // The propagation paths every request reaches first: substring, append, toString, concat.
    // Both a marked and a clean appended value: an append of a clean value produces an empty
    // range list, which takes addRanges' "nothing to add" branch — the branch a request hits
    // whenever it appends an unmarked string, and which a marked-only warm-up never observes.
    TaintPropagation.propagateSubstring(marked, marked, 0, marked.length());
    TaintPropagation.propagateAppend(repeated, marked, repeated.length());
    TaintPropagation.propagateAppend(repeated, clean, repeated.length());
    // The String(char[])/String(byte[]) constructor paths. propagateFromArray's first test is
    // `args[0] instanceof char[]`; a warm-up that only ever passes a char[] compiles that test
    // as a constant-true class check, and the first real call with another array type deoptimizes
    // it (measured: propagateFromArray class_check ×4). Pass every shape a constructor overload
    // presents: a bare char[], a bare byte[], and the (array, offset, count) form whose two
    // Integer casts are separate class checks again.
    TaintPropagation.propagateFromArray(marked, new Object[] {marked.toCharArray()});
    TaintPropagation.propagateFromArray(clean, new Object[] {clean.getBytes(java.nio.charset.StandardCharsets.UTF_8)});
    TaintPropagation.propagateFromArray(marked, new Object[] {marked.toCharArray(), 0, marked.length()});
    TaintPropagation.propagateFromArray(clean, new Object[] {clean.getBytes(java.nio.charset.StandardCharsets.UTF_8), 0, clean.length()});
    // The primitive dispatch chain in numberRanges stops at the first `instanceof` that matches.
    // The overloads below feed each branch in turn: an Integer takes the first arm, a Boolean the
    // third, a Double the last, and a String falls off the end — so no arm is compiled as the
    // only one that can be taken (measured: numberRanges unstable_if at the Boolean arm).
    TaintPropagation.isTaintedNumber(Integer.valueOf(i));
    TaintPropagation.isTaintedNumber(Boolean.valueOf(i % 2 == 0));
    TaintPropagation.isTaintedNumber(Double.valueOf(i));
    TaintPropagation.isTaintedNumber(clean);
    // A byte[]-to-char[] buffer round trip takes the whole-window mark the byte branch uses.
    TaintPropagation.propagateAppendArray(repeated, clean.getBytes(java.nio.charset.StandardCharsets.UTF_8), 0, 0, clean.length());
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
