package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The value- and window-shaped propagation the 2026-12-06 round added: an exact window for
 * trim/replace/split, the primitive registry for parsed numbers and characters, the intern link,
 * the via chain that carries a compressed payload, and the stream-of link.
 *
 * <p>These cover the API half only. The advice half (that the JDK method actually calls these)
 * is asserted by the bench, whose 2812 cases run every shape end to end.
 */
class TaintValuePropagationTest {

  @BeforeEach
  void open() {
    Taint.openScope();
  }

  @AfterEach
  void close() {
    Taint.closeScope();
  }

  @Test
  void trimMovesSlicesAndDropsTheTrimmedAwayPart() {
    String raw = "abc";
    Taint.tag(raw, "param");
    String padded = "   " + raw + "   ";
    TaintPropagation.propagateConcat(padded, "   ", raw, "   ");

    String trimmed = padded.trim();
    assertTrue(TaintPropagation.propagateTrim(trimmed, padded, 3, 3));
    List<TaintRange> ranges = Taint.ranges(trimmed);
    assertEquals(1, ranges.size());
    assertEquals(0, ranges.get(0).getStart());
    assertEquals(3, ranges.get(0).getEnd());

    // Whitespace is not the payload: trimming it away must not produce a mark.
    String spaces = "   ";
    Taint.tag(spaces, "param2");
    String empty = spaces.trim();
    assertTrue(TaintPropagation.propagateTrim(empty, spaces, 3, 0));
    assertFalse(Taint.isTainted(empty));
  }

  @Test
  void replaceExactDropsARemovedPayload() {
    String raw = "abc";
    Taint.tag(raw, "param");

    String replacedAway = raw.replace("abc", "safe");
    assertTrue(TaintPropagation.propagateReplaceExact(replacedAway, raw, "abc", "safe"));
    assertFalse(Taint.isTainted(replacedAway), "the payload was replaced away");

    String kept = raw.replace("q", "z");
    assertTrue(TaintPropagation.propagateReplaceExact(kept, raw, "q", "z"));
    assertTrue(Taint.isTainted(kept), "no occurrence: the payload stays");
  }

  @Test
  void replaceExactDeclinesWhenTheReplacementCarriesThePayload() {
    // replaceAll compiles and matches a regex, so a woven internal can hand the helper a marked
    // replacement over a clean receiver. The walk cannot project the replacement's slices, so it
    // must decline; the caller's propagateTransform then keeps the payload as a whole-value mark.
    String receiver = "safe";
    String payload = new String("<script>");
    Taint.tag(payload, "param");

    String result = receiver.replace("safe", payload);
    assertFalse(TaintPropagation.propagateReplaceExact(result, receiver, "safe", payload),
        "a clean receiver means the walk has nothing to project");

    // The advice's fallback: the arguments' marks land as one whole-value KEEP.
    TaintPropagation.propagateTransform(result, receiver, "safe", payload);
    assertTrue(Taint.isTainted(result), "declining must not lose the payload");
  }

  @Test
  void replaceExactRefusesARegexShapedResult() {
    String raw = "abc";
    Taint.tag(raw, "param");
    String regex = raw.replaceAll("[a]", "safe");
    // "[a]" is not a literal substring of "abc", so the walk cannot line up.
    assertFalse(TaintPropagation.propagateReplaceExact(regex, raw, "[a]", "safe"));
  }

  @Test
  void splitLiteralKeepsTheCleanPieceClean() {
    String raw = "abc";
    Taint.tag(raw, "param");
    String receiver = "prefix:" + raw;
    TaintPropagation.propagateConcat(receiver, "prefix:", raw);

    String[] pieces = receiver.split(":");
    assertTrue(TaintPropagation.propagateSplitLiteral(pieces, receiver, ":"));
    assertFalse(Taint.isTainted(pieces[0]), "the piece before the separator is clean");
    assertTrue(Taint.isTainted(pieces[1]), "the piece holding the payload stays tainted");
  }

  @Test
  void splitLiteralHandlesEmptyPieces() {
    String raw = "a,,abc";
    Taint.tag(raw, "param");
    String[] pieces = raw.split(",");
    assertEquals(3, pieces.length);
    assertTrue(TaintPropagation.propagateSplitLiteral(pieces, raw, ","));
    assertTrue(Taint.isTainted(pieces[2]));
  }

  @Test
  void parsedNumberCarriesItsOrigin() {
    String text = "10086";
    Taint.tag(text, "param");
    int value = Integer.parseInt(text);
    TaintPropagation.propagateNumber(value, text);

    assertTrue(TaintPropagation.isTaintedNumber(value));
    String rendered = String.valueOf(value);
    TaintPropagation.propagateRendered(rendered, value);
    assertTrue(Taint.isTainted(rendered), "a rendered number keeps its origin");
  }

  @Test
  void parsedNumberFromTaggedTextNeedsNoParserCall() {
    String text = "42";
    Taint.tag(text, "param");
    // Tagging a numeric string registers the value itself, so a parser run elsewhere is covered.
    assertTrue(TaintPropagation.isTaintedNumber(Integer.valueOf(42)));
  }

  @Test
  void characterReadOutOfAStringIsRegistered() {
    String text = "q";
    Taint.tag(text, "param");
    char c = text.charAt(0);
    TaintPropagation.propagateCharCode(c, text);
    assertTrue(TaintPropagation.isTaintedNumber(Character.valueOf(c)));
    String rendered = String.valueOf(c);
    TaintPropagation.propagateRendered(rendered, Character.valueOf(c));
    assertTrue(Taint.isTainted(rendered));
  }

  @Test
  void internRecordsThePooledInstanceForThisRequest() {
    String fresh = new String("pooled-text");
    Taint.tag(fresh, "param");

    String interned = fresh.intern();
    TaintPropagation.propagateInternResult(fresh, interned);
    assertTrue(Taint.isTainted(interned));

    // The mark lives beside the pooled identity, not on it: closing the scope must forget it.
    Taint.closeScope();
    Taint.openScope();
    assertFalse(Taint.isTainted("pooled-text"));
  }

  @Test
  void viaLinkFollowsDataThatArrivesAfterTheLink() {
    byte[] payload = "abc".getBytes();
    Taint.tag(payload, "param");

    // A buffer the deflater fills later; the link is recorded now, the data arrives afterwards.
    byte[] out = new byte[8];
    TaintPropagation.propagateVia(out, payload);
    assertTrue(Taint.isTainted(out), "the array re-exports the carrier's marks");
  }

  @Test
  void appendCodePointRendersTheRegisteredCodePoint() {
    TaintBridge.tagNumber('a', Arrays.asList("param"));
    StringBuilder builder = new StringBuilder("x");
    TaintPropagation.propagateAppendRendered(builder, 'a', builder.length());
    // The builder itself carries the mark; its toString is stamped by the advice, not by this call.
    assertTrue(Taint.isTainted(builder));
  }

  @Test
  void appendCharStampsTheWindowFromTheCharRegistry() {
    // The per-character rebuild: charAt registers the code point, append(char) stamps the window.
    String text = "abc";
    Taint.tag(text, "http.parameter:q");
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      TaintPropagation.propagateCharCode(c, text);
    }
    StringBuilder rebuild = new StringBuilder();
    int before = rebuild.length();
    rebuild.append('a');
    TaintPropagation.propagateAppendChar(rebuild, 'a', before);
    assertTrue(Taint.isTainted(rebuild), "the appended char carries the read source");
    assertEquals("http.parameter:q", TaintBridge.sources(rebuild).get(0));
  }

  @Test
  void appendCharOfACleanValueStaysUntainted() {
    StringBuilder builder = new StringBuilder();
    // No charAt registration: the character never came from a request value.
    TaintPropagation.propagateAppendChar(builder, 'z', 0);
    assertFalse(Taint.isTainted(builder));
  }
}
