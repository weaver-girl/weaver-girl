package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The sink check's hot path: what it does, not how fast — the two behaviours the optimisation
 * depends on, so a future change cannot silently reintroduce the work.
 */
class TaintSinkFastPathTest {

  private final List<String> findings = new ArrayList<>();
  private TaintBridge.SinkObserver observer;

  @BeforeEach
  void setUp() {
    Taint.openScope();
    observer =
        (source, sinkKind, argument, start, end) -> findings.add(sinkKind + ":" + source);
    TaintBridge.addObserver(observer);
  }

  @AfterEach
  void tearDown() {
    TaintBridge.removeObserver(observer);
    Taint.closeScope();
  }

  @Test
  void aCleanValueNeverReachesTheObserver() {
    assertEquals(false, Taint.sink("sql", new String("clean")));
    assertEquals(
        new ArrayList<String>(),
        findings,
        "an untainted value must not be shipped to the observer at all");
  }

  @Test
  void aTaintedValueStillReachesIt() {
    String value = new String("x");
    Taint.tag(value, "http.parameter:q");
    assertTrue(Taint.sink("sql", value));
    assertEquals(1, findings.size());
  }

  @Test
  void aSinkStillAnswersTaintWithNoObserver() {
    // RASP reads the boolean; a deployment with no reporting still must decide. Dropping the
    // observer must not turn a tainted sink into a clean one.
    TaintBridge.removeObserver(observer);
    String value = new String("x");
    Taint.tag(value, "http.parameter:q");
    assertTrue(Taint.sink("sql", value), "the taint decision must not depend on an observer");
    assertEquals(0, findings.size());
  }

  @Test
  void anyTaintedAnswersWithoutShippingAFinding() {
    String value = new String("x");
    Taint.tag(value, "http.parameter:q");
    assertTrue(Taint.anyTainted(value));
    assertEquals(0, findings.size(), "a block decision must not produce a finding");
  }

  @Test
  void anyTaintedWalksCollectionShapes() {
    String value = new String("x");
    Taint.tag(value, "http.parameter:q");
    String[] array = {value};
    assertTrue(Taint.anyTainted(array), "an array element's taint must count");
    java.util.List<String> list = java.util.Collections.singletonList(value);
    assertTrue(Taint.anyTainted(list), "a list element's taint must count");
  }

  @Test
  void anyTaintedOnACleanValueIsFalse() {
    assertFalse(Taint.anyTainted(new String("clean")));
    assertFalse(Taint.anyTainted((Object) null));
  }

  /** {@code toString} throws: only a block-only sink may avoid calling it. */
  public static final class HostileToString {
    @Override
    public String toString() {
      throw new IllegalStateException("toString must not run for a block-only sink");
    }
  }

  @Test
  void aBlockOnlySinkAnswersTaintWithoutAnObserver() {
    TaintBridge.removeObserver(observer);
    String value = new String("x");
    Taint.tag(value, "http.parameter:q");

    // No observer: the taint question is still answered, and nothing is reported.
    assertTrue(Taint.sink("sql", value));
    assertTrue(Taint.anyTainted(value));
    assertEquals(0, findings.size());
  }

  @Test
  void aHostileToStringDoesNotEscapeAnObservation() {
    HostileToString value = new HostileToString();
    Taint.tag(value, "http.parameter:q");
    // With an observer the sink renders the value; the render throws, and the engine must report
    // by identity instead of letting the exception reach the application.
    assertTrue(Taint.sink("sql", value));
  }

  @Test
  void aSinkWithNoScopeAnswersClean() {
    Taint.closeScope();
    assertFalse(Taint.sink("sql", new String("x")));
  }
}
