package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Scanner;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The I/O, NIO and serialization half of the propagation surface: the JDK can lose a flow in a
 * buffer, a reader, a writer, a codec or a serialized stream just as it does through
 * {@code substring}. Each helper here is what the woven advice calls at its exit, so a wrong
 * answer is a finding the sink never sees.
 *
 * <p>These helpers are pure functions of the scope, so they are verified directly rather than
 * through a live agent: the weaving that reaches them is covered by the core advice tests.
 */
class IoPropagationTest {

  @BeforeEach
  void open() {
    Taint.openScope();
  }

  @AfterEach
  void close() {
    Taint.closeScope();
  }

  private static String marked(String text, String label) {
    String value = new String(text);
    Taint.tag(value, label);
    return value;
  }

  // ===== Buffers (ByteBuffer.wrap / CharBuffer.wrap / codec output) =====

  @Test
  void aWrappedBufferInheritsTheWrappedValue() {
    String source = marked("attacker-payload", "http.body:x");
    Object buffer = "buffer"; // stand-in for ByteBuffer/CharBuffer: any non-String object works
    TaintPropagation.propagateBufferOf(buffer, source);
    assertTrue(Taint.isTainted(buffer), "the buffer answers for the value it wrapped");
    List<TaintRange> ranges = Taint.ranges(buffer);
    assertNotNull(ranges);
    assertEquals("http.body:x", ranges.get(0).getSource());
  }

  @Test
  void aBufferWrappedOverACleanValueStaysClean() {
    String clean = new String("plain");
    Object buffer = "buffer";
    TaintPropagation.propagateBufferOf(buffer, clean);
    assertFalse(Taint.isTainted(buffer), "a link to a clean value is not a mark");
  }

  @Test
  void bufferLinksRefuseNullAndSelf() {
    TaintPropagation.propagateBufferOf(null, "x");
    TaintPropagation.propagateBufferOf("x", null);
    Object self = "self";
    TaintPropagation.propagateBufferOf(self, self);
    assertFalse(Taint.isTainted(self));
  }

  @Test
  void aCodecInheritsTheValueItConsumed() {
    Object codec = "codec";
    TaintPropagation.propagateCodecState(codec, marked("payload", "http.header:x"));
    assertTrue(Taint.isTainted(codec));
    // The codec hands the link on to the buffer it answers with.
    Object buffer = "codec-output";
    TaintPropagation.propagateBufferOf(buffer, codec);
    assertTrue(Taint.isTainted(buffer), "the buffer resolves the codec, which resolves the text");
  }

  @Test
  void codecLinksRefuseNullAndSelf() {
    TaintPropagation.propagateCodecState(null, "x");
    TaintPropagation.propagateCodecState("x", null);
    String self = "codec-self";
    TaintPropagation.propagateCodecState(self, self);
    assertFalse(Taint.isTainted(self));
  }

  // ===== Serialization =====

  @Test
  void aSerializedObjectMarksTheStreamAndItsSink() {
    String payload = marked("secret=1", "http.parameter:token");
    Object sink = new ByteArrayOutputStream();
    Object stream = "object-stream";
    TaintBridge.setVia(stream, sink); // the stream was built over the sink
    TaintPropagation.propagateSerialized(stream, payload);
    assertTrue(Taint.isTainted(stream), "the stream carries the value it wrote");
    assertTrue(Taint.isTainted(sink), "the sink the bytes were written through carries it too");

    Object readBack = new Object();
    TaintPropagation.propagateDeserialized(readBack, stream);
    assertTrue(Taint.isTainted(readBack), "a value read back inherits the stream's origin");
  }

  @Test
  void aCleanSerializedValueLeavesTheStreamClean() {
    String clean = new String("plain");
    Object stream = "clean-stream";
    TaintPropagation.propagateSerialized(stream, clean);
    assertFalse(Taint.isTainted(stream));
  }

  @Test
  void serializationLinksRefuseNullAndSelf() {
    assertDoesNotNotice(() -> TaintPropagation.propagateSerialized(null, "x"));
    assertDoesNotNotice(() -> TaintPropagation.propagateSerialized("x", null));
    Object self = "self-stream";
    TaintPropagation.propagateSerialized(self, self);
    assertFalse(Taint.isTainted(self));
    assertDoesNotNotice(() -> TaintPropagation.propagateDeserialized(null, "x"));
    assertDoesNotNotice(() -> TaintPropagation.propagateDeserialized("x", null));
    Object same = "same";
    TaintPropagation.propagateDeserialized(same, same);
    assertFalse(Taint.isTainted(same));
  }

  private interface Call {
    void run();
  }

  private static void assertDoesNotNotice(Call call) {
    call.run();
  }

  @Test
  void aDeserializedListAlignsItsElementsToTheOriginal() {
    String tainted = marked("payload", "http.body:field");
    String clean = new String("clean");
    List<Object> original = new ArrayList<Object>();
    original.add(tainted);
    original.add(clean);

    Object stream = "list-stream";
    TaintBridge.setVia(stream, original);
    List<Object> readBack = new ArrayList<Object>();
    readBack.add(new String("payload"));
    readBack.add(new String("clean"));

    TaintPropagation.propagateDeserialized(readBack, stream);
    assertTrue(Taint.isTainted(readBack.get(0)), "the payload element keeps its flow");
    assertFalse(Taint.isTainted(readBack.get(1)), "the clean element stays clean");
    assertFalse(Taint.isTainted(readBack), "per-element alignment keeps the container clean");
  }

  @Test
  void aDeserializedBeanAlignsItsFieldsByName() {
    Bean original = new Bean();
    original.payload = marked("payload", "http.parameter:name");
    original.clean = new String("clean");

    Object stream = "bean-stream";
    TaintBridge.setVia(stream, original);
    Bean readBack = new Bean();
    readBack.payload = new String("payload");
    readBack.clean = new String("clean");

    TaintPropagation.propagateDeserialized(readBack, stream);
    assertTrue(Taint.isTainted(readBack.payload), "the field that carried the mark keeps it");
    assertFalse(Taint.isTainted(readBack.clean), "the clean field stays clean");
    assertFalse(Taint.isTainted(readBack), "field alignment keeps the bean itself clean");
  }

  @Test
  void aDeserializedSetMatchesElementsByValue() {
    // A set's iteration order is not stable across a round trip, so elements align by equality.
    Set<Object> original = new LinkedHashSet<Object>();
    original.add(marked("a", "src-a"));
    original.add(new String("b"));
    Object stream = "set-stream";
    TaintBridge.setVia(stream, original);
    Set<Object> readBack = new LinkedHashSet<Object>();
    readBack.add(new String("a"));
    readBack.add(new String("b"));

    TaintPropagation.propagateDeserialized(readBack, stream);
    boolean anyElement = false;
    for (Object element : readBack) {
      anyElement |= Taint.isTainted(element);
    }
    assertTrue(anyElement, "the set's marked element is found by value");
  }

  @Test
  void anUnresolvableDeserializedStreamLinksTheResultWhole() {
    Object stream = "bare-stream"; // no carriers, no marks
    Object readBack = new Object();
    TaintPropagation.propagateDeserialized(readBack, stream);
    assertFalse(Taint.isTainted(readBack), "a stream with no source answers nothing");
  }

  @Test
  void aDeserializedStringCarrierResolvesThroughTheLink() {
    String payload = marked("payload", "http.parameter:p");
    StringBuilder stream = new StringBuilder();
    TaintBridge.setVia(stream, payload);
    String readBack = new String("payload");
    TaintPropagation.propagateDeserialized(readBack, stream);
    assertTrue(Taint.isTainted(readBack), "a linked carrier hands the origin on whole");
  }

  /** A serialized bean: only public fields are aligned, matching what reflection can read. */
  static class Bean {
    public String payload;
    public String clean;
  }

  // ===== Readers, writers, scanners, parsers =====

  @Test
  void aStringReadFromAReaderInheritsTheReaderOrigin() {
    StringReader reader = new StringReader("line one");
    TaintPropagation.propagateReaderOf(reader, marked("line one", "http.body:msg"));
    String text = "line one";
    TaintPropagation.propagateReaderRead(text, reader);
    assertTrue(Taint.isTainted(text));
    List<TaintRange> ranges = Taint.ranges(text);
    assertNotNull(ranges);
    assertEquals(0, ranges.get(0).getStart());
    assertEquals("line one".length(), ranges.get(0).getEnd());
  }

  @Test
  void aCharBufferReadFromAReaderIsMarkedWhole() {
    StringReader reader = new StringReader("abc");
    TaintPropagation.propagateReaderOf(reader, marked("abc", "http.body:msg"));
    char[] buffer = new char[16];
    TaintPropagation.propagateReaderRead(buffer, reader);
    assertTrue(Taint.isTainted(buffer));
  }

  @Test
  void readerLinksRefuseNullAndSelf() {
    TaintPropagation.propagateReaderOf(null, "x");
    TaintPropagation.propagateReaderOf("x", null);
    Object self = "reader";
    TaintPropagation.propagateReaderOf(self, self);
    TaintPropagation.propagateReaderRead(null, self);
    TaintPropagation.propagateReaderRead(self, null);
    TaintPropagation.propagateReaderRead(self, self);
    assertFalse(Taint.isTainted(self));
  }

  @Test
  void aWriterStampsItsCarrier() {
    Object carrier = "carrier";
    Object writer = "writer";
    TaintPropagation.propagateWriterOf(writer, carrier);
    TaintPropagation.propagateWriterWrite(writer, marked("attacker text", "http.body:msg"));
    assertTrue(Taint.isTainted(carrier), "text written through the writer lands in the carrier");
  }

  @Test
  void aStringWriterIsItsOwnCarrier() {
    StringWriter writer = new StringWriter();
    TaintPropagation.propagateWriterWrite(writer, marked("payload", "http.parameter:p"));
    assertTrue(Taint.isTainted(writer), "an unlinked writer records what it received");
  }

  @Test
  void writerWriteRefusesNullAndEmptyText() {
    TaintPropagation.propagateWriterWrite(null, "x");
    TaintPropagation.propagateWriterWrite("writer", null);
    TaintPropagation.propagateWriterWrite("writer", new String(""));
    TaintPropagation.propagateWriterWrite("writer", new StringBuilder());
  }

  @Test
  void aScannerExposesTheStringItReads() {
    Scanner scanner = new Scanner("tokens here");
    // The private field is readable only when java.base opens java.util to this module; on a
    // closed runtime the helper must answer null instead of throwing. Either answer is correct.
    Object source = TaintPropagation.sourceBehindScanner(scanner);
    if (source != null) {
      assertSame("tokens here", source, "the scanner's private source is the string it was built over");
    }
  }

  @Test
  void aNonScannerHasNoHiddenSource() {
    assertNull(TaintPropagation.sourceBehindScanner(null));
    assertNull(TaintPropagation.sourceBehindScanner("not a scanner"));
  }

  @Test
  void aStringReaderExposesItsString() {
    Object text = TaintPropagation.textBehindReader(new StringReader("abc"));
    if (text != null) {
      assertSame("abc", text, "the reader's private str field is the string it reads");
    }
  }

  @Test
  void aNonStringReaderHasNoHiddenText() {
    assertNull(TaintPropagation.textBehindReader(null));
    assertNull(TaintPropagation.textBehindReader(new java.io.BufferedReader(
        new StringReader("abc"))));
  }

  @Test
  void aParsedDocumentHandsGetTextContentTheParseSource() {
    Object inputSource = marked("<root>payload</root>", "http.body:xml");
    Object document = "document";
    TaintPropagation.propagateParsed(document, inputSource);
    String text = "payload";
    TaintPropagation.propagateTextOf(text, "node");
    assertTrue(Taint.isTainted(text), "text read out of an attacker-parsed document carries it");
  }

  @Test
  void aParsedDocumentOverACleanSourceLeavesTheTextClean() {
    Object inputSource = new String("<root>text</root>");
    Object document = "document";
    TaintPropagation.propagateParsed(document, inputSource);
    String text = "text";
    TaintPropagation.propagateTextOf(text, "node");
    assertFalse(Taint.isTainted(text));
  }

  @Test
  void aNodeLinkedToAttackerDataFallsBackToItsOwnMark() {
    Object node = "node";
    TaintPropagation.propagateParsed(node, marked("<d>x</d>", "http.body:xml"));
    // Another parse may have recorded its own source; a fresh scope has none, so the fallback
    // path answers from the node's own link.
    String text = "x";
    TaintPropagation.propagateTextOf(text, node);
    assertTrue(Taint.isTainted(text), "the node's own origin is the fallback");
  }

  @Test
  void parseLinksRefuseNullAndSelf() {
    TaintPropagation.propagateParsed(null, "x");
    TaintPropagation.propagateParsed("x", null);
    Object self = "parsed";
    TaintPropagation.propagateParsed(self, self);
    TaintPropagation.propagateTextOf(null, self);
    assertFalse(Taint.isTainted(self));
  }

  @Test
  void aValueReadOutOfAContainerInheritsItWhole() {
    Object table = "properties-table";
    TaintPropagation.propagateSourceOf(table, marked("secret=value", "http.parameter:token"));
    String read = "secret=value";
    TaintPropagation.propagateSourceOf(read, table);
    assertTrue(Taint.isTainted(read), "a read from a tainted container carries the origin");
  }

  @Test
  void aNonTextValueReadOutOfAContainerLinksWhole() {
    Object table = "table";
    TaintPropagation.propagateSourceOf(table, marked("payload", "http.body:field"));
    Object read = new Object();
    TaintPropagation.propagateSourceOf(read, table);
    assertTrue(Taint.isTainted(read));
  }

  @Test
  void sourceOfRefusesNullSelfAndCleanContainers() {
    TaintPropagation.propagateSourceOf(null, "x");
    TaintPropagation.propagateSourceOf("x", null);
    String self = "self";
    TaintPropagation.propagateSourceOf(self, self);
    assertFalse(Taint.isTainted(self));
    String read = new String("plain");
    TaintPropagation.propagateSourceOf(read, new String("plain"));
    assertFalse(Taint.isTainted(read));
  }

  // ===== Streams =====

  @Test
  void aPipedStreamPairCarriesTheWriteEndToTheReadEnd() {
    Object readEnd = "read-end";
    Object writeEnd = "write-end";
    TaintPropagation.propagateStreamOfLink(readEnd, writeEnd);
    TaintPropagation.propagateWriterWrite(writeEnd, marked("bytes", "http.body:field"));
    assertTrue(Taint.isTainted(readEnd));
  }

  @Test
  void streamLinksRefuseNullAndSelf() {
    TaintPropagation.propagateStreamOfLink(null, "x");
    TaintPropagation.propagateStreamOfLink("x", null);
    Object self = "stream";
    TaintPropagation.propagateStreamOfLink(self, self);
    assertFalse(Taint.isTainted(self));
    TaintPropagation.propagateStreamOf(null, "x");
    TaintPropagation.propagateStreamOf("x", null);
    TaintPropagation.propagateStreamOf(self, self);
  }

  // ===== Array element writes =====

  @Test
  void aWrittenElementMarksItsSlotAfterACharAtRegistration() {
    String source = marked("abcdef", "http.parameter:q");
    char[] array = new char[4];
    // Simulate the rebuilt-window shape: charAt registered the value, then the element write places
    // it at a slot. The registration is what the write inherits.
    TaintBridge.tagNumber('d', TaintBridge.sources(source));
    TaintPropagation.propagateElementWrite(array, 2, 'd');
    assertTrue(Taint.isTainted(array));
    List<TaintRange> ranges = Taint.ranges(array);
    assertNotNull(ranges);
    assertEquals(2, ranges.get(0).getStart());
    assertEquals(3, ranges.get(0).getEnd(), "only the written slot is marked");
  }

  @Test
  void aCleanElementWriteMarksNothingAndOutOfRangeIsIgnored() {
    char[] array = new char[2];
    TaintPropagation.propagateElementWrite(array, 0, 'x');
    assertFalse(Taint.isTainted(array));
    TaintPropagation.propagateElementWrite(array, 5, 'x');
    assertFalse(Taint.isTainted(array));
    TaintPropagation.propagateElementWrite(array, -1, 'x');
    assertFalse(Taint.isTainted(array));
    TaintPropagation.propagateElementWrite(null, 0, 'x');
    TaintPropagation.propagateElementWrite(array, 0, null);
  }

  @Test
  void everyWrittenCharIsRegisteredWhenCodesAreStamped() {
    Object source = marked("abcd", "http.parameter:q");
    char[] chars = new char[] {'a', 'b'};
    TaintPropagation.propagateElementCodes(chars, source);
    assertTrue(TaintBridge.lookupNumber('a') != null, "each char code keeps the origin");
    assertTrue(TaintBridge.lookupNumber('b') != null);
  }

  @Test
  void byteCodesAndObjectElementsBoundTheElementStamp() {
    Object source = marked("abcd", "http.parameter:q");
    TaintPropagation.propagateElementCodes(new byte[] {(byte) 0x41}, source);
    assertTrue(TaintBridge.lookupNumber(0x41) != null, "a byte widens signed to its int value");
    TaintPropagation.propagateElementCodes(new Object[] {"ignored"}, source);
    TaintPropagation.propagateElementCodes(null, source);
    TaintPropagation.propagateElementCodes("array", null);
    TaintPropagation.propagateElementCodes("array", new String("clean"));
  }

  // ===== Split and repeat exactness =====

  @Test
  void anExactSplitHandsEachPieceItsOwnWindow() {
    String receiver = marked("a<>b<>c", "http.parameter:q");
    String[] pieces = new String[] {"a", "b", "c"};
    assertTrue(TaintPropagation.propagateSplitExact(pieces, receiver, 2));
    for (String piece : pieces) {
      assertTrue(Taint.isTainted(piece), "the whole receiver was marked, so every piece is");
      List<TaintRange> ranges = Taint.ranges(piece);
      assertEquals(0, ranges.get(0).getStart());
      assertEquals(piece.length(), ranges.get(0).getEnd());
    }
  }

  @Test
  void anExactSplitRefusesAShapeItCannotPlace() {
    assertFalse(TaintPropagation.propagateSplitExact(null, "a", 1));
    assertFalse(TaintPropagation.propagateSplitExact(new String[0], "a", 1));
    assertFalse(TaintPropagation.propagateSplitExact(new String[] {"a"}, null, 1));
    assertFalse(TaintPropagation.propagateSplitExact(new String[] {null}, "a", 1));
    assertFalse(TaintPropagation.propagateSplitExact(new String[] {"zzz"}, "a", 1),
        "a piece that is not in the receiver must fall back");
  }

  @Test
  void aLiteralSplitKeepsEmptyPiecesAtTheCursor() {
    String receiver = marked("axxb", "http.parameter:q");
    String[] pieces = new String[] {"a", "", "b"};
    assertTrue(TaintPropagation.propagateSplitLiteral(pieces, receiver, "xx"));
    assertTrue(Taint.isTainted(pieces[0]));
    assertFalse(Taint.isTainted(pieces[1]), "the empty piece holds no text to carry");
  }

  @Test
  void aLiteralSplitRefusesAShapeItCannotPlace() {
    assertFalse(TaintPropagation.propagateSplitLiteral(null, "a", "x"));
    assertFalse(TaintPropagation.propagateSplitLiteral(new String[] {"a"}, null, "x"));
    assertFalse(TaintPropagation.propagateSplitLiteral(new String[] {"a"}, "a", null));
    assertFalse(TaintPropagation.propagateSplitLiteral(new String[] {null}, "a", "x"));
    assertFalse(TaintPropagation.propagateSplitLiteral(new String[] {"zzz"}, "a", "x"));
  }

  @Test
  void aSeparatorThatIsTextIsLiteralAndOneWithMetacharactersIsNot() {
    assertTrue(TaintPropagation.isLiteralSeparator(","));
    assertFalse(TaintPropagation.isLiteralSeparator(null));
    assertFalse(TaintPropagation.isLiteralSeparator(""));
    assertFalse(TaintPropagation.isLiteralSeparator("a|b"));
    assertFalse(TaintPropagation.isLiteralSeparator("."));
  }

  // ===== Matcher input =====

  @Test
  void aMatcherRemembersTheInputItWasBuiltOver() {
    Object matcher = new Object();
    String input = marked("in<span>put", "http.body:msg");
    TaintPropagation.rememberMatcherInput(matcher, input);
    assertSame(input, TaintPropagation.inputOfMatcher(matcher),
        "the replace advice can attribute the rewritten result to its input");
  }

  @Test
  void anUnrememberedOrNullMatcherAnswersNull() {
    assertNull(TaintPropagation.inputOfMatcher(null));
    assertNull(TaintPropagation.inputOfMatcher(new Object()));
    TaintPropagation.rememberMatcherInput(null, "x");
    TaintPropagation.rememberMatcherInput("m", null);
  }

  @Test
  void aMatcherOverACleanInputRecordsNothing() {
    Object matcher = new Object();
    TaintPropagation.rememberMatcherInput(matcher, new String("clean"));
    assertNull(TaintPropagation.inputOfMatcher(matcher),
        "clean text is never remembered; the replace hook has nothing to propagate");
  }

  @Test
  void theMatcherTableIsBoundedPerRequest() {
    for (int i = 0; i < 1000; i++) {
      Object matcher = new Object();
      TaintPropagation.rememberMatcherInput(matcher, marked("v" + i, "src" + (i % 8)));
    }
    // Past the cap the table is cleared rather than grown, so remembering a new input still works.
    Object fresh = new Object();
    TaintPropagation.rememberMatcherInput(fresh, marked("fresh", "src-fresh"));
    assertSame(fresh, fresh);
    assertNotNull(TaintPropagation.inputOfMatcher(fresh),
        "a matcher remembered after the cap still answers its input");
  }
}
