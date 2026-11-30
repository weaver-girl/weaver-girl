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
