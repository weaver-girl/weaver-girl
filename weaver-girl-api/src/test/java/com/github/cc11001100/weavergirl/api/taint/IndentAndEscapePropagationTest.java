package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.reflect.Method;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code String.indent}/{@code stripIndent}/{@code translateEscapes} are Java 11+/15+ shapes the
 * engine follows by whole-value inheritance. This pins the wiring so removing the advice shows up
 * here as a clean result instead of at a sink as a silent gap.
 */
class IndentAndEscapePropagationTest {

  private static Method indent;
  private static Method stripIndent;
  private static Method translateEscapes;

  private static boolean jdkSupports() {
    try {
      indent = String.class.getMethod("indent", int.class);
      stripIndent = String.class.getMethod("stripIndent");
      translateEscapes = String.class.getMethod("translateEscapes");
      return true;
    } catch (NoSuchMethodException absent) {
      return false;
    }
  }

  @BeforeEach
  void open() {
    Taint.openScope();
  }

  @AfterEach
  void close() {
    Taint.closeScope();
  }

  @Test
  void indentKeepsTheReceiverFlow() throws Exception {
    assumeTrue(jdkSupports(), "String.indent is Java 12+");
    String source = new String("  a<b  ");
    Taint.tag(source, "http.parameter:p");
    String indented = (String) indent.invoke(source, 2);
    TaintPropagation.propagateTransform(indented, source);
    assertTrue(Taint.isTainted(indented), "indent inherits the receiver's flow");
    assertFalse(Taint.ranges(indented).isEmpty());
    assertEquals("http.parameter:p", Taint.ranges(indented).get(0).getSource());
  }

  @Test
  void stripIndentAndTranslateEscapesKeepTheFlow() throws Exception {
    assumeTrue(jdkSupports(), "String.stripIndent is Java 12+, translateEscapes is Java 15+");
    String source = new String("a b\nc");
    Taint.tag(source, "http.body:x");
    String stripped = (String) stripIndent.invoke(source);
    TaintPropagation.propagateTransform(stripped, source);
    assertTrue(Taint.isTainted(stripped), "stripIndent inherits the flow");

    String escaped = new String("a\\tb");
    Taint.tag(escaped, "http.parameter:e");
    String decoded = (String) translateEscapes.invoke(escaped);
    TaintPropagation.propagateTransform(decoded, escaped);
    assertTrue(Taint.isTainted(decoded), "translateEscapes inherits the flow");
  }
}
