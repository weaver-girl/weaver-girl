package com.github.cc11001100.weavergirl.api.ai.json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A small, dependency-free JSON reader for model replies and agent messages.
 *
 * <p>Every AI feature eventually has to pull fields out of a JSON object a model returned. Keeping
 * one tolerant reader in the API module means a feature writes only its prompt and its field
 * mapping; it does not need a JSON library (the agent must not pull one in) and it does not need
 * to hand-roll a fragile positional scan.
 *
 * <p>It parses the standard JSON value set — object, array, string, number, boolean, null — into
 * {@code Map<String,Object>}, {@code List<Object>}, {@code String}, {@code Number}, {@code Boolean}
 * and {@code null}. The accessors compare keys case-insensitively, because models vary on casing.
 *
 * <p>{@link #parseObjectLoose(String)} is the one a prompt should use: models wrap JSON in
 * markdown fences or add a sentence around it, and a caller asking for JSON should still get its
 * fields. Nothing here evaluates the text; every value is plain data.
 *
 * @since 1.2.0
 */
public final class Json {

  private final String text;
  private int pos;

  private Json(String text) {
    this.text = text;
  }

  /**
   * Parses one JSON value. The whole input must be one value plus surrounding whitespace.
   *
   * @param json the text to parse
   * @return the parsed value (map, list, string, number, boolean or null)
   * @throws JsonException when the text is not a single valid JSON value
   */
  public static Object parse(String json) throws JsonException {
    if (json == null) {
      throw new JsonException("null JSON");
    }
    Json parser = new Json(json);
    parser.skipWhitespace();
    Object value = parser.readValue();
    parser.skipWhitespace();
    if (parser.pos < parser.text.length()) {
      throw new JsonException("trailing content at " + parser.pos);
    }
    return value;
  }

  /**
   * Parses a JSON object, the common shape of a structured model reply.
   *
   * @param json the text to parse
   * @return the object's fields
   * @throws JsonException when the text is not a JSON object
   */
  public static Map<String, Object> parseObject(String json) throws JsonException {
    return asObject(parse(json));
  }

  /**
   * Parses the first JSON object found in free text.
   *
   * <p>A model reply often sits inside a markdown fence or has a sentence before and after it.
   * This finds the first {@code {} and the last {@code }} and parses what is between them, so a
   * prompt that asks for "only JSON" still works when the model adds prose.
   *
   * @param text the model's reply
   * @return the object's fields
   * @throws JsonException when the text holds no parsable object
   */
  public static Map<String, Object> parseObjectLoose(String text) throws JsonException {
    if (text == null) {
      throw new JsonException("null JSON");
    }
    int start = text.indexOf('{');
    int end = text.lastIndexOf('}');
    if (start < 0 || end <= start) {
      throw new JsonException("no JSON object in the reply");
    }
    return parseObject(text.substring(start, end + 1));
  }

  /**
   * The value at {@code key}, compared case-insensitively.
   *
   * @param object an object returned by a parse method
   * @param key the field name
   * @return the value, or null when absent
   */
  public static Object get(Map<String, Object> object, String key) {
    if (object == null || key == null) {
      return null;
    }
    for (Map.Entry<String, Object> entry : object.entrySet()) {
      if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key)) {
        return entry.getValue();
      }
    }
    return null;
  }

  /**
   * A string field, or null when absent. A non-string value is rendered with {@code String.valueOf}
   * rather than rejected: models sometimes answer a number or a boolean where a name is expected.
   *
   * @param object an object returned by a parse method
   * @param key the field name
   * @return the value as text, or null
   */
  public static String string(Map<String, Object> object, String key) {
    Object value = get(object, key);
    return value == null ? null : String.valueOf(value);
  }

  /**
   * A numeric field, or {@code fallback} when absent or not a number. A numeric string is parsed.
   *
   * @param object an object returned by a parse method
   * @param key the field name
   * @param fallback the value to return when the field is missing or not numeric
   * @return the number
   */
  public static double number(Map<String, Object> object, String key, double fallback) {
    Object value = get(object, key);
    if (value instanceof Number) {
      return ((Number) value).doubleValue();
    }
    if (value instanceof String) {
      try {
        return Double.parseDouble(((String) value).trim());
      } catch (NumberFormatException notANumber) {
        return fallback;
      }
    }
    return fallback;
  }

  /**
   * A boolean field, or {@code fallback} when absent or not a boolean. The strings "true" and
   * "false" (any case) are accepted.
   *
   * @param object an object returned by a parse method
   * @param key the field name
   * @param fallback the value to return when the field is missing or not a boolean
   * @return the boolean
   */
  public static boolean bool(Map<String, Object> object, String key, boolean fallback) {
    Object value = get(object, key);
    if (value instanceof Boolean) {
      return (Boolean) value;
    }
    if (value instanceof String) {
      String text = ((String) value).trim();
      if ("true".equalsIgnoreCase(text)) {
        return true;
      }
      if ("false".equalsIgnoreCase(text)) {
        return false;
      }
    }
    return fallback;
  }

  /**
   * The given value as an object.
   *
   * @param value a parsed JSON value
   * @return the object's fields
   * @throws JsonException when the value is not an object
   */
  @SuppressWarnings("unchecked")
  public static Map<String, Object> asObject(Object value) throws JsonException {
    if (!(value instanceof Map)) {
      throw new JsonException(
          "expected a JSON object, got " + (value == null ? "null" : value.getClass().getSimpleName()));
    }
    return (Map<String, Object>) value;
  }

  /**
   * The given value as an array.
   *
   * @param value a parsed JSON value
   * @return the array's elements
   * @throws JsonException when the value is not an array
   */
  @SuppressWarnings("unchecked")
  public static List<Object> asArray(Object value) throws JsonException {
    if (!(value instanceof List)) {
      throw new JsonException(
          "expected a JSON array, got " + (value == null ? "null" : value.getClass().getSimpleName()));
    }
    return (List<Object>) value;
  }

  /**
   * Renders {@code value} as a quoted, escaped JSON string, for building a request body.
   *
   * <p>Control characters below {@code 0x20} are written as {@code \\uXXXX}; the characters JSON
   * requires escaping are escaped. A null value becomes the empty string, matching the request
   * shapes the agent builds where an unset field is sent as {@code ""}.
   *
   * @param value the text to render, or null
   * @return the quoted JSON string, including both surrounding double quotes
   * @since 1.2.0
   */
  public static String quote(String value) {
    StringBuilder out = new StringBuilder(value == null ? 2 : value.length() + 16);
    out.append('"');
    if (value != null) {
      for (int i = 0; i < value.length(); i++) {
        char c = value.charAt(i);
        switch (c) {
          case '"':
            out.append("\\\"");
            break;
          case '\\':
            out.append("\\\\");
            break;
          case '\n':
            out.append("\\n");
            break;
          case '\r':
            out.append("\\r");
            break;
          case '\t':
            out.append("\\t");
            break;
          default:
            if (c < 0x20) {
              out.append("\\u");
              String hex = Integer.toHexString(c);
              for (int pad = hex.length(); pad < 4; pad++) {
                out.append('0');
              }
              out.append(hex);
            } else {
              out.append(c);
            }
        }
      }
    }
    return out.append('"').toString();
  }

  // ---- parser ----

  private Object readValue() throws JsonException {
    if (pos >= text.length()) {
      throw new JsonException("unexpected end of JSON");
    }
    char c = text.charAt(pos);
    switch (c) {
      case '{':
        return readObject();
      case '[':
        return readArray();
      case '"':
        return readString();
      case 't':
        expect("true");
        return Boolean.TRUE;
      case 'f':
        expect("false");
        return Boolean.FALSE;
      case 'n':
        expect("null");
        return null;
      default:
        return readNumber();
    }
  }

  private Map<String, Object> readObject() throws JsonException {
    Map<String, Object> out = new LinkedHashMap<>();
    pos++; // {
    skipWhitespace();
    if (peek() == '}') {
      pos++;
      return out;
    }
    while (true) {
      skipWhitespace();
      if (peek() != '"') {
        throw new JsonException("expected a key string at " + pos);
      }
      String key = readString();
      skipWhitespace();
      if (peek() != ':') {
        throw new JsonException("expected ':' at " + pos);
      }
      pos++;
      skipWhitespace();
      out.put(key, readValue());
      skipWhitespace();
      char c = peek();
      if (c == ',') {
        pos++;
        continue;
      }
      if (c == '}') {
        pos++;
        return out;
      }
      throw new JsonException("expected ',' or '}' at " + pos);
    }
  }

  private List<Object> readArray() throws JsonException {
    List<Object> out = new ArrayList<>();
    pos++; // [
    skipWhitespace();
    if (peek() == ']') {
      pos++;
      return out;
    }
    while (true) {
      skipWhitespace();
      out.add(readValue());
      skipWhitespace();
      char c = peek();
      if (c == ',') {
        pos++;
        continue;
      }
      if (c == ']') {
        pos++;
        return out;
      }
      throw new JsonException("expected ',' or ']' at " + pos);
    }
  }

  private String readString() throws JsonException {
    pos++; // opening quote
    StringBuilder out = new StringBuilder();
    while (pos < text.length()) {
      char c = text.charAt(pos++);
      if (c == '"') {
        return out.toString();
      }
      if (c != '\\') {
        out.append(c);
        continue;
      }
      if (pos >= text.length()) {
        throw new JsonException("unterminated escape");
      }
      char escaped = text.charAt(pos++);
      switch (escaped) {
        case '"':
          out.append('"');
          break;
        case '\\':
          out.append('\\');
          break;
        case '/':
          out.append('/');
          break;
        case 'b':
          out.append('\b');
          break;
        case 'f':
          out.append('\f');
          break;
        case 'n':
          out.append('\n');
          break;
        case 'r':
          out.append('\r');
          break;
        case 't':
          out.append('\t');
          break;
        case 'u':
          appendUnicodeEscape(out);
          break;
        default:
          throw new JsonException("unknown escape \\" + escaped);
      }
    }
    throw new JsonException("unterminated string");
  }

  private void appendUnicodeEscape(StringBuilder out) throws JsonException {
    if (pos + 4 > text.length()) {
      throw new JsonException("bad \\u escape");
    }
    String hex = text.substring(pos, pos + 4);
    pos += 4;
    try {
      out.append((char) Integer.parseInt(hex, 16));
    } catch (NumberFormatException notHex) {
      throw new JsonException("bad \\u escape: " + hex);
    }
  }

  private Number readNumber() throws JsonException {
    int start = pos;
    if (peek() == '-') {
      pos++;
    }
    while (pos < text.length()) {
      char c = text.charAt(pos);
      if ((c >= '0' && c <= '9') || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
        pos++;
      } else {
        break;
      }
    }
    String token = text.substring(start, pos);
    if (token.isEmpty() || "-".equals(token)) {
      throw new JsonException("unexpected character at " + start);
    }
    try {
      if (token.indexOf('.') < 0 && token.indexOf('e') < 0 && token.indexOf('E') < 0) {
        long whole = Long.parseLong(token);
        if (whole >= Integer.MIN_VALUE && whole <= Integer.MAX_VALUE) {
          return (int) whole;
        }
        return whole;
      }
      return Double.parseDouble(token);
    } catch (NumberFormatException badNumber) {
      throw new JsonException("bad number: " + token);
    }
  }

  private void expect(String literal) throws JsonException {
    if (!text.startsWith(literal, pos)) {
      throw new JsonException("expected " + literal + " at " + pos);
    }
    pos += literal.length();
  }

  private char peek() throws JsonException {
    if (pos >= text.length()) {
      throw new JsonException("unexpected end of JSON");
    }
    return text.charAt(pos);
  }

  private void skipWhitespace() {
    while (pos < text.length()) {
      char c = text.charAt(pos);
      if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
        pos++;
      } else {
        break;
      }
    }
  }
}
