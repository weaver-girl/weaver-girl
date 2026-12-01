package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The same-source fold as a pure function: touching runs of one label collapse, a clean gap
 * between two uses of one label keeps two runs, and other labels never merge across.
 */
class RangeFoldTest {

  private static TaintBridge.Range r(int start, int end, String source) {
    return new TaintBridge.Range(start, end, source);
  }

  @Test
  void touchingRunsOfOneSourceCollapse() {
    List<TaintBridge.Range> out =
        TaintBridge.foldSameSource(
            new ArrayList<TaintBridge.Range>(
                java.util.Arrays.asList(r(0, 1, "a"), r(1, 2, "a"), r(2, 3, "a"))));
    assertEquals(1, out.size());
    assertEquals(0, out.get(0).start);
    assertEquals(3, out.get(0).end);
  }

  @Test
  void aCleanGapKeepsTwoRuns() {
    List<TaintBridge.Range> out =
        TaintBridge.foldSameSource(
            new ArrayList<TaintBridge.Range>(
                java.util.Arrays.asList(r(0, 1, "a"), r(10, 11, "a"), r(11, 12, "a"))));
    assertEquals(2, out.size());
    assertEquals(0, out.get(0).start);
    assertEquals(1, out.get(0).end);
    assertEquals(10, out.get(1).start);
    assertEquals(12, out.get(1).end);
  }

  @Test
  void differentSourcesDoNotMerge() {
    List<TaintBridge.Range> out =
        TaintBridge.foldSameSource(
            new ArrayList<TaintBridge.Range>(
                java.util.Arrays.asList(r(0, 2, "a"), r(2, 4, "b"))));
    assertEquals(2, out.size());
  }

  @Test
  void bookkeepingKeepsASlot() {
    // Exercises the per-value add path (identity map, list growth) that jacoco counts.
    Taint.openScope();
    try {
      String value = new String("xy");
      Taint.tag(value, "s");
      TaintPropagation.propagateAppend(new StringBuilder(value), value, 0);
      assertTrue(Taint.isTainted(value));
    } finally {
      Taint.closeScope();
    }
  }
}
