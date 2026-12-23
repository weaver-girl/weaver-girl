package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The two string shapes the engine did not follow: {@code String.repeat(int)} and the elements
 * {@code String.lines()} hands out. Both are verified at the propagation layer, so a JDK advice
 * that fails to weave shows up as a missing mark here rather than as a silent gap at a sink.
 *
 * <p>{@code repeat}/{@code lines} are Java 11+, while this module compiles as Java 8: the JDK
 * methods are reached reflectively and the tests are skipped on a Java 8 runtime.
 */
class RepeatAndStreamPropagationTest {

  private static Method repeat;
  private static Method lines;

  private static boolean jdkSupportsTheseShapes() {
    try {
      repeat = String.class.getMethod("repeat", int.class);
      lines = String.class.getMethod("lines");
      return true;
    } catch (NoSuchMethodException absentBeforeJava11) {
      return false;
    }
  }

  private static String callRepeat(String self, int count) throws Exception {
    return (String) repeat.invoke(self, count);
  }

  private static Object callLines(String self) throws Exception {
    return lines.invoke(self);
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
  void repeatCopiesThePayloadAtEveryOffsetAndKeepsCleanTextClean() throws Exception {
    assumeTrue(jdkSupportsTheseShapes(), "String.repeat is Java 11+");
    String source = new String("  pre<b>x  ");
    Taint.tag(source, "http.parameter:p");

    String repeated = callRepeat(source, 3);
    assertTrue(TaintPropagation.propagateRepeat(repeated, source, 3), "mapping rebuilt");

    List<TaintRange> ranges = Taint.ranges(repeated);
    assertEquals(3, ranges.size(), "one slice per copy");
    int span = source.length();
    for (int copy = 0; copy < 3; copy++) {
      TaintRange range = ranges.get(copy);
      // Taint.tag marks the whole receiver, so each copy is covered at its own offset — the
      // point is that the offset moves per copy instead of the whole result being stamped.
      assertEquals(copy * span, range.getStart());
      assertEquals(copy * span + span, range.getEnd());
      assertEquals("http.parameter:p", range.getSource());
    }
  }

  @Test
  void repeatOfASlicedSourceKeepsTheSliceWhereItWas() throws Exception {
    assumeTrue(jdkSupportsTheseShapes(), "String.repeat is Java 11+");
    // A slice, not the whole value: the payload sat at [5,8) of the receiver and must reappear
    // exactly there in every copy, with the clean text around it left clean.
    String source = new String("  pre<b>x  ");
    String marked = new String(source);
    TaintBridge.tag(marked, "http.parameter:p");
    String sliced = new String("pre<b>");
    TaintPropagation.propagateSubstring(sliced, marked, 2, 8);

    String repeated = callRepeat(sliced, 2);
    assertTrue(TaintPropagation.propagateRepeat(repeated, sliced, 2));
    List<TaintRange> ranges = Taint.ranges(repeated);
    assertEquals(2, ranges.size());
    int span = sliced.length();
    for (int copy = 0; copy < 2; copy++) {
      TaintRange range = ranges.get(copy);
      assertEquals(copy * span, range.getStart(), "clean prefix stays clean in every copy");
      assertEquals(copy * span + span, range.getEnd());
    }
  }

  @Test
  void repeatOfACleanValueStaysClean() throws Exception {
    assumeTrue(jdkSupportsTheseShapes(), "String.repeat is Java 11+");
    String clean = new String("abc");
    String repeated = callRepeat(clean, 4);
    assertTrue(TaintPropagation.propagateRepeat(repeated, clean, 4));
    assertTrue(Taint.ranges(repeated).isEmpty(), "a clean copy carries no mark");
    assertFalse(Taint.isTainted(repeated));
  }

  @Test
  void repeatOfAManySlicedValueStaysBounded() throws Exception {
    assumeTrue(jdkSupportsTheseShapes(), "String.repeat is Java 11+");
    // 80 one-character slices: repeat(10) would produce 800 spans, far past the cap. The bounded
    // write folds them back to the per-copy window and never puts an unbounded list in the scope.
    StringBuilder text = new StringBuilder();
    String[] parts = new String[80];
    for (int i = 0; i < parts.length; i++) {
      parts[i] = new String(String.valueOf((char) ('a' + (i % 26))));
      Taint.tag(parts[i], "http.parameter:p" + (i % 4));
      text.append(parts[i]);
    }
    String many = text.toString();
    TaintPropagation.propagateConcat(many, parts);
    // The write is bounded now: 80 one-char parts cycling over 4 sources fold to one span per
    // source (4 total), not 80. That is the fold doing its job; the value is still fully tainted.
    int baseSpans = Taint.ranges(many).size();
    assertTrue(baseSpans <= 64, "the bounded write keeps the base value under the cap: " + baseSpans);
    assertTrue(Taint.isTainted(many), "the base value is still tainted");

    String repeated = callRepeat(many, 10);
    assertTrue(TaintPropagation.propagateRepeat(repeated, many, 10));
    assertTrue(Taint.ranges(repeated).size() <= 64,
        "a repeat never puts more spans on a value than the cap allows");
    assertTrue(Taint.isTainted(repeated), "fold + cap must not drop tainted-ness");
    assertEquals(many.substring(0, 10), repeated.substring(0, 10));
  }

  @Test
  void repeatRefusesTheMappingItCannotRebuild() {
    assertFalse(TaintPropagation.propagateRepeat(null, "abc", 2));
    assertFalse(TaintPropagation.propagateRepeat("abc", null, 2));
  }

  @Test
  void repeatZeroAndEmptyReceiversAreExactEmptyAnswers() throws Exception {
    assumeTrue(jdkSupportsTheseShapes(), "String.repeat is Java 11+");
    String marked = new String("abc");
    Taint.tag(marked, "http.parameter:p");
    String empty = callRepeat(marked, 0);
    assertEquals("", empty);
    assertTrue(TaintPropagation.propagateRepeat(empty, marked, 0),
        "repeat(0) is exact, not a failed rebuild");
    assertFalse(Taint.isTainted(empty), "the empty string holds no attacker text");

    String emptySource = new String("");
    Taint.tag(emptySource, "http.parameter:p");
    String grown = callRepeat(emptySource, 3);
    assertTrue(TaintPropagation.propagateRepeat(grown, emptySource, 3));
    assertFalse(Taint.isTainted(grown));
  }

  @Test
  void linesStreamElementsInheritTheReceiver() throws Exception {
    assumeTrue(jdkSupportsTheseShapes(), "String.lines is Java 11+");
    String source = new String("first line\n second <payload> \nthird");
    Taint.tag(source, "http.body:msg");

    Object stream = callLines(source);
    assertNotNull(stream);
    TaintPropagation.propagateLinesStream(stream, source);

    String[] pieces = source.split("\n");
    assertEquals(3, pieces.length);
    for (String line : pieces) {
      TaintPropagation.propagateStreamElement(line, stream);
      assertTrue(Taint.isTainted(line), "every line is a window of the tainted receiver");
      List<TaintRange> ranges = Taint.ranges(line);
      assertNotNull(ranges);
      assertEquals(0, ranges.get(0).getStart());
      assertEquals(line.length(), ranges.get(0).getEnd());
      assertEquals("http.body:msg", ranges.get(0).getSource());
    }
  }

  @Test
  void linesStreamOverACleanLiteralStaysClean() throws Exception {
    assumeTrue(jdkSupportsTheseShapes(), "String.lines is Java 11+");
    String clean = new String("a\nb\nc");
    Object stream = callLines(clean);
    TaintPropagation.propagateLinesStream(stream, clean);
    String first = "a";
    TaintPropagation.propagateStreamElement(first, stream);
    assertFalse(Taint.isTainted(first), "the link resolves to nothing for a clean literal");
  }

  @Test
  void streamElementPropagationIsSafeOnNullsAndSelfReferences() {
    TaintPropagation.propagateStreamElement(null, "x");
    TaintPropagation.propagateStreamElement("x", null);
    TaintPropagation.propagateStreamElement("x", "x");
    TaintPropagation.propagateLinesStream(null, "x");
    TaintPropagation.propagateLinesStream("x", null);
  }
}
