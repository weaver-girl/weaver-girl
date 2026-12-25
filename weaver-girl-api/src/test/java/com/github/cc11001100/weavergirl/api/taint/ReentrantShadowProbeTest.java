package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The API-level half of the string reentry contract: every forwarding helper reports the one edit
 * it performed, the report never changes the slices it writes, and a second description of the
 * same edit stays silent.
 *
 * <p>The failure this guards against is the write/event split: a helper that ended in a plain
 * {@code addRanges} / {@code setRangesBounded} / {@code rewriteRanges} wrote correct slices
 * without telling any observer, so a store building its flow graph from these events saw the
 * chain simply stop. Sixteen helpers took that path (measured in
 * {@code docs/string-reentry-chains.md}).
 *
 * <p>The counterweight is the duplicate case: {@code new StringBuilder(sb).toString()} runs the
 * woven {@code append} inside the constructor body and then the constructor advice describes the
 * copy from its exit. Both write the same slices, so the second description must not become a
 * second node. {@link TaintBridge#reportsEdit} is the rule — report when the slices changed, and
 * also when the JDK edited the receiver in place and returned it (a no-op {@code trim} still
 * ran), but only for a value that carries marks.
 *
 * <p>Two engine properties shape the probe: {@code firePropagation} stops at the first throwing
 * observer, and an observer that touched a woven method would be counted as part of the case
 * under test. The observer therefore only increments an {@code int[]} and records op kinds.
 */
class ReentrantShadowProbeTest {

  /** Counts events only; it must not call into anything another advice could see. */
  private static final class Counting implements TaintBridge.PropagationObserver {
    final List<TaintBridge.OpKind> ops = new ArrayList<>();
    final int[] count = {0};

    @Override
    public void onPropagation(TaintBridge.OpKind op, Object from, Object result, int a, int b) {
      count[0]++;
      ops.add(op);
    }
  }

  private Counting observer;

  @BeforeEach
  void attach() {
    observer = new Counting();
    Taint.openScope();
  }

  @AfterEach
  void detach() {
    TaintBridge.removePropagationObserver(observer);
    Taint.closeScope();
  }

  private int events(Runnable run) {
    observer.count[0] = 0;
    observer.ops.clear();
    TaintBridge.addPropagationObserver(observer);
    try {
      run.run();
      return observer.count[0];
    } finally {
      TaintBridge.removePropagationObserver(observer);
    }
  }

  /** A brand-new tagged string, so no earlier case's mark assignment can reach it. */
  private static String tagged(String text) {
    String value = new String(text);
    Taint.tag(value, "http.parameter:q");
    return value;
  }

  /** A builder whose shadow is set by appending a marked value, as a real chain has it. */
  private static StringBuilder markedBuilder(String text) {
    StringBuilder builder = new StringBuilder(text);
    TaintPropagation.propagateAppend(builder, text, 0);
    return builder;
  }

  private static ArrayList<TaintBridge.Range> ranges(Object value) {
    return TaintBridge.lookup(value);
  }

  /** Every slice as {@code [start,end)}: one string, so two runs compare in one assertion. */
  private static String shape(Object value) {
    ArrayList<TaintBridge.Range> slices = ranges(value);
    if (slices == null || slices.isEmpty()) {
      return "none";
    }
    StringBuilder out = new StringBuilder();
    for (TaintBridge.Range range : slices) {
      out.append('[').append(range.start).append(',').append(range.end).append(')');
    }
    return out.toString();
  }

  /**
   * Criterion #1: the shadow does not move. Each helper runs twice — once under an observer (the
   * T3 reporting path) and once on an equivalent fresh value with nobody listening — and the two
   * slice sets must be identical. A reporting change that also altered the write would show up
   * here as a different {@code shape}.
   */
  @Test
  void reportingDoesNotChangeTheSlicesTheHelperWrites() {
    String appended = tagged("w");
    String original = tagged("keep:");
    String padded = tagged(" w ");

    String upperA = appended.toUpperCase();
    String upperB = appended.toUpperCase();
    events(() -> TaintPropagation.propagateTransform(upperA, appended));
    TaintPropagation.propagateTransform(upperB, appended);
    assertEquals(shape(upperA), shape(upperB),
        "transform slices are the same with and without an observer");

    StringBuilder objectA = new StringBuilder();
    StringBuilder objectB = new StringBuilder();
    events(() -> TaintPropagation.propagateAppendObject(objectA, appended, 0, 1));
    TaintPropagation.propagateAppendObject(objectB, appended, 0, 1);
    assertEquals(shape(objectA), shape(objectB), "append(Object) slices are identical either way");

    StringBuilder sliceA = new StringBuilder();
    StringBuilder sliceB = new StringBuilder();
    events(() -> TaintPropagation.propagateAppendSlice(sliceA, original, 0, 3, 0));
    TaintPropagation.propagateAppendSlice(sliceB, original, 0, 3, 0);
    assertEquals("[0,3)", shape(sliceA), "the sliced append covers the copied window");
    assertEquals(shape(sliceA), shape(sliceB), "appendSlice slices are identical either way");

    StringBuilder insertA = new StringBuilder(original);
    StringBuilder insertB = new StringBuilder(original);
    events(() -> TaintPropagation.propagateInsertValue(insertA, 0, appended, original.length()));
    TaintPropagation.propagateInsertValue(insertB, 0, appended, original.length());
    assertEquals(shape(insertA), shape(insertB), "insert slices are identical either way");

    StringBuilder deleteA = new StringBuilder(original);
    StringBuilder deleteB = new StringBuilder(original);
    // The builder must carry marks first: in a woven JVM the copy constructor does that, and here
    // the helper is the only writer, so mark it explicitly. This is the state a real chain reaches
    // (a builder that already appended request text).
    TaintPropagation.propagateAppend(deleteA, original, 0);
    TaintPropagation.propagateAppend(deleteB, original, 0);
    events(() -> TaintPropagation.propagateDelete(deleteA, 0, 2, original.length()));
    TaintPropagation.propagateDelete(deleteB, 0, 2, original.length());
    // [0,5) cut at [0,2): the half of the run after the cut survives at the same indices, which
    // is exactly what copyAfterEdit computes for a range straddling the window.
    assertEquals("[2,5)", shape(deleteA), "delete keeps the tail of the cut range");
    assertEquals(shape(deleteA), shape(deleteB), "delete slices are identical either way");

    StringBuilder reverseA = new StringBuilder("ab" + original);
    StringBuilder reverseB = new StringBuilder("ab" + original);
    events(() -> TaintPropagation.propagateReverse(reverseA));
    TaintPropagation.propagateReverse(reverseB);
    assertEquals(shape(reverseA), shape(reverseB), "reverse slices are identical either way");

    String trimmedA = padded.trim();
    String trimmedB = padded.trim();
    events(() -> TaintPropagation.propagateTrim(trimmedA, padded, 1, 1));
    TaintPropagation.propagateTrim(trimmedB, padded, 1, 1);
    assertEquals(shape(trimmedA), shape(trimmedB), "trim slices are identical either way");

    String subSource = tagged("wrest");
    String subA = tagged("wrest").substring(1, 5);
    String subB = tagged("wrest").substring(1, 5);
    events(() -> TaintPropagation.propagateSubsequence(subA, subSource, 1, 5));
    TaintPropagation.propagateSubsequence(subB, subSource, 1, 5);
    assertEquals(shape(subA), shape(subB), "subSequence slices are identical either way");
  }

  /** Criterion #2: a forwarding path adds one node, not a second description of the same edit. */
  @Test
  void everyForwardingHelperReportsExactlyOneEdit() {
    String payload = tagged("w");
    String original = tagged("keep:");
    String padded = tagged(" w ");
    final StringBuilder builder = new StringBuilder();

    assertEquals(1, events(() -> TaintPropagation.propagateTransform(
            payload.toUpperCase(), payload)),
        "transform reports its one derivation");
    assertEquals(1, events(() -> TaintPropagation.propagateAppendObject(
            new StringBuilder(), payload, 0, payload.length())),
        "append(Object) reports the append it performed");
    assertEquals(1, events(() -> TaintPropagation.propagateAppendSlice(
            new StringBuilder(), original, 0, 3, 0)),
        "append(CharSequence,int,int) reports one APPEND");
    // append(char) takes its origin from the request's character registry (filled by charAt),
    // not from a mark on the builder, so register the character first.
    List<String> labels = new ArrayList<>();
    labels.add("http.parameter:q");
    TaintBridge.tagNumber((long) 'c', labels);
    assertEquals(1, events(() -> TaintPropagation.propagateAppendChar(builder, 'c', 0)),
        "append(char) reports the character it appended");
    List<String> numberLabels = new ArrayList<>();
    numberLabels.add("http.parameter:n");
    TaintBridge.tagNumber(7L, numberLabels);
    assertEquals(1, events(() -> TaintPropagation.propagateAppendPrimitive(
            new StringBuilder(), Integer.valueOf(7), 0, 1)),
        "append(int) reports the rendered number");
    // Receivers are built before the window opens: marking them appends a marked value, which is
    // itself a reported edit, and counting that would make every case read as two.
    final StringBuilder atInsert = markedBuilder(original);
    final int insertBefore = atInsert.length();
    assertEquals(1, events(() -> TaintPropagation.propagateInsertValue(atInsert, 0, payload, insertBefore)),
        "insert reports one INSERT");
    final StringBuilder atReplace = markedBuilder(original);
    final int replaceBefore = atReplace.length();
    assertEquals(1, events(() -> TaintPropagation.propagateReplace(atReplace, 0, 2, payload, replaceBefore)),
        "replace reports one REPLACE");
    final StringBuilder atDelete = markedBuilder(original);
    assertEquals(1, events(() -> TaintPropagation.propagateDelete(atDelete, 0, 1, original.length())),
        "delete reports one DELETE");
    final StringBuilder atSetLength = markedBuilder(original);
    assertEquals(1, events(() -> TaintPropagation.propagateSetLength(atSetLength, 3)),
        "setLength reports the clip it applied");
    final StringBuilder atReverse = markedBuilder(original);
    assertEquals(1, events(() -> TaintPropagation.propagateReverse(atReverse)),
        "reverse reports its mirror");
    assertEquals(1, events(() -> TaintPropagation.propagateJoin(
            tagged("a") + "," + tagged("b"), tagged("a"), tagged("b"))),
        "join reports the whole-value formatting it did");
    assertEquals(1, events(() -> TaintPropagation.propagateSubsequence(
            tagged("wrest").substring(1, 5), tagged("wrest"), 1, 5)),
        "subSequence reports one SUBSET");
    assertEquals(1, events(() -> TaintPropagation.propagateTrim(
            padded.trim(), padded, 1, 1)),
        "trim reports one TRIM");
  }

  /** The op kinds are what a store maps to its geometry; a wrong kind is a wrong flow shape. */
  @Test
  void theReportedKindsMatchTheEdit() {
    String original = tagged("keep:");
    String payload = tagged("w");

    events(() -> TaintPropagation.propagateAppendObject(new StringBuilder(), payload, 0, 1));
    assertEquals(TaintBridge.OpKind.APPEND, observer.ops.get(0));

    // Rewrite-shaped edits need a marked receiver: a delete that leaves an empty shadow, or a
    // reverse that mirrors nothing, is not a taint step and must stay silent.
    StringBuilder inserted = markedBuilder(original);
    int insertedBefore = inserted.length();
    events(() -> TaintPropagation.propagateInsertValue(inserted, 0, payload, insertedBefore));
    assertEquals(TaintBridge.OpKind.INSERT, observer.ops.get(0));
    StringBuilder overwritten = markedBuilder(original);
    int replacedBefore = overwritten.length();
    events(() -> TaintPropagation.propagateReplace(overwritten, 0, 2, payload, replacedBefore));
    assertEquals(TaintBridge.OpKind.REPLACE, observer.ops.get(0));
    StringBuilder deleted = markedBuilder(original);
    events(() -> TaintPropagation.propagateDelete(deleted, 0, 1, deleted.length()));
    assertEquals(TaintBridge.OpKind.DELETE, observer.ops.get(0));
    StringBuilder clipped = markedBuilder(original);
    events(() -> TaintPropagation.propagateSetLength(clipped, 3));
    assertEquals(TaintBridge.OpKind.SUBSET, observer.ops.get(0));
    StringBuilder mirrored = markedBuilder(original);
    events(() -> TaintPropagation.propagateReverse(mirrored));
    assertEquals(TaintBridge.OpKind.KEEP, observer.ops.get(0));
    // replace(CS,CS) whose replacement keeps the payload: the rebuilt slices differ from the
    // source's, so the literal-replacement step is reported as REPLACE. (A replacement that
    // removes the payload yields a clean result; there is no taint step to report then.)
    String source = tagged("awa");
    String literal = source.replace("a", "b");
    events(() -> TaintPropagation.propagateReplaceExact(literal, source, "a", "b"));
    assertEquals(TaintBridge.OpKind.REPLACE, observer.ops.get(0));
  }

  /**
   * A literal replacement that rewrote the payload in place ("w" → "W"): the walk rebuilds no
   * surviving span, yet the text is still attacker-influenced. An empty write would silently
   * drop the mark, so the helper must decline and let the caller fall back to a whole-value KEEP.
   */
  @Test
  void aLiteralReplacementThatRewritesThePayloadReportsAnEmptyWalk() {
    // "w".replace("w","W") keeps no marked character: the result is the caller's own literal. The
    // walk therefore reports a REPLACE with an empty slice set, and the rate-limiting contract
    // (TaintValuePropagationTest.replaceExactDropsARemovedPayload) requires the helper to answer
    // true directly — a decline here would let the caller's whole-value KEEP re-taint "W".
    String receiver = tagged("w");
    final String result = receiver.replace("w", "W");
    final boolean[] walked = new boolean[1];
    int reported = events(() -> walked[0] = TaintPropagation.propagateReplaceExact(result, receiver, "w", "W"));
    assertTrue(walked[0], "the walk succeeds and writes its empty result");
    assertEquals(0, reported, "the result never carried a mark, so there is no slice change to report");
    assertFalse(Taint.isTainted(result), "no attacker character survives, so nothing stays marked");
  }

  /**
   * The duplicate-suppression rule itself: a second write of the exact slices, on the same value,
   * describes an edit already reported and must stay silent — while an in-place edit on a marked
   * receiver still reports even when the slice arithmetic lands where it started.
   */
  @Test
  void aSecondDescriptionOfOneEditReportsNothing() {
    String payload = tagged("keep:");
    ArrayList<TaintBridge.Range> source = ranges(payload);
    assertNotNull(source);
    final String target = new String(payload);

    assertEquals(1, events(() -> TaintBridge.setRanges(
            target, new ArrayList<>(source), TaintBridge.OpKind.KEEP, payload, 0, 0)),
        "the first write is one reported edit");
    assertEquals(0, events(() -> TaintBridge.setRanges(
            target, new ArrayList<>(source), TaintBridge.OpKind.KEEP, payload, 0, 0)),
        "the second description of the same slices adds no node");

    // A marked builder whose text is its own mirror: nothing differs in the slices, yet the edit
    // really ran on the receiver, which is the JDK's returning-the-receiver case.
    final StringBuilder symmetric = new StringBuilder("ba" + payload + "ab");
    // Actually append the payload so the marked window is on the builder's own index space.
    TaintPropagation.propagateAppend(symmetric, payload, 4);
    assertEquals(1, events(() -> TaintPropagation.propagateReverse(symmetric)),
        "an in-place edit on the marked receiver reports even when the slices land unchanged");
    assertFalse(ranges(symmetric).isEmpty(), "the marks survive the mirror");
  }

  /** No mark, no node: an untainted value's in-place edit must not send an empty step to the seam. */
  @Test
  void anUnmarkedValueReportsNothing() {
    final StringBuilder clean = new StringBuilder("plain text");
    assertEquals(0, events(() -> TaintPropagation.propagateDelete(clean, 0, 2, clean.length())),
        "a clean builder's delete is not a taint step");
    assertEquals(0, events(() -> TaintPropagation.propagateTransform("PLAIN", "plain")),
        "an unmarked source yields no event");
  }

  /** An observer failure must not lose the marks the helper already wrote. */
  @Test
  void anObserverFailureDoesNotLoseTheMarks() {
    String payload = tagged("w");
    final String result = payload + "x";
    final int[] delivered = {0};
    TaintBridge.PropagationObserver failing =
        (op, from, resultValue, a, b) -> {
          delivered[0]++;
          throw new IllegalStateException("observer failure");
        };
    TaintBridge.addPropagationObserver(failing);
    try {
      TaintPropagation.propagateConcat(result, payload, "x");
    } finally {
      TaintBridge.removePropagationObserver(failing);
    }
    assertTrue(delivered[0] >= 1, "the observer was reached before it threw");
    assertTrue(TaintBridge.hasAnyMark(result), "the marks survive an observer failure");
  }
}
