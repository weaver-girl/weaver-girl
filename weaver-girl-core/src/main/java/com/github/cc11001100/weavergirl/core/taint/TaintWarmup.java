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
 * <p>The same rule applies inside each helper: every {@code instanceof} dispatch chain
 * ({@code numberRanges}, {@code derivedRanges}, {@code collectSources}, …) must have every arm
 * observed before it compiles, or the first request that feeds it a different boxed type fails a
 * {@code class_check}/{@code unstable_if} speculation. The "follow derived values" round added
 * those helpers and their callers after this warm-up was written; each unobserved arm showed up as
 * a deopt inside the first traffic second, so the call list below covers every boxed kind and both
 * answers of the "was this an int converted to a double" probe.
 *
 * <p>Keep it small and side-effect free: what matters is the call shape, not the work. The scope
 * is closed before returning, so nothing stays marked on the installing thread.
 */
final class TaintWarmup {

  /** Failing this is safe but wasteful, so it is controllable while it is being measured. */
  private static final boolean ENABLED = !Boolean.getBoolean("weavergirl.taint.noWarmup");

  /** How many calls per shape. Comfortably past the C1 count threshold, not a benchmark. */
  private static final int CALLS = Integer.getInteger("weavergirl.taint.warmupCalls", 800);

  /** Every Nth scope opens a nested second scope; a request chain (filter → servlet) does. */
  private static final int NESTED_EVERY = Integer.getInteger("weavergirl.taint.warmupNestedEvery", 8);

  /** Whether the last warm-up opened nested scopes; a test pins that the shape was exercised. */
  private static volatile boolean nestedScopesWarmed;

  /** Whether the warm-up fed the two-scope shape (see {@link #withNestedScope}). */
  static boolean nestedScopesWarmed() {
    return nestedScopesWarmed;
  }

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
      //
      // The closing shape matters in both directions: it ends with a scope open because that is
      // the shape the first request arrives in, and that scope also carries a NESTED pass, so the
      // last compiled profile of each helper has seen empty, one scope and two scopes.
      TaintBridge.tag(marked, TaintBridge.PARAMETER_PREFIX + "warmup");
      for (int i = 0; i < CALLS; i++) {
        withScope(marked, clean, i);
        exercise(marked, clean, i);
      }
      withScope(marked, clean, CALLS);
      withNestedScope(marked, clean, CALLS);
    } catch (Throwable ignored) {
      // Warming is an optimisation; an un-warmed JVM still behaves correctly.
    }
  }

  private static void withScope(String marked, String clean, int i) {
    TaintBridge.openScope();
    try {
      TaintBridge.tag(marked, TaintBridge.PARAMETER_PREFIX + "warmup");
      exercise(marked, clean, i);
      if (i % NESTED_EVERY == 0) {
        withNestedScope(marked, clean, i);
      }
    } finally {
      TaintBridge.closeScope();
    }
  }

  /**
   * One request chain, two scopes: a filter opens one and the servlet it dispatches to opens another.
   *
   * <p>Every helper has a single-scope fast path ({@code stack.size() == 1}) and a walk that only
   * nested scopes take. The warm-up used to feed the single-scope and empty answers only, so the
   * walk was first compiled inside the first request that a request chain reached — measured on
   * {@code TaintBridge.hasAnyMark} (and the interned/vias/doubleCapacity arms a second scope
   * reaches) as {@code unstable_if}, three runs in a row, at the first nested request rather than
   * the first request (2026-12-16; docs/hook-framework-classic-problems.md 11.4).
   */
  private static void withNestedScope(String marked, String clean, int i) {
    TaintBridge.openScope();
    try {
      TaintBridge.tag(clean, TaintBridge.PARAMETER_PREFIX + "warmup-inner");
      exercise(marked, clean, i);
      TaintBridge.lookup(marked);
      TaintBridge.lookup(clean);
      // A value marked NOWHERE, so the walk runs to the end instead of returning on the first
      // scope. A warm-up that only feeds values which hit exits the loop early every time, and
      // C2 then compiles "hasNext is still true" as the answer; the first request that asks about
      // a clean value on a nested scope flips it (measured: hasAnyMark bci 131, the loop's
      // hasNext, on every run that carried a miss). Both marking shapes are required.
      String absent = new String("weaver-girl-warmup-nested-absent");
      TaintBridge.hasAnyMark(absent);
      TaintBridge.lookup(absent);
      nestedScopesWarmed = true;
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
    // The "follow derived values" round (2026-12-13) added helpers the advice calls on every
    // request, and the derived/array transformers call propagateDerived/ElementWrite from
    // application bytecode. None of them existed when this warm-up was written, so each was only
    // ever compiled against whatever shape the install happened to feed it — measured as the
    // numberRanges/derivedRanges/collectSources/collectNumberSources traps landing on the first
    // traffic second. Feed every boxed type the dispatch chains branch on: Integer (the first
    // arm), Character, Boolean, Double (the float arm), and a non-boxed String (falls through).
    TaintPropagation.numberRanges(Integer.valueOf(i));
    TaintPropagation.derivedRanges(Integer.valueOf(i));
    TaintPropagation.derivedRangesDecimal(Integer.valueOf(i));
    TaintPropagation.numberRanges(Character.valueOf((char) ('a' + (i % 26))));
    TaintPropagation.derivedRanges(Character.valueOf((char) ('a' + (i % 26))));
    TaintPropagation.numberRanges(Boolean.valueOf(i % 2 == 0));
    TaintPropagation.derivedRanges(Boolean.valueOf(i % 2 == 0));
    TaintPropagation.numberRanges(Double.valueOf(i));
    TaintPropagation.numberRanges(Float.valueOf(i));
    // A non-integral float takes the "was this converted from an int/long?" arm with its answer
    // false (Math.rint(d) != d); an integral one takes it true. collectNumberSources' trap landed
    // on the false arm on the first request that rendered a fractional double.
    TaintPropagation.numberRanges(Double.valueOf(i) / 3.0);
    TaintPropagation.numberRanges(Float.valueOf(i) / 3.0f);
    TaintPropagation.derivedRangesDecimal(Double.valueOf(i));
    TaintPropagation.derivedRangesDecimal(Float.valueOf(i));
    TaintPropagation.derivedRangesDecimal(Double.valueOf(i) / 3.0);
    TaintPropagation.numberRanges(clean);
    TaintPropagation.derivedRanges(clean);
    TaintPropagation.derivedRangesDecimal(clean);
    // A length rendered into text and an arithmetic result: the shapes behind propagateLength /
    // propagateDerived. The registries must hold a real origin for a hit and answer null for a
    // miss, so register first and probe both.
    TaintBridge.tagDerived(marked.length(), java.util.Collections.singletonList(TaintBridge.PARAMETER_PREFIX + "warmup-derived"));
    TaintPropagation.propagateLength(marked.length(), marked);
    TaintPropagation.derivedRanges(Integer.valueOf(marked.length()));
    TaintPropagation.propagateDerived(i, Integer.valueOf(i), marked);
    TaintPropagation.propagateDerivedDecimal(i, Double.valueOf(i), clean);
    TaintPropagation.propagateAppendPrimitive(repeated, Integer.valueOf(i), repeated.length(), 1);
    TaintPropagation.propagateElementWrite(new char[] {'x'}, 0, Integer.valueOf(i));
    // The concat helper's own body walks the number and derived registries for a primitive
    // argument; exercising it with an Integer keeps that arm of copyValue alive.
    TaintConcat.propagate(marked, "n=\u0001", new Object[] {Integer.valueOf(i)});
    // collectSources walks an Object[] (nested and flat), an Iterable and a plain value — the
    // three instanceof arms. A format/rendered call only ever saw the flat array before.
    TaintPropagation.propagateRendered(marked, new Object[] {marked}, java.util.Collections.singletonList(clean));
    TaintPropagation.propagateRendered(marked, new Object[] {marked}, clean, Integer.valueOf(i));
    TaintPropagation.propagateFormat(marked, new Object[] {"%s", marked, Integer.valueOf(i)});
    // The fractional double a metric renders (String.format("%.1f", …)) reaches the format path
    // with no registry hit and a non-integral value: both answers of the "converted from an int"
    // probe, appended text and a clean control.
    TaintPropagation.propagateFormat(marked, new Object[] {"%s", Double.valueOf(i) / 3.0, clean});
    TaintPropagation.propagateSplitLiteral(new String[] {marked}, marked, "\u0001");
    // bufferOf/via and the bounded resolve walk (VIA_DEPTH): a request that buffers or wraps a
    // value reaches them, and the warm-up previously never touched the path at all.
    TaintPropagation.propagateTrim(marked, marked, 0, 0);
    // The array paths a constructor reaches (String(byte[], charset) copies through
    // Arrays.copyOfRange): the whole-window copy and the marked-source copy are separate branches.
    TaintPropagation.propagateArrayCopy(new char[marked.length()], marked.toCharArray(), 0, marked.length());
    TaintPropagation.propagateArrayCopy(new byte[clean.length()], clean.getBytes(java.nio.charset.StandardCharsets.UTF_8), 0, clean.length());
    TaintPropagation.propagateReaderOf(new java.io.StringReader(marked), marked);
    TaintPropagation.propagateWriterOf(new java.io.StringWriter(), marked);
    TaintPropagation.propagateWriterWrite(new java.io.StringWriter(), marked);
    TaintPropagation.propagateDeserialized(new byte[1], marked);
    TaintPropagation.propagateBufferOf(new StringBuilder(), marked);
    Object buffer = new StringBuilder();
    TaintPropagation.propagateVia(buffer, marked);
    TaintBridge.lookup(buffer);
    TaintBridge.linkedCarriers(buffer);
    TaintBridge.setVia(new StringBuilder(), marked);
    // A value linked to a carrier that carries a WHOLE-OBJECT slice (no interval, source set):
    // the one via shape the marks above never take, because every mark here has a prefix and a
    // length. copyShifted's "range.end <= range.start && source non-empty" arm (bci 112) flips only
    // on that shape — measured as one unstable_if on a fractional metric render minutes into a run.
    // tagNumberMark writes exactly that slice for a boxed value.
    Integer linkedWhole = Integer.valueOf(i);
    TaintBridge.tag(linkedWhole, TaintBridge.PARAMETER_PREFIX + "warmup-whole");
    Object wholeCarrier = new StringBuilder();
    TaintBridge.setVia(wholeCarrier, linkedWhole);
    TaintPropagation.propagateAppend(repeated, (CharSequence) wholeCarrier, repeated.length());
    TaintBridge.lookup(wholeCarrier);
    // The same shape through the linking writer entry points a stream chain uses.
    TaintPropagation.propagateWritten(buffer, marked);
    TaintPropagation.propagateSerialized(buffer, marked);
  }
}
