package com.github.cc11001100.weavergirl.api.matcher;

/**
 * Derives the literal prefix and suffix of a method-name pattern, if it has any.
 *
 * <p>The advice re-checks {@code matchRuntime} on every callback, and a regex match costs about
 * 60 ns while the two checks here cost about two. For the patterns a method-name matcher actually
 * uses — {@code get*}, {@code *DAO}, {@code find*} — the first and last characters of the match are
 * fixed, so most non-matching names can be rejected before the regex engine runs.
 *
 * <p>Only characters that must appear literally count. The scan is deliberately conservative: an
 * edge is a <em>necessary</em> condition for a match, never a sufficient one, and a wrong edge
 * silently drops a hook (the worst failure this class can cause). A name that passes both checks
 * still goes through the regex.
 *
 * <p>The pattern is first split into its top-level alternatives ({@code a|b}), because a prefix or
 * suffix of one alternative is not required of a name that matches another. The edge is then the
 * longest literal text every alternative must start (respectively end) with. Constructs that make
 * this analysis unsafe — groups, character classes, escapes, anchors away from the ends, brace
 * quantifiers — disable the edge entirely rather than risk a false rejection.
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
   * Derives the edges of {@code pattern} that every matching name necessarily starts and ends with.
   *
   * @param pattern the regex a name must match
   * @return the edges; empty edges when the pattern fixes no literal at that end
   */
  static LiteralEdges of(String pattern) {
    if (pattern == null || pattern.isEmpty() || !isAnalysable(pattern)) {
      return new LiteralEdges(null, null);
    }
    String[] alternatives = splitAlternatives(pattern);
    String prefix = commonPrefix(alternatives);
    String suffix = commonSuffix(alternatives);
    return new LiteralEdges(prefix, suffix);
  }

  /**
   * Whether the pattern's shape is one this helper can reason about without risking a false edge.
   *
   * <p>Groups, character classes, escapes and brace quantifiers all make "which characters are
   * fixed" depend on details the scan does not model. They also never appear in the patterns this
   * optimisation was written for, so declining them costs nothing on the profiles that matter.
   * A {@code ^} or {@code $} is allowed only at the very start or end, where it does not constrain
   * the text.
   */
  private static boolean isAnalysable(String pattern) {
    int length = pattern.length();
    for (int i = 0; i < length; i++) {
      char c = pattern.charAt(i);
      switch (c) {
        case '(':
        case ')':
        case '[':
        case ']':
        case '{':
        case '}':
        case '\\':
          return false;
        case '^':
          if (i != 0) {
            return false;
          }
          break;
        case '$':
          if (i != length - 1) {
            return false;
          }
          break;
        default:
          break;
      }
    }
    return true;
  }

  /**
   * Splits the pattern into its top-level alternatives.
   *
   * <p>{@link #isAnalysable} has already rejected groups and classes, so every {@code |} here is a
   * top-level alternation. Empty alternatives are rejected by the caller's check.
   */
  private static String[] splitAlternatives(String pattern) {
    java.util.List<String> alternatives = new java.util.ArrayList<>(2);
    int start = 0;
    for (int i = 0; i < pattern.length(); i++) {
      if (pattern.charAt(i) == '|') {
        alternatives.add(pattern.substring(start, i));
        start = i + 1;
      }
    }
    alternatives.add(pattern.substring(start));
    return alternatives.toArray(new String[0]);
  }

  /**
   * The longest literal text every alternative must start with, or null.
   *
   * <p>An empty alternative ({@code a|}) matches the empty string, so no prefix is required;
   * {@link #isAnalysable} does not reject it, and {@link #commonPrefix} returns null for it.
   */
  private static String commonPrefix(String[] alternatives) {
    String result = null;
    for (String alternative : alternatives) {
      String edge = prefixOf(alternative);
      if (edge == null || edge.isEmpty()) {
        return null;
      }
      result = result == null ? edge : commonLiteralPrefix(result, edge);
      if (result.isEmpty()) {
        return null;
      }
    }
    return result;
  }

  /** The longest literal text every alternative must end with, or null. */
  private static String commonSuffix(String[] alternatives) {
    String result = null;
    for (String alternative : alternatives) {
      String edge = suffixOf(alternative);
      if (edge == null || edge.isEmpty()) {
        return null;
      }
      result = result == null ? edge : commonLiteralSuffix(result, edge);
      if (result.isEmpty()) {
        return null;
      }
    }
    return result;
  }

  /**
   * Reads the literal prefix of one alternative.
   *
   * <p>Starting at the first position, it takes literal characters until the first character that
   * could match something else than itself. A leading {@code ^} is skipped, because it does not
   * constrain the text. A literal character followed by {@code *} or {@code ?} is not required (the
   * element may occur zero times), so the run stops before it; one followed by {@code +} is
   * required, and the run keeps it.
   */
  private static String prefixOf(String alternative) {
    StringBuilder literal = new StringBuilder();
    int i = 0;
    if (!alternative.isEmpty() && alternative.charAt(0) == '^') {
      i++;
    }
    while (i < alternative.length()) {
      char c = alternative.charAt(i);
      if (!isLiteral(c)) {
        break;
      }
      char quantifier = i + 1 < alternative.length() ? alternative.charAt(i + 1) : 0;
      if (quantifier == '*' || quantifier == '?') {
        // This element may occur zero times, so the character is not required.
        break;
      }
      literal.append(c);
      if (quantifier == '+') {
        // The element occurs one or more times: this character is required, but everything after
        // it sits at a position that varies with the repeat count, so the run stops here.
        break;
      }
      i++;
    }
    return literal.length() == 0 ? null : literal.toString();
  }

  /**
   * Reads the literal suffix of one alternative from the end, taking the same safe stance as
   * {@link #prefixOf}.
   *
   * <p>A trailing {@code $} is skipped. Scanning right to left, a quantifier applies to the element
   * on its left: after {@code *} or {@code ?} that element is not fixed, so the scan stops before
   * it; after {@code +} the element is fixed (one or more), so the scan includes it and continues
   * to its left.
   */
  private static String suffixOf(String alternative) {
    StringBuilder literal = new StringBuilder();
    int end = alternative.length();
    if (end > 0 && alternative.charAt(end - 1) == '$') {
      end--;
    }
    // Walk from the right. A quantifier applies to the element on its left.
    int i = end;
    while (i > 0) {
      char c = alternative.charAt(i - 1);
      if (!isLiteral(c)) {
        break;
      }
      boolean quantifiedByStar =
          i < alternative.length() && alternative.charAt(i) == '*';
      boolean quantifiedByQuestion =
          i < alternative.length() && alternative.charAt(i) == '?';
      boolean quantifiedByPlus =
          i < alternative.length() && alternative.charAt(i) == '+';
      if (quantifiedByStar || quantifiedByQuestion) {
        // The element may occur zero times, so it is not required.
        break;
      }
      literal.insert(0, c);
      i--;
      if (quantifiedByPlus) {
        // Required once or more, but everything to its left sits at a varying offset: stop here.
        break;
      }
    }
    return literal.length() == 0 ? null : literal.toString();
  }

  private static String commonLiteralPrefix(String a, String b) {
    int limit = Math.min(a.length(), b.length());
    int i = 0;
    while (i < limit && a.charAt(i) == b.charAt(i)) {
      i++;
    }
    return a.substring(0, i);
  }

  private static String commonLiteralSuffix(String a, String b) {
    int limit = Math.min(a.length(), b.length());
    int i = 0;
    while (i < limit
        && a.charAt(a.length() - 1 - i) == b.charAt(b.length() - 1 - i)) {
      i++;
    }
    return a.substring(a.length() - i);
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
}
