package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A value can be safe for one sink family and dangerous for another. */
class TaintSinkExemptionTest {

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
  void anExemptionSilencesOnlyTheSinkItNames() {
    String value = new String("<b>x</b>");
    Taint.tag(value, "http.parameter:q");
    // The product HTML-escaped the value: safe for XSS, still dangerous for SQL.
    Taint.exemptFromSink(value, "http.parameter:q", "xss");

    Taint.sink("xss", value);
    Taint.sink("sql", value);

    assertEquals(1, findings.size(), "only the generic SQL sink may report: " + findings);
    assertTrue(findings.get(0).startsWith("sql:"), findings.toString());
  }

  @Test
  void anExemptionWithoutAScopeIsIgnored() {
    Taint.closeScope();
    assertFalse(TaintBridge.exemptFromSink("value", "http.parameter:q", "xss"));
  }

  @Test
  void anExemptionDoesNotAffectAnotherValue() {
    String escaped = new String("safe");
    String raw = new String("raw");
    Taint.tag(escaped, "http.parameter:q");
    Taint.tag(raw, "http.parameter:q");
    Taint.exemptFromSink(escaped, "http.parameter:q", "xss");

    Taint.sink("xss", raw);
    assertTrue(findings.stream().anyMatch(f -> f.equals("xss:http.parameter:q")),
        "an unexempted value must still report: " + findings);
  }

  @Test
  void anExemptionDiesWithTheScope() {
    String value = new String("v");
    Taint.tag(value, "http.parameter:q");
    Taint.exemptFromSink(value, "http.parameter:q", "xss");
    Taint.sink("xss", value);
    assertEquals(0, findings.size());

    Taint.closeScope();
    Taint.openScope();
    // A new request has no exemption, even if the same value object were reused (identity
    // storage is per scope).
    findings.clear();
    Taint.tag(value, "http.parameter:q");
    Taint.sink("xss", value);
    assertTrue(findings.stream().anyMatch(f -> f.equals("xss:http.parameter:q")),
        "a new scope must not inherit the old exemption: " + findings);
  }

  @Test
  void aNullExemptionIsIgnored() {
    assertFalse(Taint.exemptFromSink(null, "http.parameter:q", "xss"));
    assertFalse(Taint.exemptFromSink("v", null, "xss"));
    assertFalse(Taint.exemptFromSink("v", "http.parameter:q", null));
  }
}
