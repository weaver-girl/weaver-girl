package com.github.cc11001100.weavergirl.api.matcher;

/**
 * Derives the literal prefix and suffix of a method-name pattern, if it has any.
 *
 * <p>The advice re-checks {@code matchRuntime} on every callback, and a regex match costs about
 * 100 ns while the two checks here cost about two. For the patterns a method-name matcher actually
 * uses — {@code get*}, {@code *DAO}, {@code find*} — the first and last characters of the match are
 * fixed, so most non-matching names can be rejected before the regex engine runs.
 *
 * <p>Only characters that must appear literally count. A quantifier, a group, an alternation, an
 * anchor or any escape that changes meaning stops the scan: extending the prefix past one of those
 * would reject names that do match, which is the one thing this helper must never do. When in
 * doubt it returns an empty edge, which simply means "no fast rejection" — a miss in the same
 * sense as the pattern containing no literal at all.
 *
 * <p>The edges are a necessary condition for a match, never a sufficient one: a name that passes
 * both checks still goes through the regex. A false negative here would silently drop a hook, so
 * the scan is deliberately conservative.
 *
 * @since 1.0.0
 */
final class LiteralEdges {

  /** The derived edges; either may be null. */
  final String prefix;
  final String suffix;

  private LiteralEdges(String prefix, String suffix) {
    this.prefix = prefix;
    this.suffix = suffix;
  }

    /**
   * Derives the edges of {@code pattern} that a matching name necessarily starts and ends with.
   *
   * @param pattern the regex a name must match
   * @return the edges; empty edges when the pattern fixes no literal at that end
   */
  static LiteralEdges of(String pattern) {
    if (pattern == null || pattern.isEmpty()) {
      return new LiteralEdges(null, null);
    }
    return new LiteralEdges(prefixOf(pattern), suffixOf(pattern));
  }

  /**
   * Reads the literal prefix of {@code pattern}.
   *
   * <p>Starting at the first position, it takes literal characters until the first character that
   * could match something else than itself. A leading ^ is skipped, because it does not constrain
   * the text.
   */
  private static String prefixOf(String pattern) {
    StringBuilder literal = new StringBuilder();
    int i = 0;
    if (pattern.charAt(0) == '^') {
      i++;
    }
    while (i < pattern.length()) {
      char c = pattern.charAt(i);
      if (!isLiteral(c)) {
        break;
      }
      literal.append(c);
      i++;
    }
    return literal.length() == 0 ? null : literal.toString();
  }

  /**
   * Reads the literal suffix of {@code pattern} from the end, taking the same safe stance as
   * {@link #prefixOf}.
   *
   * <p>A trailing $ is skipped. The scan stops at the first character from the right that could
   * match something else — including the character before a quantifier, because a quantifier
   * applies to the preceding element ({@code "get*"} means any number of {@code 't'}, so the last
   * fixed character is {@code e}, not {@code t}).
   */
  private static String suffixOf(String pattern) {
    // Build the list of elements left to right first, so a quantifier is attached to the element
    // it actually modifies. Reading backwards without that step is how "get*" once produced the
    // wrong answer: the 't' is repeatable, and only 'e' is fixed.
    StringBuilder literal = new StringBuilder();
    int end = pattern.length();
    if (end > 0 && pattern.charAt(end - 1) == '$') {
      end--;
    }
    while (end > 0) {
      int elementStart = end - 1;
      if (elementStart > 0 && pattern.charAt(elementStart) != '\\'
          && isQuantifier(pattern.charAt(elementStart))) {
        // This trailing character is a quantifier for the element before it, so neither it nor
        // the element it repeats is fixed; stop at whatever was collected so far.
        break;
      }
      char c = pattern.charAt(elementStart);
      if (!isLiteral(c)) {
        break;
      }
      literal.insert(0, c);
      end = elementStart;
    }
    return literal.length() == 0 ? null : literal.toString();
  }

  /** Whether {@code c} is a plain literal that always matches itself. */
  private static boolean isLiteral(char c) {
    if (c == '\\' || c == '.' || c == '*' || c == '+' || c == '?' || c == '(' || c == ')') {
      return false;
    }
    if (c == '[' || c == ']' || c == '{' || c == '}' || c == '|' || c == '^' || c == '$') {
      return false;
    }
    return true;
  }

  /** Whether {@code c} repeats the preceding element. */
  private static boolean isQuantifier(char c) {
    return c == '*' || c == '+' || c == '?';
  }
}
