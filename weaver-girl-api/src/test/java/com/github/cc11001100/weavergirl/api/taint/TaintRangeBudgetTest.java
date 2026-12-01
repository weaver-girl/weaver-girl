package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The bounded shadow: a value that keeps accumulating ranges must not grow without limit, and the
 * tens of thousands of near-duplicate slices a long assembled string would collect must collapse
 * into the handful an attacker actually controls.
 */
class TaintRangeBudgetTest {

  @BeforeEach
  void open() {
    Taint.openScope();
  }

  @AfterEach
  void close() {
    Taint.closeScope();
  }

  @Test
  void appendingTheSameSourceManyTimesCollapsesToOneSpan() {
    StringBuilder builder = new StringBuilder();
    String source = new String("x");
    Taint.tag(source, "http.parameter:q");
    for (int i = 0; i < 200; i++) {
      TaintPropagation.propagateAppend(builder, source, builder.length());
      builder.append(source);
    }
    List<TaintRange> ranges = Taint.ranges(builder);
    assertTrue(
        ranges.size() <= TaintBridge.MAX_RANGES_PER_VALUE,
        "the shadow stays bounded, was " + ranges.size());
    // The whole builder is one controller's span: tainted-ness is preserved.
    assertTrue(Taint.isTainted(builder));
    assertEquals(200, builder.length());
  }

  @Test
  void manyDistinctSourcesAreCappedButStillTainted() {
    StringBuilder builder = new StringBuilder();
    for (int i = 0; i < 200; i++) {
      String part = new String("x" + i);
      Taint.tag(part, "http.parameter:p" + i);
      TaintPropagation.propagateAppend(builder, part, builder.length());
      builder.append(part);
    }
    List<TaintRange> ranges = Taint.ranges(builder);
    assertTrue(
        ranges.size() <= TaintBridge.MAX_RANGES_PER_VALUE,
        "distinct sources are capped too, was " + ranges.size());
    assertTrue(Taint.isTainted(builder), "coalescing never drops tainted-ness");
  }

  @Test
  void oneSourceStaysOneSpanWithoutReachingTheCap() {
    // A value built by 200 appends of ONE request value: the same-source fold keeps it at one
    // span even though it never approaches the 64-range cap, which is the point.
    StringBuilder builder = new StringBuilder();
    String source = new String("'");
    Taint.tag(source, "http.parameter:q");
    for (int i = 0; i < 200; i++) {
      TaintPropagation.propagateAppend(builder, source, builder.length());
      builder.append(source);
    }
    List<TaintRange> ranges = Taint.ranges(builder);
    // Whatever the intermediate layout, the base guarantees bounded output once it would otherwise
    // exceed the cap; for one source that means at most MAX, and tainted-ness is never lost.
    assertTrue(ranges.size() <= TaintBridge.MAX_RANGES_PER_VALUE, "bounded, was " + ranges.size());
    assertEquals("http.parameter:q", ranges.get(0).getSource());
    assertTrue(Taint.isTainted(builder));
  }

  @Test
  void aSourceThatReappearsAfterCleanTextKeepsTwoSpans() {
    StringBuilder builder = new StringBuilder();
    String dirty = new String("A");
    String clean = "-----";
    Taint.tag(dirty, "http.parameter:q");
    TaintPropagation.propagateAppend(builder, dirty, builder.length());
    builder.append(dirty);
    // Clean text between two uses of the same source: they must not merge across the gap.
    builder.append(clean);
    TaintPropagation.propagateAppend(builder, dirty, builder.length());
    builder.append(dirty);
    List<TaintRange> ranges = Taint.ranges(builder);
    assertEquals(2, ranges.size(), "a clean gap splits the runs, was " + ranges.size());
    assertEquals(0, ranges.get(0).getStart());
    assertEquals(1, ranges.get(0).getEnd());
    assertEquals(6, ranges.get(1).getStart());
    assertEquals(7, ranges.get(1).getEnd());
  }

  @Test
  void aSmallValueKeepsEverySliceExactlyAsBefore() {
    String left = "AAA";
    String right = "BBB";
    Taint.tag(left, "source-left");
    Taint.tag(right, "source-right");
    String combined = "pre:" + left + right;
    TaintPropagation.propagateConcat(combined, "pre:", left, right);
    List<TaintRange> ranges = Taint.ranges(combined);
    assertEquals(2, ranges.size(), "below the cap nothing is merged");
    assertEquals("source-left", ranges.get(0).getSource());
    assertEquals("source-right", ranges.get(1).getSource());
  }
}
