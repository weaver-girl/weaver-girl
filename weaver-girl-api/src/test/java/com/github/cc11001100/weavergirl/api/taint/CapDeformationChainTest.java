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
 * A long deformation chain under the per-scope mark cap.
 *
 * <p>The cap is a memory guard: one intermediate String is marked per step, and without trimming
 * a 30k-step append loop pinned hundreds of MB after a full GC. The trim must never cost the value
 * at the end of the chain its taint — that is the one the application is about to hand to a sink.
 */
class CapDeformationChainTest {

  @BeforeEach
  void open() {
    TaintBridge.setMaxMarksPerScope(0);
    Taint.openScope();
  }

  @AfterEach
  void close() {
    TaintBridge.setMaxMarksPerScope(0);
    Taint.closeScope();
  }

  /** The end of a long same-source chain keeps its taint, its slice, and its sink report. */
  @Test
  void theEndOfALongAppendChainStillReachesASinkUnderTheCap() {
    TaintBridge.setMaxMarksPerScope(2_000);
    String q = new String("1 OR 1=1");
    Taint.tag(q, "http.parameter:q");

    String acc = q;
    for (int i = 0; i < 30_000; i++) {
      String next = acc + "x";
      TaintPropagation.propagateConcat(next, acc, "x");
      acc = next;
    }

    assertTrue(Taint.isTainted(acc), "the chain's result must stay tainted under the cap");
    List<TaintRange> ranges = Taint.ranges(acc);
    assertEquals(1, ranges.size(), "the same source stays one slice: " + ranges);
    assertEquals("http.parameter:q", ranges.get(0).getSource());
    // The slice is the source's own text, not the whole grown result: propagation copies the
    // source's spans, and the appended "x"s are clean. This is the base engine's slice semantics.
    assertEquals(0, ranges.get(0).getStart());
    assertEquals("1 OR 1=1".length(), ranges.get(0).getEnd());
    assertTrue(
        TaintPropagation.observeSink(TaintBridge.SINK_SQL, acc),
        "the sink at the end of the chain must report");
  }

  /** A short chain below the cap is untouched: the exact slices are preserved. */
  @Test
  void aChainBelowTheCapKeepsItsExactSlices() {
    TaintBridge.setMaxMarksPerScope(2_000);
    String q = new String("1 OR 1=1");
    Taint.tag(q, "http.parameter:q");
    String acc = q;
    for (int i = 0; i < 100; i++) {
      String next = acc + "x";
      TaintPropagation.propagateConcat(next, acc, "x");
      acc = next;
    }
    assertEquals(1, Taint.ranges(acc).size());
    assertEquals("http.parameter:q", Taint.ranges(acc).get(0).getSource());
  }

  /**
   * The cost of a chain is bounded, not the sum of its intermediates: with a cap the table stops
   * at the cap instead of holding one entry per step.
   */
  @Test
  void theMarkTableStopsAtTheCapInsteadOfOnePerStep() throws Exception {
    TaintBridge.setMaxMarksPerScope(200);
    String q = new String("1 OR 1=1");
    Taint.tag(q, "http.parameter:q");
    String acc = q;
    for (int i = 0; i < 2_000; i++) {
      String next = acc + "x";
      TaintPropagation.propagateConcat(next, acc, "x");
      acc = next;
    }
    int tableSize = markTableSize();
    assertTrue(tableSize <= 200, "the table exceeded its cap: " + tableSize);
    assertTrue(Taint.isTainted(acc), "the final value is still marked");
    assertFalse(Taint.ranges(acc).isEmpty(), "the final value's slice survives");
  }

  /** Reads the live scope's mark-table size through the bridge's own package-private state. */
  private static int markTableSize() throws Exception {
    java.lang.reflect.Field stackField = TaintBridge.class.getDeclaredField("STACK");
    stackField.setAccessible(true);
    java.lang.ThreadLocal<?> stack = (java.lang.ThreadLocal<?>) stackField.get(null);
    java.util.ArrayDeque<?> deque = (java.util.ArrayDeque<?>) stack.get();
    Object scope = deque.peekFirst();
    java.lang.reflect.Field marksField = scope.getClass().getDeclaredField("marks");
    marksField.setAccessible(true);
    return ((java.util.Map<?, ?>) marksField.get(scope)).size();
  }

  /** A clean value stays clean under the cap (no reclaim ever invents a mark). */
  @Test
  void aCleanChainStaysCleanUnderTheCap() {
    TaintBridge.setMaxMarksPerScope(200);
    String acc = "c";
    for (int i = 0; i < 2_000; i++) {
      String next = acc + "x";
      TaintPropagation.propagateConcat(next, acc, "x");
      acc = next;
    }
    assertFalse(Taint.isTainted(acc));
    assertTrue(Taint.ranges(acc).isEmpty());
  }

  /** Several sources at the end of the chain all survive the trim. */
  @Test
  void everySourceLabelSurvivesTheTrim() {
    TaintBridge.setMaxMarksPerScope(200);
    String a = new String("A");
    String b = new String("B");
    Taint.tag(a, "http.parameter:a");
    Taint.tag(b, "http.parameter:b");
    String acc = a + b;
    TaintPropagation.propagateConcat(acc, a, b);
    for (int i = 0; i < 2_000; i++) {
      String next = acc + "x";
      TaintPropagation.propagateConcat(next, acc, "x");
      acc = next;
    }
    List<TaintRange> ranges = Taint.ranges(acc);
    List<String> labels = new ArrayList<String>();
    for (TaintRange range : ranges) {
      if (!labels.contains(range.getSource())) {
        labels.add(range.getSource());
      }
    }
    assertNotNull(labels);
    assertTrue(labels.contains("http.parameter:a"), "source a survived: " + labels);
    assertTrue(labels.contains("http.parameter:b"), "source b survived: " + labels);
  }
}
