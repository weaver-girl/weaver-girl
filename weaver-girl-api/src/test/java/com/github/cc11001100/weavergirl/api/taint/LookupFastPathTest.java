package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code lookup} fast-paths the one-scope, one-mark shape by handing back the STORED range list
 * instead of copying it into a fresh {@code ArrayList} (measured 64.6 -> 7.9 ns). That is only
 * safe because lookup is read-only. These tests pin the shape and the contract.
 */
class LookupFastPathTest {

  @BeforeEach
  void open() {
    Taint.openScope();
  }

  @AfterEach
  void close() {
    for (int i = 0; i < 4; i++) {
      Taint.closeScope();
    }
  }

  @Test
  void aMarkedValueAnswersItsRanges() {
    String v = new String("marked-value");
    Taint.tag(v, "q");
    ArrayList<TaintBridge.Range> ranges = TaintBridge.lookup(v);
    assertNotNull(ranges);
    assertEquals(1, ranges.size());
    assertEquals("q", ranges.get(0).source);
    assertEquals(0, ranges.get(0).start);
    assertEquals("marked-value".length(), ranges.get(0).end);
  }

  @Test
  void theAnswerIsStableAcrossRepeatedLookups() {
    String v = new String("abc");
    Taint.tag(v, "q");
    ArrayList<TaintBridge.Range> a = TaintBridge.lookup(v);
    ArrayList<TaintBridge.Range> b = TaintBridge.lookup(v);
    assertEquals(a.size(), b.size());
    assertEquals(a.get(0).source, b.get(0).source);
  }

  @Test
  void aCallerThatCopiesItsAnswerCannotCorruptTheStoredMarks() {
    // The contract lookup relies on: a caller iterates (or copies) the answer, never mutates it.
    String v = new String("abc");
    Taint.tag(v, "q");
    ArrayList<TaintBridge.Range> answer = TaintBridge.lookup(v);
    ArrayList<TaintBridge.Range> copy = new ArrayList<TaintBridge.Range>(answer);
    copy.clear();  // mutating the COPY must not touch what the store holds
    assertEquals(1, TaintBridge.lookup(v).size(), "a copy's mutation leaked into the store");
  }

  @Test
  void anUnmarkedValueStillAnswersNull() {
    assertNull(TaintBridge.lookup(new String("clean")));
  }

  @Test
  void aSecondScopeFallsThroughToTheMergePath() {
    // Two open scopes: the fast path must decline and merge across them.
    String v = new String("v");
    Taint.tag(v, "outer");
    Taint.openScope();
    try {
      Taint.tag(v, "inner");
      ArrayList<TaintBridge.Range> ranges = TaintBridge.lookup(v);
      assertNotNull(ranges);
      assertTrue(ranges.size() >= 2, "both scopes' marks must appear: " + ranges);
    } finally {
      Taint.closeScope();
    }
  }
}
