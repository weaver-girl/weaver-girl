package com.github.cc11001100.weavergirl.api.ai.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The dependency-free JSON reader: the value set, the accessors, and the malformed inputs that have
 * to be refused rather than guessed at. Model replies arrive in every one of these shapes, including
 * the broken ones.
 */
class JsonTest {

  // ===== the value set =====

  @Test
  void parsesEveryJsonValueKind() throws Exception {
    assertEquals("x", Json.parse("\"x\""));
    assertEquals(Boolean.TRUE, Json.parse("true"));
    assertEquals(Boolean.FALSE, Json.parse("  false  "));
    assertNull(Json.parse("null"));
    assertEquals(7, Json.parse("7"));
    assertEquals(-7, Json.parse("-7"));
    assertEquals(7000000000L, Json.parse("7000000000"));
    assertEquals(0.5, Json.parse("0.5"));
    assertEquals(1e3, Json.parse("1e3"));
    assertEquals(1E3, Json.parse("1E+3"));
    assertEquals("x", Json.parse(" \"x\" "));
    List<Object> array = Json.asArray(Json.parse("[]"));
    assertTrue(array.isEmpty());
    Map<String, Object> object = Json.parseObject("{}");
    assertTrue(object.isEmpty());
  }

  @Test
  void parsesNestedObjectsAndArrays() throws Exception {
    Map<String, Object> object =
        Json.parseObject(
            "{\"a\":{\"b\":[1,{\"c\":\"d\"}]},\"e\":true,\"f\":null}");
    Map<String, Object> a = Json.asObject(Json.get(object, "a"));
    List<Object> b = Json.asArray(Json.get(a, "b"));
    assertEquals(1, b.get(0));
    assertEquals("d", Json.string(Json.asObject(b.get(1)), "c"));
    assertTrue(Json.bool(object, "f", false) == false, "null is not a boolean");
    assertNull(Json.get(object, "missing"));
  }

    // ===== the string escapes =====

  @Test
  void readsEveryEscapeSequenceInAString() throws Exception {
    assertEquals(
        "\"\\/\b\f\n\r\tA",
        Json.parse("\"\\\"\\\\\\/\\b\\f\\n\\r\\t\\u0041\""));
    assertEquals(
        "\u12b3\u2222",
        Json.parse("\"\\u12b3\\u2222\""));
  }

  @Test
  void aMalformedStringIsRefused() {
    assertThrows(JsonException.class, () -> Json.parse("\"unterminated\"".substring(0, 5)));
    assertThrows(JsonException.class, () -> Json.parse("\"\\q\""));
    assertThrows(JsonException.class, () -> Json.parse("\"\\u00\""));
    assertThrows(JsonException.class, () -> Json.parse("\"\\uZZZZ\""));
  }

  // ===== the accessors =====

  @Test
  void theAccessorsCompareKeysCaseInsensitivelyAndCoerceNumbers() throws Exception {
    Map<String, Object> object =
        Json.parseObject(
            "{\"Verdict\":\"CONFIRMED\",\"Confidence\":\"0.8\",\"Actionable\":\"TRUE\","
                + "\"Count\":3}");
    assertEquals("CONFIRMED", Json.string(object, "verdict"));
    assertEquals(0.8, Json.number(object, "confidence", 0.0), 1e-9);
    assertTrue(Json.bool(object, "actionable", false));
    assertEquals(3.0, Json.number(object, "count", 0.0), 1e-9);
    assertEquals(0.8, Json.number(object, "confidence", 0.1), 1e-9);
    // A non-numeric value falls back rather than throwing.
    assertEquals(0.25, Json.number(object, "verdict", 0.25), 1e-9);
    assertEquals(0.25, Json.number(object, "missing", 0.25), 1e-9);
    // A non-boolean, non-"true"/"false" string falls back.
    assertFalse(Json.bool(object, "verdict", false));
    assertEquals("3", Json.string(object, "count"));
    assertNull(Json.string(object, "missing"));
    assertNull(Json.get(null, "x"));
    assertNull(Json.get(object, null));
    assertEquals(0.5, Json.number(null, "x", 0.5), 1e-9);
    assertTrue(Json.bool(null, "x", true));
  }

  @Test
  void asObjectAndAsArrayRefuseTheWrongShape() throws Exception {
    assertThrows(JsonException.class, () -> Json.asObject(Json.parse("[]")));
    assertThrows(JsonException.class, () -> Json.asObject(null));
    assertThrows(JsonException.class, () -> Json.asArray(Json.parse("{}")));
    assertThrows(JsonException.class, () -> Json.asArray("not a list"));
  }

  @Test
  void quoteEscapesTheCharactersJsonRequires() {
    assertEquals("\"\"", Json.quote(null));
    assertEquals("\"a\\\"b\\\\c/\"", Json.quote("a\"b\\c/"));
    assertEquals("\"a\\nb\\r\\t\"", Json.quote("a\nb\r\t"));
    assertEquals("\"\\u0001\"", Json.quote("\u0001"));
    assertEquals("\"\\u001f\"", Json.quote("\u001f"));
    assertEquals("\"plain\"", Json.quote("plain"));
  }

  // ===== loose parsing =====

  @Test
  void looseParsingFindsTheObjectInsideAFencedReply() throws Exception {
    Map<String, Object> fields =
        Json.parseObjectLoose("Here you go:\n```json\n{\"action\":\"STATUS\",\"note\":\"n\"}\n```");
    assertEquals("STATUS", Json.string(fields, "action"));
    assertEquals("n", Json.string(fields, "note"));
    assertThrows(JsonException.class, () -> Json.parseObjectLoose("no braces at all"));
    assertThrows(JsonException.class, () -> Json.parseObjectLoose("} reversed {"));
    assertThrows(JsonException.class, () -> Json.parseObjectLoose(null));
  }

  // ===== malformed objects and arrays =====

  @Test
  void aMalformedObjectIsRefused() {
    assertThrows(JsonException.class, () -> Json.parse("{\"a\" 1}"));
    assertThrows(JsonException.class, () -> Json.parse("{a:1}"));
    assertThrows(JsonException.class, () -> Json.parse("{\"a\":1 \"b\":2}"));
    assertThrows(JsonException.class, () -> Json.parse("{\"a\":1"));
  }

  @Test
  void aMalformedArrayIsRefused() {
    assertThrows(JsonException.class, () -> Json.parse("[1 2]"));
    assertThrows(JsonException.class, () -> Json.parse("[1"));
  }

  @Test
  void aMalformedScalarIsRefused() {
    assertThrows(JsonException.class, () -> Json.parse("tru"));
    assertThrows(JsonException.class, () -> Json.parse("nul"));
    assertThrows(JsonException.class, () -> Json.parse("-"));
    assertThrows(JsonException.class, () -> Json.parse(""));
    assertThrows(JsonException.class, () -> Json.parse(null));
    assertThrows(JsonException.class, () -> Json.parse("1 2"));
    assertThrows(JsonException.class, () -> Json.parse("1x"));
    assertThrows(JsonException.class, () -> Json.parse("007.1.2"));
  }

  @Test
  void aNumberOutsideTheIntRangeStaysALong() throws Exception {
    Object parsed = Json.parse("2147483648");
    assertNotNull(parsed);
    assertTrue(parsed instanceof Long, parsed.getClass().getName());
    assertEquals(2147483648L, parsed);
  }
}
