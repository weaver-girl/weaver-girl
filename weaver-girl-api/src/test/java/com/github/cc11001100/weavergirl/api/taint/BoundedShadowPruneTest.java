package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * What the bounded shadow promises when a value carries more material than it can keep.
 *
 * <p>A value built from thousands of request fragments is the case the cap exists for. Two
 * properties have to survive the trim, and the tests below pin them:
 *
 * <ul>
 *   <li><b>No dropped source (no false negative).</b> Every source label that reached the value is
 *       still readable from it, because a dropped label is a missed vulnerability.
 *   <li><b>Bounded entry count.</b> A value never holds an unbounded number of spans, because an
 *       unbounded span list is the memory growth that makes the agent a liability.
 * </ul>
 *
 * <p>Precision is the price: the surviving span may cover clean text the original did not. That is
 * a false positive the report tolerates, and it is asserted below so a future change that silently
 * trades the other way (drops coverage to stay precise) fails here.
 */
class BoundedShadowPruneTest {

  @BeforeEach
  void open() {
    Taint.openScope();
  }

  @AfterEach
  void close() {
    Taint.closeScope();
  }

  /** Thousands of same-source fragments collapse, keep one span, and stay tainted. */
  @Test
  void thousandsOfFragmentsOfOneSourceBecomeOneSpan() {
    StringBuilder text = new StringBuilder();
    String[] parts = new String[4_000];
    for (int i = 0; i < parts.length; i++) {
      parts[i] = i % 2 == 0 ? new String("T") : "c";
      if (i % 2 == 0) {
        Taint.tag(parts[i], "http.parameter:p");
      }
      text.append(parts[i]);
    }
    String joined = text.toString();
    TaintPropagation.propagateConcat(joined, parts);

    List<TaintRange> ranges = Taint.ranges(joined);
    assertTrue(ranges.size() <= TaintBridge.MAX_RANGES_PER_VALUE, "bounded: " + ranges.size());
    assertTrue(Taint.isTainted(joined), "the value stays tainted");
    assertEquals(1, TaintBridge.sources(joined).size(), "the one source survives");
    assertTrue(
        TaintPropagation.observeSink(TaintBridge.SINK_SQL, joined),
        "a sink on the whole value still reports");
  }

  /** Thousands of distinct sources: one entry, but every source is still readable. */
  @Test
  void thousandsOfDistinctSourcesStayBoundedWithoutLosingALabel() {
    StringBuilder text = new StringBuilder();
    String[] parts = new String[1_000];
    StringBuilder expected = new StringBuilder();
    for (int i = 0; i < parts.length; i++) {
      parts[i] = new String(String.valueOf((char) ('a' + (i % 26))));
      Taint.tag(parts[i], "src:" + i);
      text.append(parts[i]);
      if (i > 0) {
        expected.append('|');
      }
      expected.append("src:").append(i);
    }
    String joined = text.toString();
    TaintPropagation.propagateConcat(joined, parts);

    List<TaintRange> ranges = Taint.ranges(joined);
    assertTrue(
        ranges.size() <= TaintBridge.MAX_RANGES_PER_VALUE,
        "bounded even with 1000 distinct sources: " + ranges.size());
    assertTrue(Taint.isTainted(joined));
    // The joined label carries every origin: no source was dropped to make the value fit.
    String label = ranges.get(0).getSource();
    assertTrue(label.contains("src:0"), "first source survives: " + label);
    assertTrue(label.contains("src:999"), "last source survives: " + label);
  }

  /** A short value far under the cap is untouched: the exact slices stay exact. */
  @Test
  void aValueUnderTheCapKeepsItsExactSlices() {
    String source = new String("abcdefgh");
    Taint.tag(source, "http.parameter:s");
    String x = source.substring(0, 2);
    TaintPropagation.propagateSubstring(x, source, 0, 2);
    String y = source.substring(6, 8);
    TaintPropagation.propagateSubstring(y, source, 6, 8);
    String joined = x + "____" + y;
    TaintPropagation.propagateConcat(
        joined, x, "____", y);

    List<TaintRange> ranges = Taint.ranges(joined);
    assertEquals(2, ranges.size(), "two separated windows stay two spans");
    assertEquals(0, ranges.get(0).getStart());
    assertEquals(2, ranges.get(0).getEnd());
    assertEquals(6, ranges.get(1).getStart());
    assertEquals(8, ranges.get(1).getEnd());
  }
}
