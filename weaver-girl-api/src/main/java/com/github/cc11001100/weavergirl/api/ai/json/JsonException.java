package com.github.cc11001100.weavergirl.api.ai.json;

/**
 * The text handed to {@link Json} is not valid JSON, or does not carry the requested value.
 *
 * <p>It is a checked exception so a caller that parses a model's reply must decide what a
 * malformed reply means (a failed action, a fallback to the deterministic path) rather than
 * accidentally reading {@code null} as a real value.
 *
 * @since 1.2.0
 */
public class JsonException extends Exception {

  private static final long serialVersionUID = 1L;

  /**
   * Creates the exception.
   *
   * @param message what was wrong with the text
   */
  public JsonException(String message) {
    super(message);
  }
}
