package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A flow reported N times in one request is one finding, not N. */
class TaintSinkDedupeTest {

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
  void theSameValuePrintedInALoopReportsOnce() {
    String value = new String("x");
    Taint.tag(value, "http.parameter:q");
    for (int i = 0; i < 1000; i++) {
      Taint.sink("log-render", value);
    }
    assertEquals(1, findings.size(), "one flow is one finding, not one per render: " + findings);
    assertTrue(findings.get(0).equals("log-render:http.parameter:q"));
  }

  @Test
  void aDifferentSinkStillReports() {
    String value = new String("x");
    Taint.tag(value, "http.parameter:q");
    Taint.sink("log-render", value);
    Taint.sink("sql", value);
    assertEquals(2, findings.size(), "each sink family reports the flow once: " + findings);
  }

  @Test
  void aDifferentValueStillReports() {
    String a = new String("x");
    String b = new String("x");
    Taint.tag(a, "http.parameter:q");
    Taint.tag(b, "http.parameter:q");
    Taint.sink("log-render", a);
    Taint.sink("log-render", b);
    assertEquals(2, findings.size(), "two distinct values are two flows: " + findings);
  }

  @Test
  void aNewScopeReportsAgain() {
    String value = new String("x");
    Taint.tag(value, "http.parameter:q");
    Taint.sink("log-render", value);
    assertEquals(1, findings.size());

    Taint.closeScope();
    Taint.openScope();
    findings.clear();
    Taint.tag(value, "http.parameter:q");
    Taint.sink("log-render", value);
    assertEquals(1, findings.size(), "a new request has no memory of the previous one");
  }
}
