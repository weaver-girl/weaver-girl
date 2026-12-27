package com.github.cc11001100.weavergirl.api.taint;

import java.util.ArrayList;
import java.util.List;

/**
 * Propagation entry used by string and sink advice. Range math lives here so hooks and tests share
 * one implementation: concatenation, substring, and {@code StringBuilder} append / {@code toString}.
 *
 * @since 1.0.0
 */
public final class TaintPropagation {

  private TaintPropagation() {}

  /** Shift each part's ranges by the running length. Clean parts advance the offset only. */
  /**
   * Exact slice copy from {@code source} onto a {@code CharSequence} target (a StringBuilder or
   * StringBuffer built from a value): the target keeps the source's own slices, so a clean prefix
   * stays clean. Used by container constructors.
   */
  public static void propagateSliceCopy(CharSequence result, CharSequence source) {
    if (result == null || source == null) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyShifted(out, source, 0, 0, Math.min(source.length(), result.length()));
    TaintBridge.setRanges(result, out, TaintBridge.OpKind.KEEP, source, 0, 0);
  }

  public static void propagateConcat(String result, CharSequence... parts) {
    if (result == null || parts == null) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    int offset = 0;
    for (CharSequence part : parts) {
      if (part == null) {
        continue;
      }
      copyShifted(out, part, offset, 0, part.length());
      offset += part.length();
    }
    // The parent of a concat is the first part that actually carries a mark: a SQL statement's
    // clean literal prefix must not be reported as the origin of the request value appended after
    // it (measured: an observer keyed on parts[0] anchored the step to the literal, and the store
    // recorded a CONCAT node with no source).
    CharSequence parent = null;
    for (CharSequence part : parts) {
      if (part != null && TaintBridge.hasAnyMark(part)) {
        parent = part;
        break;
      }
    }
    TaintBridge.setRanges(result, out, TaintBridge.OpKind.APPEND, parent, 0, 0);
  }

  public static void propagateSubstring(String result, CharSequence source, int begin, int end) {
    if (result == null || source == null || begin < 0 || end < begin) {
      return;
    }
    // A substring of a clean value is clean, and that is the overwhelming majority of substrings
    // in a request. Probe the source before allocating the result list: a miss then costs one
    // lookup and no garbage, instead of an ArrayList that setRanges discards as empty. (The
    // trim/replace paths already do this; substring was the one hot path that did not.)
    if (!TaintBridge.hasAnyMark(source)) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyShifted(out, source, -begin, begin, end);
    TaintBridge.setRanges(result, out, TaintBridge.OpKind.SUBSET, source, begin, end);
  }

  public static void propagateSubstring(String result, CharSequence source, int begin) {
    if (source == null) {
      return;
    }
    propagateSubstring(result, source, begin, source.length());
  }

  /** {@code offset} is the builder length before the append. */
  public static void propagateAppend(CharSequence builder, CharSequence appended, int offset) {
    if (builder == null || appended == null || offset < 0) {
      return;
    }
    // Most appends in a request are clean (log prefixes, "select ... " literals, a builder loop
    // over fixed text). Probing first keeps that case at ONE IdentityHashMap lookup: no result
    // list, no fold, no map rebuild. Without it, every append paid for an ArrayList plus a
    // foldSameSource pass even when there was nothing to copy (measured on a 40-append loop:
    // +126 ns per append over the unweaved builder).
    if (!TaintBridge.hasAnyMark(appended)) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyShifted(out, appended, offset, 0, appended.length());
    TaintBridge.addRanges(builder, out, TaintBridge.OpKind.APPEND, appended, offset, 0);
  }

  public static void propagateAppendSlice(
      CharSequence builder, CharSequence appended, int start, int end, int offset) {
    if (builder == null || appended == null || offset < 0 || start < 0 || end < start) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyShifted(out, appended, offset - start, start, end);
    // A sliced append is the same edit as an append: the window [offset, offset+end-start) gained
    // the argument's slices. Reporting it as APPEND keeps one edge per operation instead of
    // leaving the store's chain with a hole (see docs/string-reentry-chains.md).
    TaintBridge.addRanges(builder, out, TaintBridge.OpKind.APPEND, appended, offset, 0);
  }

  /**
   * {@code StringBuilder.append(Object)} / {@code StringBuffer.append(Object)}. The appended text
   * is not a string the advice saw, so only its length is known; a mark on the object covers that
   * whole appended window.
   *
   * @param builder the builder that received the value
   * @param appended the appended value, possibly not a {@link CharSequence}
   * @param offset the builder length before the append
   * @param appendedLength how many characters the append added
   * @since 1.0.0
   */
  public static void propagateAppendObject(
      CharSequence builder, Object appended, int offset, int appendedLength) {
    if (builder == null || appended == null || offset < 0 || appendedLength <= 0) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    if (appended instanceof CharSequence) {
      copyShifted(out, appended, offset, 0, appendedLength);
    } else {
      copyLenient(out, appended, offset, 0, appendedLength);
    }
    // append(Object) renders the value and appends the rendering: one APPEND edge, anchored on the
    // appended object (the builder had no parent of its own before this step).
    TaintBridge.addRanges(builder, out, TaintBridge.OpKind.APPEND, appended, offset, 0);
  }

  /**
   * {@code append(char[])}, {@code append(char[], int, int)} and the same pair on
   * {@code StringBuffer}: slices of the array (usually from {@code String.toCharArray()}) move to
   * the appended window; an object-level mark covers that window whole.
   *
   * @param builder the builder that received the array
   * @param array the appended array
   * @param offset the builder length before the append
   * @param arrayOffset first copied index of the array
   * @param count copied characters
   * @since 1.0.0
   */
  public static void propagateAppendArray(
      CharSequence builder, Object array, int offset, int arrayOffset, int count) {
    if (builder == null || array == null || offset < 0) {
      return;
    }
    int from = Math.max(0, arrayOffset);
    int to = from + Math.max(0, count);
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyLenient(out, array, offset - from, from, to);
    TaintBridge.addRanges(builder, out, TaintBridge.OpKind.APPEND, array, offset, 0);
  }

  /**
   * {@code String.toCharArray()}: the array mirrors the string one character per element, so the
   * ranges can be copied unchanged.
   *
   * @param result the new character array
   * @param source the string it was copied from
   * @since 1.0.0
   */
  public static void propagateToCharArray(char[] result, CharSequence source) {
    if (result == null || source == null) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyShifted(out, source, 0, 0, Math.min(result.length, source.length()));
    // The array is a container written from the string's text, so its step is CONTAINER (the
    // element offsets are the array's own indices); a plain KEEP would present it as a rename.
    TaintBridge.setRangesBounded(result, out, TaintBridge.OpKind.CONTAINER, source, 0, result.length);
  }

  /**
   * {@code Arrays.copyOf}/{@code copyOfRange}: the new array inherits the source's taint on the
   * copied window {@code [from,to)}, rebased to zero. Produced by the raw fold transformer.
   */
  public static void propagateArrayCopy(Object dest, Object source, int from, int to) {
    if (dest == null || source == null) {
      return;
    }
    int length = dest instanceof char[] ? ((char[]) dest).length
        : dest instanceof byte[] ? ((byte[]) dest).length : 0;
    java.util.ArrayList<TaintBridge.Range> out = new java.util.ArrayList<TaintBridge.Range>();
    copyLenient(out, source, -from, from, Math.min(to, from + length));
    TaintBridge.setRanges(dest, out);
  }

  /**
   * {@code Character.toChars(int)}: a code point read out of attacker text renders back into the
   * characters it encodes. The code point is a primitive with no identity, so its origin is the
   * request's number registry (filled by {@code charAt}, {@code codePoints()}, and
   * {@code getBytes}); the new array whole-inherits that registration.
   *
   * @param result the character array the code point rendered to
   * @param code the code point
   * @since 1.1.0
   */
  public static void propagateNumberToCharArray(char[] result, int code) {
    if (result == null || result.length == 0) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    addSources(out, TaintBridge.lookupNumber(code), result.length);
    if (out.isEmpty()) {
      addSources(out, TaintBridge.lookupDerived((long) code), result.length);
    }
    if (!out.isEmpty()) {
      TaintBridge.setRangesBounded(result, out);
    }
  }

  /**
   * Registers every character code of a tainted receiver in the request's number registry, so the
   * per-character rebuild path ({@code codePoints().forEach(cp -> Character.toChars(cp))}) finds an
   * origin for each code point it renders back. Bounded by the receiver length: registrations are
   * keyed by value, so an unbounded walk would grow the registry with every long string.
   *
   * @param source the string whose character codes are registered
   * @since 1.1.0
   */
  public static void propagateCharacterCodes(Object source) {
    if (!(source instanceof CharSequence)) {
      return;
    }
    CharSequence text = (CharSequence) source;
    List<String> labels = TaintBridge.sources(source);
    if (labels.isEmpty() || text.length() > 4096) {
      return;
    }
    for (int i = 0; i < text.length(); i++) {
      TaintBridge.tagNumber(text.charAt(i), labels);
    }
  }

  /**
   * {@code String.getChars(int, int, char[], int)}: the copied window lands at {@code destOffset}
   * in a caller-owned array. Marks that already covered the written window are dropped (the new
   * characters replaced them) and everything outside it is kept.
   *
   * @param dest the destination array
   * @param source the string the characters came from
   * @param srcBegin first copied index of the source
   * @param srcEnd one past the last copied source index
   * @param destOffset first written index of the destination
   * @since 1.0.0
   */
  public static void propagateToCharArray(
      char[] dest, CharSequence source, int srcBegin, int srcEnd, int destOffset) {
    if (dest == null || source == null || destOffset < 0) {
      return;
    }
    if (TaintBridge.lookup(dest) == null) {
      // A fresh destination array: positions map one-for-one from the copied window, so write the
      // exact slices (a getChars of the clean prefix leaves the array clean).
      ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
      copyShifted(out, source, destOffset - srcBegin, srcBegin, srcEnd);
      TaintBridge.setRanges(dest, out);
      return;
    }
    int from = Math.max(0, srcBegin);
    int to = Math.min(source.length(), Math.max(from, srcEnd));
    int length = Math.min(to - from, dest.length - destOffset);
    if (length <= 0) {
      return;
    }
    int windowEnd = destOffset + length;
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    ArrayList<TaintBridge.Range> existing = TaintBridge.lookup(dest);
    if (existing != null) {
      for (int i = 0; i < existing.size(); i++) {
        TaintBridge.Range range = existing.get(i);
        boolean objectLevel = range.end <= range.start;
        if (objectLevel || range.end <= destOffset || range.start >= windowEnd) {
          out.add(range);
        }
      }
    }
    copyShifted(out, source, destOffset - from, from, from + length);
    TaintBridge.setRanges(dest, out);
  }

  /**
   * {@code new String(char[])} and {@code new String(char[], int, int)}: the string inherits the
   * slice the copied window covered.
   *
   * @param result the new string
   * @param source the character array
   * @param offset first copied index
   * @param count copied characters
   * @since 1.0.0
   */
  public static void propagateFromCharArray(String result, char[] source, int offset, int count) {
    if (result == null || source == null) {
      return;
    }
    int from = Math.max(0, offset);
    int to = Math.min(source.length, from + Math.max(0, count));
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyLenient(out, source, -from, from, to);
    // Reading a string out of an array slot is a CONTAINER step with the slot as its operand, so a
    // store can tell a rebuild from the array apart from a plain copy of the same text.
    TaintBridge.setRangesBounded(result, out, TaintBridge.OpKind.CONTAINER, source, from, to);
  }

  /**
   * Dispatches a {@code String}-constructor argument list: the first argument is the array, and an
   * optional {@code (int offset, int count)} pair follows. A {@code char[]} keeps slices; a
   * {@code byte[]} may have a different length after decoding, so the whole result inherits the
   * marks.
   *
   * @param result the new string
   * @param args the constructor arguments as seen by the advice
   * @since 1.0.0
   */
  public static void propagateFromArray(String result, Object[] args) {
    if (result == null || args == null || args.length == 0) {
      return;
    }
    Object source = args[0];
    if (source instanceof char[]) {
      char[] chars = (char[]) source;
      int offset = 0;
      int count = chars.length;
      if (args.length >= 3 && args[1] instanceof Integer && args[2] instanceof Integer) {
        offset = ((Integer) args[1]).intValue();
        count = ((Integer) args[2]).intValue();
      }
      propagateFromCharArray(result, chars, offset, count);
    } else if (source instanceof byte[]) {
      ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
      copyWhole(out, source, result.length());
      TaintBridge.setRangesBounded(result, out);
    }
  }

  /**
   * {@code StringBuilder.setCharAt(int, char)}: the replaced character is a plain primitive, so the
   * mark covering that index is removed and the rest of the range is kept on both sides.
   *
   * @param builder the mutated builder
   * @param index the replaced index
   * @since 1.0.0
   */
  public static void propagateSetCharAt(CharSequence builder, int index) {
    if (builder == null || index < 0 || index >= builder.length()) {
      return;
    }
    ArrayList<TaintBridge.Range> ranges = TaintBridge.lookup(builder);
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    if (ranges != null) {
      for (TaintBridge.Range range : ranges) {
        if (index < range.start || index >= range.end) {
          out.add(range);
          continue;
        }
        if (range.start < index) {
          out.add(new TaintBridge.Range(range.start, index, range.source));
        }
        if (index + 1 < range.end) {
          out.add(new TaintBridge.Range(index + 1, range.end, range.source));
        }
      }
    }
    TaintBridge.rewriteRanges(builder, out);
  }

  public static void propagateToString(String result, CharSequence builder) {
    if (result == null || builder == null) {
      return;
    }
    int limit = result.length();
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyShifted(out, builder, 0, 0, limit);
    // copyShifted skips a zero-length (whole-object) mark, which is what the builder constructor
    // advice writes when it cannot address slices; keep those sources on the result.
    for (TaintBridge.Range range : builderRanges(builder)) {
      if (range.start >= range.end && range.source != null && !hasSource(out, range.source)) {
        out.add(new TaintBridge.Range(0, limit, range.source));
      }
    }
    TaintBridge.setRanges(result, out, TaintBridge.OpKind.KEEP, builder, 0, 0);
  }

  /** The builder's own marks, as a snapshot (lookup may return a merged list). */
  private static ArrayList<TaintBridge.Range> builderRanges(CharSequence builder) {
    ArrayList<TaintBridge.Range> ranges = TaintBridge.lookup(builder);
    return ranges == null ? new ArrayList<TaintBridge.Range>() : ranges;
  }

  /**
   * {@code String.format(String, Object...)} and the locale overloads: the format string supplies
   * constant text and the values are rendered in place, so their offsets in the output cannot be
   * reconstructed without re-running the formatter. The denied alternative is to let the output
   * drop its mark, which is exactly the deformation-propagates-to-nothing failure this closes.
   * Instead the whole result inherits every source of every argument, including a tainted format
   * string. A whole-result mark is coarse, but tainted-ness is preserved: {@code format("...", q)}
   * is still tainted.
   *
   * @param result the formatted string
   * @param args the formatter arguments (format string first)
   * @since 1.0.0
   */
  public static void propagateFormat(String result, Object[] args) {
    if (result == null || args == null || args.length == 0) {
      return;
    }
    int length = result.length();
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    // collectSources asks the number registry for every leaf it reaches (a container's elements
    // are its leaves), so the per-argument second pass this method used to run was pure
    // duplication: on a format with N values it re-walked the array and re-probed the three
    // arithmetic registries for every position (measured on the JMH format case).
    collectSources(out, args, length);
    if (!out.isEmpty()) {
      // Same parent rule as join: the event must name the argument that actually carries the
      // source, or a store's step attaches to nothing and the flow cannot be walked back to its
      // origin. `args` is the format string plus its values, and the values are the leaves a
      // whole-result mark came from.
      TaintBridge.setRanges(result, out, TaintBridge.OpKind.FORMAT, eventParent(args), 0, length);
    }
  }

  /**
   * The textual rendering of a set of values ({@code String.format}, a per-character encoder's
   * {@code %02x} loop): a number or boxed value that is tainted by registration has no character
   * slice to copy, so its whole rendered text inherits the source labels.
   *
   * @param result the rendered text
   * @param sources the values it rendered, any of which may carry taint
   * @since 1.0.0
   */
  public static void propagateRendered(String result, Object... sources) {
    if (result == null) {
      return;
    }
    int length = result.length();
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    if (sources != null) {
      for (Object source : sources) {
        collectSources(out, source, length);
      }
    }
    if (!out.isEmpty()) {
      TaintBridge.setRangesBounded(result, out);
    }
  }

  /**
   * Registers a parsed primitive from the text it was parsed from, called just before the parser
   * runs. The parser's own return value is a primitive with no identity, so the registration has
   * to key on the value; parsing the same text here (integral, then floating point, then boolean)
   * is the only way to learn that value inside an enter advice.
   *
   * @param text the text about to be parsed
   * @since 1.0.0
   */
  public static void propagateParsedNumber(Object text) {
    if (!(text instanceof CharSequence)) {
      return;
    }
    String value = text.toString().trim();
    List<String> labels = TaintBridge.sources(text);
    if (labels.isEmpty()) {
      return;
    }
    Long integral = parseLongLenient(value);
    if (integral != null) {
      TaintBridge.tagNumber(integral.longValue(), labels);
      return;
    }
    try {
      TaintBridge.tagDecimal(
          Double.doubleToLongBits(Double.parseDouble(value)), labels);
    } catch (NumberFormatException notANumber) {
      // A boolean or a non-numeric gate: no value space to register.
    }
  }

  /**
   * {@code StringBuilder.append(int|long|float|double|boolean)}: a primitive overloaded below
   * {@code append(Object)}, so the object advice never sees it. The rendered text window inherits
   * the number's registry entry (parsed request data) and any derived registration (a value
   * computed from it).
   *
   * @param builder the mutated builder
   * @param appended the primitive, boxed by advice
   * @param offset the builder length before the append
   * @param appendedLength the text the primitive rendered to
   * @since 1.1.0
   */
  public static void propagateAppendPrimitive(
      CharSequence builder, Object appended, int offset, int appendedLength) {
    if (builder == null || appended == null || offset < 0 || appendedLength <= 0) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    addSources(out, numberRanges(appended), appendedLength);
    addSources(out, derivedRanges(appended), appendedLength);
    addSources(out, derivedRangesDecimal(appended), appendedLength);
    if (out.isEmpty()) {
      return;
    }
    // Slide the whole-value window onto the text the append wrote.
    for (int i = 0; i < out.size(); i++) {
      TaintBridge.Range range = out.get(i);
      out.set(i, new TaintBridge.Range(offset, offset + appendedLength, range.source));
    }
    // The number rendered into the builder is one APPEND whose origin is the boxed primitive (its
    // registry entry, not a character slice), which is why the parent is the appended object.
    TaintBridge.addRanges(builder, out, TaintBridge.OpKind.APPEND, appended, offset, 0);
  }

  /**
   * {@code String.length()} (and the {@code CharSequence} widths behind it): the length is a
   * number derived from attacker data. Every application that validates by length and then
   * renders that length — {@code "id-" + raw.length()} — turns attacker bytes into a number that
   * later reaches a sink, and the number has no identity to mark. Registering the result in the
   * derived registry is what lets the render keep the flow.
   *
   * <p>Not recorded as request text: a sink receiving the raw {@code length()} result must not be
   * told "this number is attacker text".
   *
   * @param length the length the receiver reported
   * @param receiver the string whose length it is
   * @since 1.1.0
   */
  public static void propagateLength(int length, Object receiver) {
    if (receiver == null) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    collectSources(out, receiver, 0);
    addSources(out, derivedRanges(receiver), 0);
    if (out.isEmpty()) {
      return;
    }
    ArrayList<String> labels = new ArrayList<String>();
    for (TaintBridge.Range range : out) {
      if (range.source != null && !labels.contains(range.source)) {
        labels.add(range.source);
      }
    }
    TaintBridge.tagDerived(length, labels);
  }

  private static Long parseLongLenient(String text) {
    try {
      return Long.valueOf(Long.parseLong(text));
    } catch (NumberFormatException notAnInteger) {
      return null;
    }
  }

  /**
   * Registers the integral result of a binary arithmetic step whose operand was request data: the
   * value is derived from attacker input even though it is no longer the attacker's text (a length,
   * a hash, a counter). Called from the follow-up render point, so an operation over a derived
   * number that is then rendered back to text keeps the origin chain.
   *
   * <p>The rule is deliberately about <em>values</em>, not identity: {@code + * - / % ^} all
   * produce bits, and the JVM checker records the fact keyed on the resulting number. It is not
   * recorded as "request data" in the number registry — a sink judging a raw number must not treat
   * a derived one as attacker text.
   *
   * @param result the primitive's value
   * @param operands the operands of the step, boxed
   * @since 1.1.0
   */
  public static void propagateDerived(long result, Object... operands) {
    if (operands == null) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    for (Object operand : operands) {
      collectNumberSources(out, operand, 0);
      collectDerivedSources(out, operand);
    }
    if (out.isEmpty()) {
      return;
    }
    ArrayList<String> labels = new ArrayList<String>();
    for (TaintBridge.Range range : out) {
      if (range.source != null) {
        labels.add(range.source);
      }
    }
    TaintBridge.tagDerived(result, labels);
  }

  /**
   * {@link #propagateDerived} for a floating point result: the bit pattern goes into the decimal
   * registry, which keeps float/double values apart from the integral key space.
   *
   * @param result the primitive's value
   * @param operands the operands of the step, boxed
   * @since 1.1.0
   */
  public static void propagateDerivedDecimal(double result, Object... operands) {
    if (operands == null) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    for (Object operand : operands) {
      collectNumberSources(out, operand, 0);
      collectDerivedSources(out, operand);
    }
    if (out.isEmpty()) {
      return;
    }
    ArrayList<String> labels = new ArrayList<String>();
    for (TaintBridge.Range range : out) {
      if (range.source != null) {
        labels.add(range.source);
      }
    }
    TaintBridge.tagDerivedDecimal(
        Double.doubleToLongBits(result), labels);
  }

  /**
   * The origin of a floating point value derived from request data; mirrors
   * {@link #derivedRanges} over the decimal registry.
   *
   * @param value a boxed float or double
   * @return the labels as ranges, or null
   * @since 1.1.0
   */
  public static ArrayList<TaintBridge.Range> derivedRangesDecimal(Object value) {
    if (value instanceof Float) {
      float f = ((Float) value).floatValue();
      // A float that came out of an int/long conversion (i2f/l2f) keeps the integral value's
      // registration: the conversion itself produces no identity, so look the integral registry
      // up when the float is an exact integer.
      if (f == Math.rint(f) && !Float.isInfinite(f)) {
        ArrayList<TaintBridge.Range> byIntegral = TaintBridge.lookupDerived((long) f);
        if (byIntegral != null && !byIntegral.isEmpty()) {
          return byIntegral;
        }
      }
      // A float registered through the wide (double) path: its bit pattern is the double-promoted
      // value. The float bit pattern is a second key the caller may have used.
      ArrayList<TaintBridge.Range> byDouble = TaintBridge.lookupDerivedDecimal(
          Double.doubleToLongBits(((Float) value).doubleValue()));
      if (byDouble != null && !byDouble.isEmpty()) {
        return byDouble;
      }
      return TaintBridge.lookupDerivedDecimal(Integer.toUnsignedLong(
          Float.floatToRawIntBits(f)));
    }
    if (value instanceof Double) {
      return TaintBridge.lookupDerivedDecimal(
          Double.doubleToLongBits(((Double) value).doubleValue()));
    }
    return null;
  }

  /**
   * The origin of a number derived from request data (see {@link #propagateDerived}), or null.
   * Kept apart from {@link #numberRanges}: a derived value is not itself request text.
   *
   * @param value a boxed primitive or one of its wrapper types
   * @return the labels as ranges, or null
   * @since 1.1.0
   */
  public static ArrayList<TaintBridge.Range> derivedRanges(Object value) {
    if (value instanceof Character) {
      return TaintBridge.lookupDerived(((Character) value).charValue());
    }
    if (value instanceof Integer || value instanceof Long || value instanceof Short
        || value instanceof Byte) {
      return TaintBridge.lookupDerived(((Number) value).longValue());
    }
    if (value instanceof Boolean) {
      return TaintBridge.lookupDerived(((Boolean) value).booleanValue() ? 1L : 0L);
    }
    return null;
  }

  /**
   * Whether a primitive value was registered as request data in this request.
   *
   * @param value a boxed primitive or one of its wrapper types
   * @return true when the value's origin was registered
   * @since 1.0.0
   */
  public static boolean isTaintedNumber(Object value) {
    if (value == null) {
      return false;
    }
    ArrayList<TaintBridge.Range> ranges = numberRanges(value);
    return ranges != null && !ranges.isEmpty();
  }

  /** The registered origin of a primitive value, or null. */
  public static ArrayList<TaintBridge.Range> numberRanges(Object value) {
    if (value instanceof Character) {
      return TaintBridge.lookupNumber(((Character) value).charValue());
    }
    if (value instanceof Integer || value instanceof Long || value instanceof Short
        || value instanceof Byte) {
      return TaintBridge.lookupNumber(((Number) value).longValue());
    }
    if (value instanceof Boolean) {
      // A boolean has one bit of value space; the registry's 1/0 share it exactly.
      return TaintBridge.lookupNumber(((Boolean) value).booleanValue() ? 1L : 0L);
    }
    if (value instanceof Float) {
      return TaintBridge.lookupDecimal(Integer.toUnsignedLong(
          Float.floatToRawIntBits(((Float) value).floatValue())));
    }
    if (value instanceof Double) {
      return TaintBridge.lookupDecimal(Double.doubleToLongBits(((Double) value).doubleValue()));
    }
    return null;
  }

  private static void collectNumberSources(
      ArrayList<TaintBridge.Range> out, Object value, int length) {
    collectNumberSources(out, value, length, 0);
  }

  /**
   * The numeric twin of {@link #collectSources}: same bounded expansion, for the same reason —
   * a container may yield itself, and an unbounded walk over it is a stack overflow in the
   * application, not a missed source.
   */
  private static void collectNumberSources(
      ArrayList<TaintBridge.Range> out, Object value, int length, int depth) {
    if (value == null) {
      return;
    }
    if (depth >= MAX_SOURCE_DEPTH) {
      ArrayList<TaintBridge.Range> ranges = numberRanges(value);
      addSources(out, ranges, length);
      addSources(out, derivedRanges(value), length);
      addSources(out, derivedRangesDecimal(value), length);
      return;
    }
    if (value instanceof Object[]) {
      for (Object element : (Object[]) value) {
        collectNumberSources(out, element, length, depth + 1);
      }
      return;
    }
    if (value instanceof Iterable) {
      int expanded = 0;
      for (Object element : (Iterable<?>) value) {
        if (element == value) {
          break;
        }
        collectNumberSources(out, element, length, depth + 1);
        if (++expanded > MAX_SOURCE_ELEMENTS) {
          break;
        }
      }
      return;
    }
    ArrayList<TaintBridge.Range> ranges = numberRanges(value);
    if ((ranges == null || ranges.isEmpty())
        && (value instanceof Float || value instanceof Double)) {
      double d = ((Number) value).doubleValue();
      if (d == Math.rint(d) && !Double.isInfinite(d)) {
        // A float/double converted from a registered int/long keeps that origin (i2f/l2f).
        ranges = TaintBridge.lookupNumber((long) d);
      }
    }
    addSources(out, ranges, length);
    // A number derived from request data (a length, an offset) is attacker-derived even though it
    // is not registered as attacker text: rendering it back to a string must keep the flow.
    addSources(out, derivedRanges(value), length);
    addSources(out, derivedRangesDecimal(value), length);
  }

  /** Both derived registries (integral and floating) for one operand. */
  private static void collectDerivedSources(
      ArrayList<TaintBridge.Range> out, Object operand) {
    for (ArrayList<TaintBridge.Range> ranges
        : java.util.Arrays.asList(derivedRanges(operand), derivedRangesDecimal(operand))) {
      if (ranges != null) {
        for (TaintBridge.Range range : ranges) {
          if (range.source != null && !hasSource(out, range.source)) {
            out.add(new TaintBridge.Range(0, 0, range.source));
          }
        }
      }
    }
  }

  private static void addSources(
      ArrayList<TaintBridge.Range> out, ArrayList<TaintBridge.Range> ranges, int length) {
    if (ranges == null) {
      return;
    }
    for (int i = 0; i < ranges.size(); i++) {
      String source = ranges.get(i).source;
      if (source != null && !hasSource(out, source)) {
        out.add(new TaintBridge.Range(0, length, source));
      }
    }
  }

  /**
   * {@code String.split(String) / split(String, int)}: each returned piece is a substring of the
   * receiver, but which piece came from which slice depends on the separator positions the advice
   * does not recompute. Instead each piece whole-inherits the receiver's sources when the receiver
   * was tainted, so a later sink sees attacker data even when the injection payload landed in a
   * later piece. This over-approximates (a piece made only of clean text is marked) but never
   * under-approximates — the ASan "taint the whole" fallback for an unrecoverable transform.
   *
   * @param pieces the array returned by {@code split}; may be null
   * @param receiver the string that was split
   * @since 1.0.0
   */
  public static void propagateSplit(String[] pieces, CharSequence receiver) {
    if (pieces == null || receiver == null || pieces.length == 0) {
      return;
    }
    for (String piece : pieces) {
      if (piece == null) {
        continue;
      }
      int length = piece.length();
      ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
      copyWhole(out, receiver, length);
      if (!out.isEmpty()) {
        TaintBridge.setRanges(piece, out);
      }
    }
    TaintBridge.firePropagation(
        TaintBridge.OpKind.SPLIT, receiver, pieces, pieces.length, 0);
  }

  /**
   * {@code String.split(String)}: each piece is a literal substring of the receiver, so its offset
   * can be recovered by searching forward from the end of the previous piece. This is the exact
   * answer the whole-value fallback of {@link #propagateSplit} approximates: a piece of clean text
   * in front of the payload stays clean instead of reporting a false positive.
   *
   * <p>Searching is only used when every piece can be located in order (it might not be — an
   * escaped separator, a piece the regex rebuilt). If any piece cannot be found, the whole-value
   * fallback applies to the whole result, so the flow is never lost.
   *
   * @param pieces the array returned by {@code split}; may be null
   * @param receiver the string that was split
   * @param separatorLength the length of the separator in the receiver (1 for a literal separator)
   * @return true when every piece was located and the marks were written exactly; false when the
   *     caller should fall back to whole-value propagation
   * @since 1.0.0
   */
  public static boolean propagateSplitExact(String[] pieces, CharSequence receiver, int separatorLength) {
    if (pieces == null || receiver == null || pieces.length == 0) {
      return false;
    }
    String text = receiver.toString();
    int cursor = 0;
    int gap = Math.max(1, separatorLength);
    ArrayList<int[]> spans = new ArrayList<int[]>(pieces.length);
    for (String piece : pieces) {
      if (piece == null) {
        return false; // malformed result: let the caller fall back to whole-value
      }
      if (piece.isEmpty()) {
        // An empty piece sits between two adjacent separators: its position is the cursor itself.
        spans.add(new int[] {Math.min(cursor, text.length()), Math.min(cursor, text.length())});
        continue;
      }
      int at = text.indexOf(piece, cursor);
      if (at < 0) {
        return false;
      }
      spans.add(new int[] {at, at + piece.length()});
      cursor = at + piece.length() + gap;
    }
    for (int i = 0; i < pieces.length; i++) {
      String piece = pieces[i];
      if (piece == null) {
        continue;
      }
      ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
      int from = spans.get(i)[0];
      int to = spans.get(i)[1];
      copyShifted(out, receiver, -from, from, to);
      TaintBridge.setRanges(piece, out);
    }
    TaintBridge.firePropagation(
        TaintBridge.OpKind.SPLIT, receiver, pieces, pieces.length, 0);
    return true;
  }

  /**
   * {@code String.split(String)}: the same exact walk as {@link #propagateSplitExact}, but the
   * separator's own text is known, so an empty piece (two adjacent separators) keeps its absolute
   * position instead of being folded onto the cursor.
   *
   * @param pieces the array returned by {@code split}; may be null
   * @param receiver the string that was split
   * @param separator the literal separator
   * @return true when every piece was located and the marks were written exactly
   * @since 1.0.0
   */
  /**
   * Whether a split argument is a plain literal rather than a regular expression. Bootstrap-safe
   * because the split advice inlines into {@code java.lang.String}.
   *
   * @param separator the separator text
   * @return true when the text carries no regex metacharacter
   * @since 1.0.0
   */
  public static boolean isLiteralSeparator(String separator) {
    if (separator == null || separator.isEmpty()) {
      return false;
    }
    for (int i = 0; i < separator.length(); i++) {
      char c = separator.charAt(i);
      if ("\\^$.|?*+()[]{}".indexOf(c) >= 0) {
        return false;
      }
    }
    return true;
  }

  public static boolean propagateSplitLiteral(String[] pieces, CharSequence receiver, String separator) {
    if (pieces == null || receiver == null || separator == null) {
      return false;
    }
    String text = receiver.toString();
    int cursor = 0;
    ArrayList<int[]> spans = new ArrayList<int[]>(pieces.length);
    for (String piece : pieces) {
      if (piece == null) {
        return false;
      }
      if (piece.isEmpty()) {
        spans.add(new int[] {Math.min(cursor, text.length()), Math.min(cursor, text.length())});
        continue;
      }
      int at = text.indexOf(piece, cursor);
      if (at < 0) {
        return false;
      }
      spans.add(new int[] {at, at + piece.length()});
      cursor = at + piece.length() + Math.max(1, separator.length());
    }
    for (int i = 0; i < pieces.length; i++) {
      String piece = pieces[i];
      if (piece == null) {
        continue;
      }
      ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
      int from = spans.get(i)[0];
      int to = spans.get(i)[1];
      copyShifted(out, receiver, -from, from, to);
      TaintBridge.setRanges(piece, out);
    }
    // One SPLIT for the call, not one per piece: the pieces' own writes carry their slices, and
    // the caller's step is "this receiver became these pieces" (the sibling exact walks report
    // the same way). Without this the literal-separator overload was the one split shape a
    // listening store never saw.
    TaintBridge.firePropagation(
        TaintBridge.OpKind.SPLIT, receiver, pieces, pieces.length, 0);
    return true;
  }

  /**
   * {@code String.trim()} / {@code strip*()}: the result is a window of the receiver, so the
   * payload's slice keeps its position relative to the window. The advice computes the leading and
   * trailing characters the JDK removed and passes them here; a range that lay only in the removed
   * whitespace disappears instead of becoming a false positive on the whole result.
   *
   * @param result the trimmed string
   * @param source the original string
   * @param leading how many characters were removed from the front
   * @param trailing how many characters were removed from the back
   * @return false when the numbers do not describe a window of the source (the caller then falls
   *     back to whole-value propagation)
   * @since 1.0.0
   */
  public static boolean propagateTrim(
      CharSequence result, CharSequence source, int leading, int trailing) {
    if (result == null || source == null || leading < 0 || trailing < 0) {
      return false;
    }
    // A clean source has nothing to copy: probing first keeps the common case from allocating an
    // ArrayList that setRanges would then discard as empty. JFR on a 60 s hot loop attributed ~4.4k
    // samples a second to this allocation alone.
    if (!TaintBridge.hasAnyMark(source)) {
      TaintBridge.setRanges(result, null);
      return true;
    }
    int end = Math.max(leading, source.length() - trailing);
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyShifted(out, source, -leading, leading, end);
    TaintBridge.setRanges(result, out, TaintBridge.OpKind.TRIM, source, leading, trailing);
    return true;
  }

  /**
   * {@code String.repeat(int)}: the result is the receiver laid down {@code count} times in a row,
   * so every slice of the receiver reappears at the same relative offset in each copy. The mapping
   * is exact — a clean prefix of the receiver stays a clean prefix in every copy, and a payload that
   * sat in one place now sits in {@code count} places — which is why the whole-result fallback is
   * the wrong answer here: it would mark text the application never repeated from attacker data.
   *
   * <p>A slice that is a whole-object mark ({@code [0,0)}, how a linked carrier projects its
   * sources) cannot be offset per copy; it covers the whole result instead, which is the honest
   * coarse answer for "this value's origin is a carrier I cannot slice".
   *
   * @param result the repeated string
   * @param source the receiver
   * @param count how many times the receiver was laid down (a non-positive count is a no-op)
   * @return false when the mapping cannot be rebuilt (the caller then records a whole-value mark)
   * @since 1.1.0
   */
  public static boolean propagateRepeat(CharSequence result, CharSequence source, int count) {
    if (result == null || source == null) {
      return false;
    }
    if (count <= 0 || source.length() <= 0) {
      // Both are exact, empty answers rather than a failed rebuild: repeat(0) is the empty
      // string and a repeat of the empty receiver is the empty string. Returning true here keeps
      // the caller from stamping a whole-value mark on a value that holds no attacker text.
      TaintBridge.setRanges(result, null);
      return true;
    }
    int span = source.length();
    // A clean source has nothing to copy: probing first keeps the common case from allocating.
    if (!TaintBridge.hasAnyMark(source)) {
      TaintBridge.setRanges(result, null);
      return true;
    }
    ArrayList<TaintBridge.Range> ranges = TaintBridge.lookup(source);
    if (ranges == null || ranges.isEmpty()) {
      return false;
    }
    int length = result.length();
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    for (int copy = 0; copy < count; copy++) {
      int shift = copy * span;
      for (int i = 0; i < ranges.size(); i++) {
        TaintBridge.Range range = ranges.get(i);
        if (range.end <= range.start) {
          // A whole-object mark: it belongs to the whole repeated text, not to one offset.
          if (range.source != null && !range.source.isEmpty() && !hasSource(out, range.source)) {
            out.add(new TaintBridge.Range(0, length, range.source));
          }
          continue;
        }
        int start = Math.max(range.start, 0);
        int end = Math.min(range.end, span);
        if (start < end) {
          out.add(new TaintBridge.Range(start + shift, end + shift, range.source));
        }
      }
    }
    TaintBridge.setRangesBounded(result, out, TaintBridge.OpKind.REPEAT, source, count, span);
    return true;
  }

  /**
   * {@code String.replace(CharSequence, CharSequence)}: the result is the receiver with every
   * occurrence of one literal replaced by another, so its offsets can be rebuilt by walking the
   * replacement. Passing the literal values lets a piece of the receiver that was cut away lose its
   * mark instead of leaving the whole result tainted.
   *
   * <p>If the mapping cannot be rebuilt (the result does not parse back into the receiver's text
   * with the replacement applied), nothing is written and the caller keeps its whole-value mark:
   * imprecision is acceptable, a silent flow loss is not.
   *
   * @param result the replaced string
   * @param source the original string
   * @param target the literal that was replaced
   * @param replacement the literal that took its place
   * @return true when the mapping was rebuilt; false when nothing was written and the caller
   *     should keep its whole-value mark
   * @since 1.0.0
   */
  public static boolean propagateReplaceExact(
      CharSequence result, CharSequence source, CharSequence target, CharSequence replacement) {
    if (result == null || source == null || target == null || replacement == null) {
      return false;
    }
    String from = source.toString();
    String to = result.toString();
    String needle = target.toString();
    String plug = replacement.toString();
    ArrayList<TaintBridge.Range> ranges = TaintBridge.lookup(source);
    if (ranges == null || ranges.isEmpty()) {
      // A clean receiver cannot keep a span alive through the walk, but the replacement literal
      // may itself be marked (String.replaceAll compiles and matches a regex, so a woven internal
      // can hand it a tainted replacement). Decline: the caller's propagateTransform collects the
      // arguments' marks as a whole-value KEEP, which is the honest shape for a rebuilt text.
      return false;
    }
    if (needle.isEmpty()) {
      // insert-at-every-position semantics: the mapping is not a substring walk; leave the
      // caller's whole-value mark untouched.
      return false;
    }
    if (to.length() != from.length()
            - countOccurrences(from, needle) * (needle.length() - plug.length())) {
      // The result is not a literal replacement of the receiver (a regex rebuilt it differently):
      // do not guess, keep the caller's whole-value mark.
      return false;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    int src = 0;
    int dst = 0;
    while (true) {
      int at = from.indexOf(needle, src);
      if (at < 0) {
        int tail = from.length() - src;
        if (tail > 0 && !to.regionMatches(dst, from, src, tail)) {
          return false;
        }
        copyShifted(out, source, dst - src, src, from.length());
        break;
      }
      int run = at - src;
      if (run > 0 && !to.regionMatches(dst, from, src, run)) {
        return false;
      }
      copyShifted(out, source, dst - src, src, at);
      dst += run;
      if (!to.regionMatches(dst, plug, 0, plug.length())) {
        return false;
      }
      dst += plug.length();
      src = at + needle.length();
    }
    // No surviving span is not a failure. When every marked character was taken out by the
    // replacement, the result is built entirely from the caller's own literals ("abc" -> "safe"):
    // that is exactly the not-attacker-controlled case this walk exists to express, and an empty
    // write is the truthful shape (the caller's whole-value KEEP must not be reinstalled over
    // text that no longer holds any of the payload). A partially replaced payload keeps the slices
    // of the run that survived ("awb" -> "ab" keeps `[0,1)[1,2)`).
    // A literal replacement is a REPLACE whose window is the whole receiver (the store's REPLACE
    // op is (from,to,newLength), and the exact walk rebuilt each span).
    TaintBridge.setRangesBounded(
        result, out, TaintBridge.OpKind.REPLACE, source, 0, result.length());
    return true;
  }

  private static int countOccurrences(String text, String needle) {
    int count = 0;
    int at = 0;
    while ((at = text.indexOf(needle, at)) >= 0) {
      count++;
      at += needle.length();
    }
    return count;
  }

  /**
   * A {@link java.util.stream.IntStream#toArray()} of code points taken from a string: the
   * receiving {@code int[]} carries the string's taint as an object-level mark, so a
   * {@code new String(int[])} built from it can be marked again. The array shape cannot say which
   * element came from where, which is why the mark is whole-array.
   *
   * @param result the code point array
   * @param source the string it was derived from
   * @since 1.0.0
   */
  public static void propagateCodePoints(int[] result, Object source) {
    if (result == null || source == null || result.length == 0) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyLenient(out, source, 0, 0, result.length);
    TaintBridge.setRangesBounded(result, out);
  }

  /**
   * An {@link Integer} parsed out of a tainted string: the boxed number is a different identity
   * from the request value, so the flow would end here. A number has no textual slices (it is a
   * value, not a character sequence), so the honest carrier is an object-level label — "this number
   * came from request data" — which survives into {@code String.valueOf(int)} and the string
   * concatenation that follows.
   *
   * @param result the boxed number
   * @param source the text it was parsed from
   * @since 1.0.0
   */
  public static void propagateNumber(Object result, Object source) {
    if (result == null || source == null) {
      return;
    }
    propagateLabels(result, source);
    List<String> labels = TaintBridge.sources(source);
    if (labels.isEmpty()) {
      return;
    }
    registerNumber(result, labels);
  }

  /**
   * {@code String.charAt(int)} / {@code String.codePointAt(int)}: the returned primitive is not an
   * object, so the character's code is registered in the request's number registry. Rendering it
   * later ({@code String.valueOf(c)}, {@code String.format("%c", c)}) finds the registration.
   *
   * @param code the character code or code point
   * @param source the string it was read from
   * @since 1.0.0
   */
  public static void propagateCharCode(int code, Object source) {
    if (source == null) {
      return;
    }
    List<String> labels = TaintBridge.sources(source);
    if (labels.isEmpty()) {
      return;
    }
    TaintBridge.tagNumber(code, labels);
  }

  /**
   * Registers the elements of a {@code char[]}/{@code byte[]} in the request's number registry.
   * The array's own slices say where text landed; the registry is what lets an element read out of
   * it as a primitive (the per-character hex/unicode encoders) still be recognised when rendered
   * back to text. Bootstrap-resolvable on purpose: the {@code toCharArray}/{@code getBytes} advice
   * is inlined into {@code java.lang.String} and cannot call agent-side classes.
   *
   * @param array the character or byte array
   * @param source the string it came from
   * @since 1.0.0
   */
  /**
   * {@code chars[i] = taintedChar} / {@code bytes[i] = taintedByte}: the written element is a
   * primitive with no identity, but the array slot holds it. Mark the one-element window
   * {@code [index, index+1)} so a later {@code new String(chars)} / window copy keeps the flow.
   * The element's origin is the request's number registry (a {@code char} read from a String was
   * registered by {@code charAt}, a {@code byte} by {@code getBytes}).
   *
   * @param array the array written to
   * @param index the slot
   * @param element the primitive written, boxed
   * @since 1.1.0
   */
  public static void propagateElementWrite(Object array, int index, Object element) {
    if (array == null || index < 0 || element == null) {
      return;
    }
    int length = array instanceof char[] ? ((char[]) array).length
        : array instanceof byte[] ? ((byte[]) array).length
        : array instanceof Object[] ? ((Object[]) array).length : 0;
    if (index >= length) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    addSources(out, numberRanges(element), 1);
    addSources(out, derivedRanges(element), 1);
    addSources(out, derivedRangesDecimal(element), 1);
    ArrayList<TaintBridge.Range> labels = new ArrayList<TaintBridge.Range>(out.size());
    for (TaintBridge.Range range : out) {
      if (range.source != null) {
        labels.add(new TaintBridge.Range(index, index + 1, range.source));
      }
    }
    if (!labels.isEmpty()) {
      // The element's slot is the step: a store keyed on the array sees which index gained a
      // source, instead of an anonymous hand-off (or, before this, no step at all).
      TaintBridge.addRanges(array, labels, TaintBridge.OpKind.CONTAINER, element, index, index + 1);
    }
  }

  public static void propagateElementCodes(Object array, Object source) {
    if (array == null || source == null) {
      return;
    }
    List<String> labels = TaintBridge.sources(source);
    if (labels.isEmpty()) {
      return;
    }
    if (array instanceof char[]) {
      // Register each DISTINCT character once: the registry is keyed by value, so a second
      // registration of the same char only costs a map lookup and a hasLabel scan. A 40-char
      // text with 20 distinct characters went from 40 registrations to 20, and the repeated
      // lookup was the bulk of toCharArray's marked overhead (measured 995 ns vs 33 ns unmarked).
      //
      // The set is a small local array, not a HashSet: a char is 16 bits and a text is short, and
      // a 65536-bit bitmap costs 8 KB -- too much for a hot path. A bounded linear scan over the
      // seen chars is cheaper for the few distinct characters a real string has.
      char[] seen = new char[16];
      int seenCount = 0;
      for (char c : (char[]) array) {
        boolean known = false;
        for (int k = 0; k < seenCount; k++) {
          if (seen[k] == c) {
            known = true;
            break;
          }
        }
        if (known) {
          continue;
        }
        if (seenCount < seen.length) {
          seen[seenCount++] = c;
        }
        TaintBridge.tagNumber(c, labels);
      }
    } else if (array instanceof byte[]) {
      // Signed semantics: a byte widened to int is sign-extended, which is how
      // String.format("%02x", (byte) b) sees it. Dedupe by value, same reason as the char path.
      byte[] seen = new byte[16];
      int seenCount = 0;
      for (byte b : (byte[]) array) {
        boolean known = false;
        for (int k = 0; k < seenCount; k++) {
          if (seen[k] == b) {
            known = true;
            break;
          }
        }
        if (known) {
          continue;
        }
        if (seenCount < seen.length) {
          seen[seenCount++] = b;
        }
        TaintBridge.tagNumber(b, labels);
      }
    }
  }

  /**
   * {@code StringBuilder.appendCodePoint(int)}: a registered code point is appended as its
   * rendered characters, so the appended window inherits the registration.
   *
   * @param builder the builder that received the code point
   * @param codePoint the appended code point
   * @param offset the builder length before the append
   * @since 1.0.0
   */
  public static void propagateAppendRendered(CharSequence builder, int codePoint, int offset) {
    if (builder == null || offset < 0) {
      return;
    }
    ArrayList<TaintBridge.Range> ranges = TaintBridge.lookupNumber(codePoint);
    if (ranges == null || ranges.isEmpty()) {
      return;
    }
    int added = builder.length() - offset;
    if (added <= 0) {
      // The append advice runs after the builder's own text was written by appendCodePoint, so a
      // caller that invoked this helper directly has no window: still mark the tail the code point
      // renders to (one or two chars), which is the only honest answer for a code point.
      added = Character.charCount(codePoint);
      offset = Math.max(0, builder.length() - added);
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    for (int i = 0; i < ranges.size(); i++) {
      String source = ranges.get(i).source;
      if (source != null && !hasSource(out, source)) {
        out.add(new TaintBridge.Range(offset, offset + added, source));
      }
    }
    // Same shape as append(char): the rendered code point is one APPEND from the number registry.
    TaintBridge.addRanges(
        builder, out, TaintBridge.OpKind.APPEND, Integer.valueOf(codePoint), offset, 0);
  }

  /**
   * {@code StringBuilder.append(char)} / {@code StringBuffer.append(char)}: the character is a
   * primitive, and when it was registered as a request value the appended one-character window
   * inherits its origin. A rebuild loop ({@code for (i) sb.append(s.charAt(i))}) is exactly this,
   * and the value-level {@code append(String)} advice never sees it — the builder gets a bare char.
   *
   * @param builder the builder that received the character
   * @param ch the appended character
   * @param offset the builder length before the append (or {@code Integer.MIN_VALUE} when the
   *     advice could not enter)
   * @since 1.1.0
   */
  public static void propagateAppendChar(CharSequence builder, char ch, int offset) {
    if (builder == null || offset < 0) {
      return;
    }
    ArrayList<TaintBridge.Range> ranges = TaintBridge.lookupNumber(ch);
    if (ranges == null || ranges.isEmpty()) {
      return;
    }
    int added = builder.length() - offset;
    if (added <= 0) {
      added = 1;
      offset = Math.max(0, builder.length() - added);
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    for (int i = 0; i < ranges.size(); i++) {
      String source = ranges.get(i).source;
      if (source != null && !hasSource(out, source)) {
        out.add(new TaintBridge.Range(offset, offset + added, source));
      }
    }
    // The character rendered into the builder is one APPEND whose origin is the character
    // registry entry, not a slice of an argument value.
    TaintBridge.addRanges(builder, out, TaintBridge.OpKind.APPEND, Character.valueOf(ch), offset, 0);
  }

  private static void registerNumber(Object value, List<String> labels) {
    if (value instanceof Character) {
      TaintBridge.tagNumber(((Character) value).charValue(), labels);
    } else if (value instanceof Boolean) {
      TaintBridge.tagNumber(((Boolean) value).booleanValue() ? 1L : 0L, labels);
    } else if (value instanceof Double) {
      TaintBridge.tagDecimal(Double.doubleToLongBits(((Double) value).doubleValue()), labels);
    } else if (value instanceof Float) {
      TaintBridge.tagDecimal(Integer.toUnsignedLong(
          Float.floatToRawIntBits(((Float) value).floatValue())), labels);
    } else if (value instanceof Number) {
      TaintBridge.tagNumber(((Number) value).longValue(), labels);
    }
  }

  /**
   * The result of {@code String.intern()} called at an application call site: the canonical pool
   * instance is shared process-wide, so the origin is recorded beside it (see {@link
   * TaintBridge#propagateIntern}). Returns {@code result} so a call-site rewrite can leave the
   * stack unchanged.
   *
   * @param source the receiver of {@code intern()}
   * @param result the canonical instance it returned
   * @return {@code result}
   * @since 1.0.0
   */
  public static String propagateInternResult(String source, String result) {
    try {
      TaintBridge.propagateIntern(result, source);
    } catch (Throwable ignored) {
      // the rewrite must never change the call's result
    }
    return result;
  }


  /**
   * A stream (or any carrier that is not a {@code CharSequence}) received tainted bytes: the
   * carrier gets the array's sources as object-level marks so a later read from it can be resolved.
   *
   * @param carrier the stream or buffer that received the data
   * @param source the value whose sources it inherits
   * @since 1.0.0
   */
  public static void propagateWritten(Object carrier, Object source) {
    if (carrier == null || source == null || carrier == source) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyWhole(out, source, 0);
    TaintBridge.addRanges(carrier, out);
  }

  /**
   * {@code String.lines()} / {@code String.splitAsStream()}: the stream's elements are windows of
   * the receiver, but the split happens inside the JDK, before any element exists, so no advice can
   * see the pieces. The stream object itself is therefore linked to the receiver — the same shape
   * {@code setVia} uses for a {@code Reader} or {@code InputStream} — and every terminal operation
   * that materializes elements projects the link onto them.
   *
   * <p>The link is recorded unconditionally: a stream over a clean literal answers nothing when
   * resolved, so the cost of a clean receiver is one {@code vias} entry that resolves to null, not
   * a false mark.
   *
   * @param stream the stream the JDK returned
   * @param source the string it walks
   * @since 1.1.0
   */
  public static void propagateLinesStream(Object stream, CharSequence source) {
    if (stream == null || source == null || stream == source) {
      return;
    }
    // The receiver's marks go onto the stream as whole-object marks ([0,0)). They are replaced by
    // the elements' own windows as each terminal hands an element out; until then they are what
    // makes a stream over attacker text answer "tainted" and a stream over a literal answer clean.
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyWhole(out, source, 0);
    TaintBridge.addRanges(stream, out);
  }

  /**
   * A materialized element of a stream that came out of a receiver ({@code lines()},
   * {@code splitAsStream()}): the element is a window of the receiver, so it inherits the
   * receiver's marks as a whole value. The split happens inside the JDK, so the element's own
   * offsets cannot be mapped back onto the receiver; inheriting the whole value keeps the flow, and
   * a line of a clean literal stays clean because the carrier yields nothing.
   *
   * <p>The copy is eager rather than a second {@code setVia} link: the link shape is
   * {@code (0,0,"",carrier)}, which a textual sink never reports (only {@code hasAnyMark} sees it).
   * Copying the carrier's sources onto the element as {@code [0,length)} is what makes the element
   * answer like the receiver it was cut from.
   *
   * @param element the element the terminal operation produced
   * @param stream the stream it was taken from
   * @since 1.1.0
   */
  public static void propagateStreamElement(Object element, Object stream) {
    if (element == null || stream == null || element == stream) {
      return;
    }
    int length =
        element instanceof CharSequence
            ? ((CharSequence) element).length()
            : element instanceof Object[] ? ((Object[]) element).length : 0;
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyWhole(out, stream, length);
    if (!out.isEmpty()) {
      TaintBridge.setRanges(element, out);
    }
  }

  /**
   * {@code ByteArrayOutputStream.toByteArray()} and friends: the returned array is a copy of the
   * buffer's bytes, but its length is only known after growth, so the array re-exports the buffer's
   * current marks instead of a computed interval. Resolving the link at read time means a buffer
   * filled after the array was taken still answers correctly.
   *
   * @param result the array that was produced
   * @param carrier the buffer it was produced from
   * @since 1.0.0
   */
  public static void propagateVia(Object result, Object carrier) {
    if (result == null || carrier == null || result == carrier) {
      return;
    }
    // The link is resolved against the carrier's marks when the value is read, so a buffer that is
    // filled after the link is still followed. Recording it unconditionally is what makes that
    // work; gating on "carrier already tainted" would drop exactly the delayed case.
    TaintBridge.setVia(result, carrier);
  }

  /**
   * A filter stream was built on another stream: reads from the filter yield the wrapped stream's
   * data, so the filter re-exports it. No byte copying, no length guess — the link is resolved
   * whenever the filter is asked about taint.
   *
   * @param stream the wrapping stream
   * @param wrapped the stream it wraps
   * @since 1.0.0
   */
  /**
   * A {@code PipedInputStream/PipedOutputStream} pair: the read end re-exports whatever the write
   * end received. The pair is linked by the constructor ({@code PipedInputStream(out, size)} or
   * {@code out.connect(in)}); this is the same link as {@link #propagateStreamOf}, named for the
   * raw constructor hook.
   *
   * @param stream the read end
   * @param out the write end it is connected to
   * @since 1.1.0
   */
  public static void propagateStreamOfLink(Object stream, Object out) {
    if (stream == null || out == null || stream == out) {
      return;
    }
    TaintBridge.setVia(stream, out);
  }

  public static void propagateStreamOf(Object stream, Object wrapped) {
    if (stream == null || wrapped == null || stream == wrapped) {
      return;
    }
    TaintBridge.setVia(stream, wrapped);
  }

  /**
   * {@code ByteBuffer}/{@code CharBuffer} produced by encoding or decoding attacker data: the
   * buffer's content is the bytes/chars of the value the codec consumed, and later reads
   * ({@code buffer.get(bytes)} / {@code CharBuffer.toString()}) hand that content on. The link is
   * recorded on the buffer itself rather than as an interval, because the codec decides how many
   * bytes/chars a character became.
   *
   * @param buffer the encoded/decoded buffer
   * @param source the value the codec consumed
   * @since 1.1.0
   */
  public static void propagateBufferOf(Object buffer, Object source) {
    if (buffer == null || source == null || buffer == source) {
      return;
    }
    TaintBridge.setVia(buffer, source);
  }

  /**
   * A codec object ({@code CharsetEncoder}/{@code CharsetDecoder}) was handed attacker data: the
   * buffer it answers with will carry it, but the buffer is created inside the codec, so the link
   * has to travel through the codec first. {@code encode(CharBuffer)} / {@code decode(ByteBuffer)}
   * resolve their argument's marks and copy them onto the result.
   *
   * @param codec the encoder/decoder that consumed the value
   * @param source the value it consumed
   * @since 1.1.0
   */
  public static void propagateCodecState(Object codec, Object source) {
    if (codec == null || source == null || codec == source) {
      return;
    }
    TaintBridge.setVia(codec, source);
  }

  /**
   * A serialized object or {@code String} was read back: the bytes were attacker data, and the
   * deserializer rebuilt the value from them. A whole-value mark is the only correct answer (the
   * object graph's field offsets do not exist in the stream), so the fresh value inherits every
   * source the stream carried.
   *
   * @param result the object the deserializer produced
   * @param source the stream it read through
   * @since 1.1.0
   */
  public static void propagateDeserialized(Object result, Object source) {
    if (result == null || source == null || result == source) {
      return;
    }
    // A read-back container: the elements are fresh objects, but the original container's
    // elements were marked per-element. Align them by index so reading the clean element does not
    // report (the whole-container re-mark would). This is the only shape where element identity
    // survives serialization (an ordered array/list; a set's iteration order changes, so it falls
    // through to the whole-value mark).
    Object original = resolveOriginalContainer(source);
    if (original != null && copyElements(result, original)) {
      return;
    }
    // A single object with fields (a bean): the original object's fields were marked at the field
    // they came from, but serialization replaces the field values with fresh Strings/objects, so
    // the read-back object would otherwise be one whole-value mark. Align the fields by name.
    Object originalBean = resolveOriginalObject(source);
    if (originalBean != null && copyFields(result, originalBean)) {
      return;
    }
    // A stream is a carrier the codec chain re-exports; resolve its marks whole.
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyWhole(out, source, 0);
    if (!out.isEmpty()) {
      TaintBridge.setRangesBounded(result, out);
      return;
    }
    // A stream that was only linked (via a byte[] buffer) has no slices of its own; keep the link
    // so a later read of the result still resolves through the carrier.
    TaintBridge.setVia(result, source);
  }

  /**
   * The original value a deserialized stream was written from (the {@code writeObject} link).
   * Only an {@code Object[]} or a {@code List} qualifies, because their element order is stable
   * across a round trip; a set's order is not, so it is left to the whole-value mark.
   */
  private static Object resolveOriginalContainer(Object stream) {
    return findContainer(stream, 0);
  }

  /** Walk the link chain (bounded) looking for the original array/list a stream was written from. */
  private static Object findContainer(Object value, int depth) {
    if (value == null || depth > 8) {
      return null;
    }
    if (value instanceof Object[] || value instanceof java.util.List
        || value instanceof java.util.Set) {
      return value;
    }
    ArrayList<Object> carriers = TaintBridge.linkedCarriers(value);
    if (carriers == null) {
      return null;
    }
    for (int i = 0; i < carriers.size(); i++) {
      Object next = findContainer(carriers.get(i), depth + 1);
      if (next != null) {
        return next;
      }
    }
    return null;
  }

  /**
   * The original object a deserialized stream was written from — any non-container object, walked
   * through the link chain (bounded). A bean's own fields keep their marks at the field they came
   * from; alignment by field name avoids re-marking the whole bean.
   */
  private static Object resolveOriginalObject(Object stream) {
    Object found = findObject(stream, 0);
    // Containers are handled by the element path; a bean is anything else with a class (not a
    // String, not a primitive wrapper).
    if (found == null || found instanceof Object[] || found instanceof java.util.Collection
        || found instanceof CharSequence) {
      return null;
    }
    return found;
  }

  private static Object findObject(Object value, int depth) {
    if (value == null || depth > 8) {
      return null;
    }
    if (value instanceof Object[] || value instanceof java.util.Collection) {
      return null; // a container: the element path owns it
    }
    if (!isStreamOrBuffer(value.getClass())) {
      return value;
    }
    ArrayList<Object> carriers = TaintBridge.linkedCarriers(value);
    if (carriers == null) {
      return null;
    }
    for (int i = 0; i < carriers.size(); i++) {
      Object next = findObject(carriers.get(i), depth + 1);
      if (next != null) {
        return next;
      }
    }
    return null;
  }

  /** Whether the type is a stream/byte carrier (its link points at the value it transported). */
  private static boolean isStreamOrBuffer(Class<?> type) {
    if (type.isArray() || type.isPrimitive()) {
      return true; // a byte[]/char[] carrier: walk past it to the object it came from
    }
    String name = type.getName();
    return name.startsWith("java.io.")
        || name.startsWith("java.util.zip.")
        || name.startsWith("java.nio.")
        || name.equals("java.lang.String");
  }

  /**
   * Align the deserialized container's elements to the original's by index, linking each fresh
   * element to its marked original. Returns {@code false} when the shapes do not line up, so the
   * caller falls back to the whole-value mark.
   */
  private static boolean copyElements(Object result, Object original) {
    Object[] fresh = elementsOf(result);
    Object[] old = elementsOf(original);
    if (fresh == null || old == null || fresh.length != old.length) {
      return false;
    }
    boolean ordered = result instanceof Object[] || result instanceof java.util.List;
    for (int i = 0; i < fresh.length; i++) {
      Object from = ordered ? old[i] : matchByValue(old, fresh[i]);
      if (from != null && TaintBridge.hasAnyMark(from)) {
        TaintBridge.setVia(fresh[i], from);
      }
    }
    return true;
  }

  /**
   * Align the read-back bean's fields to the original's by name. Each field that carried a mark
   * on the original is linked to the fresh field's value, so reading the clean field stays clean.
   * Returns false when the shapes do not match (different classes or no fields), so the caller
   * falls back to the whole-value mark.
   */
  private static boolean copyFields(Object result, Object original) {
    if (result == null || original == null || result.getClass() != original.getClass()) {
      return false;
    }
    java.lang.reflect.Field[] fields = original.getClass().getFields();
    if (fields.length == 0) {
      return false;
    }
    boolean any = false;
    for (int i = 0; i < fields.length; i++) {
      try {
        Object from = fields[i].get(original);
        Object to = fields[i].get(result);
        if (from != null && to != null && from != to && TaintBridge.hasAnyMark(from)) {
          TaintBridge.setVia(to, from);
          any = true;
        }
      } catch (Throwable unreadable) {
        // a field the reflective access cannot read is skipped; the rest still align
      }
    }
    return any;
  }

  /** For an unordered container: the original element equal to {@code fresh}, or null. */
  private static Object matchByValue(Object[] old, Object fresh) {
    for (int i = 0; i < old.length; i++) {
      if (old[i] == fresh || (old[i] != null && old[i].equals(fresh))) {
        return old[i];
      }
    }
    return null;
  }

  private static Object[] elementsOf(Object container) {
    if (container instanceof Object[]) {
      return (Object[]) container;
    }
    if (container instanceof java.util.List) {
      return ((java.util.List<?>) container).toArray();
    }
    // A set: iteration order is not stable across a round trip, so elements are aligned by value
    // (the copyElements path falls back to that when the ordered alignment would be wrong).
    if (container instanceof java.util.Set) {
      return ((java.util.Set<?>) container).toArray();
    }
    return null;
  }

  /**
   * {@code ObjectOutputStream.writeObject(value)}: the stream now holds the value's data, so a
   * later read of the same stream (a round trip, or a {@code ByteArrayOutputStream} the bytes were
   * taken from) must be able to resolve the marks. The stream is linked to the value, which
   * {@link #propagateDeserialized} and {@link #propagateWritten} resolve.
   *
   * @param stream the object stream that received the value
   * @param value the serialized value
   * @since 1.1.0
   */
  public static void propagateSerialized(Object stream, Object value) {
    if (stream == null || value == null || stream == value) {
      return;
    }
    // The stream's own marks are the value's sources, copied whole: every later byte taken from
    // the stream (or from the sink it writes through) then answers with a real source label, not
    // just an identity link. The serialized bytes are not kept in the stream — they are written
    // through to the sink it was built on — so a whole-object mark on the stream is the link the
    // read-back and the sink's toByteArray both resolve through.
    // Snapshot the construction carrier *before* setVia(stream, value): setVia keeps only the
    // last writer's carrier, so a later call would drop the sink link we need here.
    ArrayList<Object> carriers = TaintBridge.linkedCarriers(stream);
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyWhole(out, value, 0);
    if (!out.isEmpty()) {
      TaintBridge.addRanges(stream, out);
    }
    TaintBridge.setVia(stream, value);
    // The sink (a ByteArrayOutputStream, a file, a socket) receives the bytes; a caller that takes
    // them from the sink and reads them back never touches the ObjectOutputStream again, so the
    // sink carries the source too. It is found through the stream's construction link.
    if (carriers != null) {
      for (int i = 0; i < carriers.size(); i++) {
        Object carrier = carriers.get(i);
        if (carrier != value) {
          ArrayList<TaintBridge.Range> sinkOut = new ArrayList<TaintBridge.Range>();
          copyWhole(sinkOut, value, 0);
          if (!sinkOut.isEmpty()) {
            TaintBridge.addRanges(carrier, sinkOut);
          }
          // Also keep the identity link: a read-back container resolves the original element
          // array through this chain (sink -> stream -> value) to align elements by index.
          TaintBridge.setVia(carrier, value);
        }
      }
    }
  }

  /**
   * A reader was constructed over attacker data (a {@code StringReader}, an
   * {@code InputStreamReader} over a linked stream): a later {@code read()} yields the same text.
   * The reader re-exports the source, exactly as a filter stream re-exports its wrapped stream.
   *
   * @param reader the reader
   * @param source the value its constructor received
   * @since 1.1.0
   */
  public static void propagateReaderOf(Object reader, Object source) {
    if (reader == null || source == null || reader == source) {
      return;
    }
    TaintBridge.setVia(reader, source);
  }

  /**
   * A writer was constructed over a carrier (a {@code StringWriter}, an
   * {@code OutputStreamWriter} over a linked stream): text written through it lands in that
   * carrier. The writer remembers the carrier, and {@code write(...)} stamps the carrier's slices.
   *
   * @param writer the writer
   * @param carrier the sink it writes into
   * @since 1.1.0
   */
  public static void propagateWriterOf(Object writer, Object carrier) {
    if (writer == null || carrier == null || writer == carrier) {
      return;
    }
    TaintBridge.setVia(writer, carrier);
  }

  /**
   * {@code Reader.read()} / {@code BufferedReader.readLine(...)} returning into a caller-owned
   * buffer, or a fresh {@code String}: the text read is the reader's content, so the result
   * inherits what the reader re-exports. Whole-value is the honest projection: the reader owns the
   * decode and no character window of the result maps onto a window of its source.
   *
   * @param result the read value (a {@code char[]} or a {@code String})
   * @param source the reader that produced it
   * @since 1.1.0
   */
  public static void propagateReaderRead(Object result, Object source) {
    if (result == null || source == null || result == source) {
      return;
    }
    if (result instanceof String) {
      propagateTransform((String) result, source);
      return;
    }
    if (result instanceof char[]) {
      char[] chars = (char[]) result;
      ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
      copyWhole(out, source, chars.length);
      if (!out.isEmpty()) {
        TaintBridge.addRanges(result, out);
      }
    }
  }

  /**
   * The source a {@code java.util.Scanner} was built over: {@code new Scanner(String)} keeps the
   * string in its private {@code source} field, and a token it reads is a substring of that source.
   * Resolved by reflection because the JDK class's constructor cannot be woven.
   *
   * @param scanner a Scanner
   * @return the Readable/CharSequence it reads from, or {@code null}
   * @since 1.1.0
   */
  public static Object sourceBehindScanner(Object scanner) {
    if (scanner == null || !"java.util.Scanner".equals(scanner.getClass().getName())) {
      return null;
    }
    try {
      java.lang.reflect.Field source = java.util.Scanner.class.getDeclaredField("source");
      source.setAccessible(true);
      return source.get(scanner);
    } catch (Throwable unavailable) {
      return null;
    }
  }

  /**
   * The text behind a {@code StringReader}, read through its private {@code str} field. A JDK
   * class's constructor cannot be woven by the agent, so the reader itself carries no mark even
   * when the string it was built over does; a parser boundary that only sees the reader resolves
   * the text this way. Any other reader (or a failure to read the field) answers {@code null}.
   *
   * @param reader the reader a parser was handed
   * @return the String it reads from, or {@code null} when it is not a StringReader
   * @since 1.1.0
   */
  public static Object textBehindReader(Object reader) {
    if (reader == null || !"java.io.StringReader".equals(reader.getClass().getName())) {
      return null;
    }
    try {
      java.lang.reflect.Field str = java.io.StringReader.class.getDeclaredField("str");
      str.setAccessible(true);
      return str.get(reader);
    } catch (Throwable unavailable) {
      return null;
    }
  }

  /**
   * A parsed document ({@code DocumentBuilder.parse}) or any object built by a parser: the parse
   * source is attacker text, and everything the parser produces from it inherits that origin.
   * The source is recorded scope-level and read back by a later {@code getTextContent()}, because
   * the DOM's child nodes are distinct objects the document's own link would not reach.
   *
   * @param result the document or parsed value
   * @param source the parse source (an {@code InputSource})
   * @since 1.1.0
   */
  public static void propagateParsed(Object result, Object source) {
    if (result == null || source == null || result == source) {
      return;
    }
    TaintBridge.setVia(result, source);
    TaintBridge.recordParseSource(source);
  }

  /**
   * {@code getTextContent()} on a DOM node: if a parse source was recorded in this scope (the
   * document was parsed from attacker input), the text read out inherits its origin. Whole-value
   * is the honest projection: the DOM tree has no character window mapping onto the input bytes.
   *
   * @param result the text content
   * @param node the node it was read from
   * @since 1.1.0
   */
  public static void propagateTextOf(Object result, Object node) {
    if (result == null) {
      return;
    }
    Object source = TaintBridge.recordedParseSource();
    if (source != null) {
      propagateSourceOf(result, source);
      return;
    }
    // No parse happened in this scope (or it was over a clean source): fall back to the node's
    // own marks so a node linked to attacker data still inherits.
    propagateSourceOf(result, node);
  }

  /**
   * A value read out of a container that was filled from attacker data (a {@code Properties}
   * table): the concrete read result inherits the container's sources whole. A {@code String}
   * gets an interval mark; any other object gets an object-level link, so a later read through it
   * still resolves.
   *
   * @param result the value read out
   * @param container the table/container it came from
   * @since 1.1.0
   */
  public static void propagateSourceOf(Object result, Object container) {
    if (result == null || container == null || result == container) {
      return;
    }
    if (result instanceof CharSequence) {
      ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
      copyWhole(out, container, ((CharSequence) result).length());
      if (!out.isEmpty()) {
        TaintBridge.setRangesBounded(result, out);
      }
      return;
    }
    TaintBridge.setVia(result, container);
  }

  /**
   * {@code Writer.write(value)}: the text was appended to the writer's carrier, so the carrier's
   * marks grow by the value's slices. The carrier is whatever {@link #propagateWriterOf} recorded
   * (a {@code StringWriter}'s body, a {@code ByteArrayOutputStream} behind an
   * {@code OutputStreamWriter}).
   *
   * @param writer the writer that received the text
   * @param value the text
   * @since 1.1.0
   */
  public static void propagateWriterWrite(Object writer, Object value) {
    if (writer == null || value == null || (value instanceof CharSequence
        && ((CharSequence) value).length() == 0)) {
      return;
    }
    ArrayList<Object> carriers = TaintBridge.linkedCarriers(writer);
    Object carrier = carriers == null || carriers.isEmpty() ? null : carriers.get(0);
    if (carrier == null) {
      // The writer is not linked to anything: it may itself be the carrier (a StringWriter).
      TaintBridge.setVia(writer, value);
      return;
    }
    propagateWrittenTo(carrier, value);
  }

  /**
   * The write half of a buffered carrier: it receives the value's marks as object-level slices so a
   * later read from it ({@code toString}, {@code toByteArray}, a deserializer) resolves them.
   *
   * @param carrier the carrier that received the text/bytes
   * @param value the value written
   * @since 1.1.0
   */
  private static void propagateWrittenTo(Object carrier, Object value) {
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyWhole(out, value, 0);
    if (out.isEmpty()) {
      TaintBridge.setVia(carrier, value);
      return;
    }
    TaintBridge.addRanges(carrier, out);
  }

  /**
   * {@code String.format} result of {@code String.format(String, Object[])}, for the varargs call
   * sites whose arguments arrive as a single array.
   *
   * @param result the formatted string
   * @param format the format string
   * @param values the values array, possibly null
   * @since 1.0.0
   */
  public static void propagateFormatArray(String result, CharSequence format, Object[] values) {
    if (result == null) {
      return;
    }
    int length = result.length();
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    if (format != null) {
      copyWhole(out, format, length);
    }
    if (values != null) {
      collectSources(out, values, length);
    }
    if (!out.isEmpty()) {
      TaintBridge.setRangesBounded(result, out);
    }
  }

  /**
   * Generic propagation for application code a plugin cannot hook precisely: every source label on
   * {@code source} is copied onto the whole of {@code target}. For a non-{@link CharSequence}
   * target the mark is object-level ({@code [0,0)}), the same shape {@link Taint#tag} uses.
   *
   * @param source the value whose labels are copied
   * @param target the value that becomes tainted
   * @since 1.0.0
   */
  public static void propagate(Object source, Object target) {
    if (source == null || target == null) {
      return;
    }
    int length = target instanceof CharSequence ? ((CharSequence) target).length() : 0;
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyWhole(out, source, length);
    TaintBridge.setRanges(target, out);
  }

  /**
   * Mark {@code value} as derived from {@code source} without copying slices: the source's source
   * labels are written onto the whole value as object-level marks. Used for namespaces the slice
   * model cannot address (a pooled string literal, a remapped array), where the honest answer is
   * "this value carries the same origin", not a character interval.
   *
   * @param value the value that became tainted
   * @param source the value whose sources it inherits
   * @since 1.0.0
   */
  public static void propagateLabels(Object value, Object source) {
    if (value == null || source == null || value == source) {
      return;
    }
    List<String> sources = TaintBridge.sources(source);
    for (int i = 0; i < sources.size(); i++) {
      TaintBridge.tag(value, sources.get(i));
    }
  }

  /**
   * Whole-result propagation for transforms whose output offsets cannot be reconstructed cheaply
   * ({@code trim}, case conversion, {@code replace}, {@code replaceAll}, {@code replaceFirst}). The
   * result is tainted if any source was, sacrificing slice precision for zero false negatives.
   *
   * @param result the new value
   * @param sources the receiver and arguments
   * @since 1.0.0
   */
  /**
   * {@code CharSequence.subSequence(begin, end)} (and the value it is wrapped into by
   * {@code String.valueOf}): a window of the receiver, so the receiver's slices move with it.
   *
   * @param result the substring
   * @param source the original text
   * @param begin first index of the window
   * @param end one past the last index
   * @since 1.0.0
   */
  public static void propagateSubsequence(
      CharSequence result, CharSequence source, int begin, int end) {
    if (result == null || source == null || begin < 0 || end < begin) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyShifted(out, source, -begin, begin, end);
    // subSequence(begin,end) is substring(begin,end) under another name: one SUBSET edge.
    TaintBridge.setRangesBounded(result, out, TaintBridge.OpKind.SUBSET, source, begin, end);
  }

  /**
   * Remembers which input a {@code java.util.regex.Matcher} was created over.
   *
   * <p>A Matcher exposes its input only through {@code input()} on Java 9+, and a woven JDK
   * class cannot depend on a newer API; the input is therefore recorded when
   * {@code Pattern.matcher(CharSequence)} runs and looked up when the matcher replaces. Keyed
   * identity, scoped to the request like any other mark.
   */
  /** How many matchers one request may remember; past this the oldest entry is dropped. */
  private static final int MAX_REMEMBERED_MATCHERS = 256;

  public static void rememberMatcherInput(Object matcher, Object input) {
    if (matcher == null || input == null) {
      return;
    }
    // A clean value has nothing to propagate, and the vast majority of matchers in a request are
    // created over clean text (validation, parsing, framework internals). Recording those was the
    // single hottest path in a request-scoped profile — IdentityHashMap.put + resize, 69 of 70
    // samples — and the entry is never read by the replace hook. Only remember an input that
    // actually carries marks.
    if (!TaintBridge.hasAnyMark(input)) {
      return;
    }
    java.util.ArrayDeque<TaintBridge.Scope> stack = TaintBridge.scopeStack();
    if (stack.isEmpty()) {
      return;
    }
    TaintBridge.Scope scope = stack.peekFirst();
    if (scope.matcherInputs.size() >= MAX_REMEMBERED_MATCHERS) {
      // Bounded: a request that compiles a matcher in a loop must not grow this without limit.
      // Dropping the oldest answer is acceptable — the replace hook then propagates nothing for
      // that matcher, which is the same behaviour as an unrecorded clean input.
      scope.matcherInputs.clear();
    }
    scope.matcherInputs.put(matcher, input);
  }

  /**
   * The input recorded for {@code matcher}, or null when it was created outside a request scope.
   *
   * @param matcher the matcher whose input is asked for
   * @return the CharSequence the matcher was created over
   */
  public static Object inputOfMatcher(Object matcher) {
    if (matcher == null) {
      return null;
    }
    java.util.ArrayDeque<TaintBridge.Scope> stack = TaintBridge.scopeStack();
    if (stack.isEmpty()) {
      return null;
    }
    return stack.peekFirst().matcherInputs.get(matcher);
  }

  public static void propagateTransform(CharSequence result, Object... sources) {
    if (result == null) {
      return;
    }
    int length = result.length();
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    if (sources != null) {
      for (Object source : sources) {
        collectSources(out, source, length);
      }
    }
    // Keep the exact slices a narrower writer already installed for this value (the builder seed
    // writer, a window copy): a whole-value mark over them would turn "clean prefix + payload"
    // into "all tainted". Only a value with no marks yet gets the coarse fallback.
    if (!out.isEmpty() && hasMarks(result)) {
      return;
    }
    // A derived transform (toUpperCase, indent, stripIndent, translateEscapes, valueOf...) yields
    // the receiver's text re-laid or re-cased, so the step's shape is KEEP and its parent is the
    // argument that actually carries the mark — not, say, a clean format literal. Without this
    // event the store saw the chain simply stop at the transform.
    //
    // The parent is only looked up when someone consumes events: the lookup walks the operand
    // container and probes the scope for each element, which is real work on every call, and with
    // no observer the event it feeds is discarded anyway (measured on the none-scope path before
    // the guard: replace 182 -> 219 ns, join 167 -> 210 ns, same bytecode).
    TaintBridge.setRangesBounded(
        result, out, TaintBridge.OpKind.KEEP, eventParent(sources), 0, length);
  }

  /**
   * The parent an event should carry for a container-shaped operand ({@code String.join}'s parts,
   * {@code String.format}'s arguments), or null when no observer is registered.
   *
   * <p>The lookup is only worth its cost where an event will be delivered. {@link
   * TaintBridge#hasPropagationObservers()} is a single volatile read, and the product's store
   * observer reads it on the same path anyway; without the guard the walk ran on every join and
   * every transform even in an unwatched process (measured: 25-36% of the call's time).
   *
   * @param value a value or a container of values to search
   * @return the first value carrying a mark, or null
   */
  private static Object eventParent(Object value) {
    return TaintBridge.hasPropagationObservers() ? firstTainted(value, 0) : null;
  }

  /**
   * The first value reachable from {@code value} that carries a mark, expanding one container
   * level at a time like {@link #collectSources} does. Null when nothing carries a mark, which is
   * the answer an event must give rather than inventing a parent.
   */
  private static Object firstTainted(Object value, int depth) {
    if (value == null) {
      return null;
    }
    if (TaintBridge.hasAnyMark(value)) {
      return value;
    }
    if (depth >= MAX_SOURCE_DEPTH) {
      return null;
    }
    if (value instanceof Object[]) {
      int expanded = 0;
      for (Object element : (Object[]) value) {
        Object hit = firstTainted(element, depth + 1);
        if (hit != null) {
          return hit;
        }
        if (++expanded > MAX_SOURCE_ELEMENTS) {
          break;
        }
      }
    } else if (value instanceof Iterable) {
      int expanded = 0;
      for (Object element : (Iterable<?>) value) {
        if (element == value) {
          break;
        }
        Object hit = firstTainted(element, depth + 1);
        if (hit != null) {
          return hit;
        }
        if (++expanded > MAX_SOURCE_ELEMENTS) {
          break;
        }
      }
    }
    return null;
  }

  /** Whether this value already carries slices of its own. */
  private static boolean hasMarks(Object value) {
    ArrayList<TaintBridge.Range> ranges = TaintBridge.lookup(value);
    return ranges != null && !ranges.isEmpty();
  }

  /**
   * Whole-result propagation for {@code String.join}, whose arguments arrive as two values (a
   * delimiter and an array or {@link Iterable} of parts).
   *
   * @param result the joined value
   * @param parts delimiter and parts, possibly nested one level
   * @since 1.0.0
   */
  public static void propagateJoin(CharSequence result, Object... parts) {
    if (result == null || parts == null) {
      return;
    }
    int length = result.length();
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    for (Object part : parts) {
      collectSources(out, part, length);
    }
    // join's offsets depend on the delimiter and the part lengths; the honest event is FORMAT,
    // which a store models as a whole-value inheritance, and it needs the argument array to find
    // the parent part that actually carries taint (the delimiter is clean text).
    TaintBridge.setRangesBounded(
        result, out, TaintBridge.OpKind.FORMAT, eventParent(parts), 0, length);
  }

  /**
   * {@code StringBuilder.delete(int, int)} and {@code deleteCharAt(int)}. {@code before} is the
   * builder length captured before the mutation; ranges after {@code end} move left by the actual
   * removed length and a range straddling the cut is split, so no stale slice survives.
   *
   * @since 1.0.0
   */
  public static void propagateDelete(CharSequence builder, int start, int end, int before) {
    if (builder == null || start < 0 || end <= start) {
      return;
    }
    int from = Math.min(start, before);
    int to = Math.min(Math.max(end, from), before);
    if (from >= to) {
      return;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyAfterEdit(out, builder, from, to, builder.length() - before);
    TaintBridge.rewriteRanges(builder, out, TaintBridge.OpKind.DELETE, builder, from, to);
  }

  /**
   * {@code StringBuilder.insert(int, String)} / {@code insert(int, CharSequence)}. {@code before}
   * is the builder length captured before the mutation.
   *
   * @since 1.0.0
   */
  public static void propagateInsert(
      CharSequence builder, int offset, CharSequence inserted, int before) {
    propagateInsertValue(builder, offset, inserted, before);
  }

  /**
   * {@code insert(int, Object)} / {@code insert(int, char[])} and their overloads: the window the
   * insert added inherits the marks of the inserted value, and the text after it shifts right.
   *
   * @param builder the mutated builder
   * @param offset where the value was inserted
   * @param inserted the inserted value, possibly not a {@link CharSequence}
   * @param before the builder length captured before the mutation
   * @since 1.0.0
   */
  public static void propagateInsertValue(
      CharSequence builder, int offset, Object inserted, int before) {
    if (builder == null || inserted == null || offset < 0) {
      return;
    }
    int at = Math.min(offset, before);
    int insertedLength = builder.length() - before;
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyAfterEdit(out, builder, at, at, insertedLength);
    if (insertedLength > 0) {
      if (inserted instanceof CharSequence) {
        copyShifted(
            out,
            inserted,
            at,
            0,
            Math.min(insertedLength, ((CharSequence) inserted).length()));
      } else {
        copyLenient(out, inserted, at, 0, insertedLength);
      }
    }
    TaintBridge.rewriteRanges(builder, out, TaintBridge.OpKind.INSERT, builder, at, insertedLength);
  }

  /**
   * {@code insert(int, char[], int, int)}: only the copied window of the array is inserted, so the
   * source offsets are mapped through {@code start} and {@code count} instead of the whole array.
   *
   * @param builder the mutated builder
   * @param offset where the array was inserted
   * @param inserted the inserted array
   * @param start first copied index of the array
   * @param count copied characters
   * @param before the builder length captured before the mutation
   * @since 1.0.0
   */
  public static void propagateInsertArray(
      CharSequence builder, int offset, char[] inserted, int start, int count, int before) {
    if (builder == null || inserted == null || offset < 0) {
      return;
    }
    int at = Math.min(offset, before);
    int insertedLength = builder.length() - before;
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyAfterEdit(out, builder, at, at, insertedLength);
    if (insertedLength > 0) {
      int from = Math.max(0, start);
      int to = Math.min(inserted.length, from + Math.max(0, count));
      copyLenient(out, inserted, at - from, from, to);
    }
    // insert(pos,len): the store's INSERT op is exactly (position, inserted length).
    TaintBridge.rewriteRanges(builder, out, TaintBridge.OpKind.INSERT, builder, at, insertedLength);
  }

  /**
   * {@code StringBuilder.replace(int, int, String)}. {@code before} is the builder length captured
   * before the mutation.
   *
   * @since 1.0.0
   */
  public static void propagateReplace(
      CharSequence builder, int start, int end, CharSequence inserted, int before) {
    if (builder == null || start < 0 || end < start) {
      return;
    }
    int from = Math.min(start, before);
    int to = Math.min(Math.max(end, from), before);
    int insertedLength = builder.length() - (before - (to - from));
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    copyAfterEdit(out, builder, from, to, insertedLength - (to - from));
    if (inserted != null && insertedLength > 0) {
      copyShifted(out, inserted, from, 0, Math.min(insertedLength, inserted.length()));
    }
    // replace(from,to,newLen): the window [from,to) became `insertedLength` characters.
    TaintBridge.rewriteRanges(builder, out, TaintBridge.OpKind.REPLACE, builder, from, to);
  }

  /**
   * {@code StringBuilder.setLength(int)}: ranges are clipped to the new length.
   *
   * @since 1.0.0
   */
  public static void propagateSetLength(CharSequence builder, int newLength) {
    if (builder == null || newLength < 0) {
      return;
    }
    ArrayList<TaintBridge.Range> ranges = TaintBridge.lookup(builder);
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    if (ranges != null) {
      for (TaintBridge.Range range : ranges) {
        int end = Math.min(range.end, newLength);
        if (range.start < end) {
          out.add(new TaintBridge.Range(range.start, end, range.source));
        }
      }
    }
    // Clipping is a SUBSET of the receiver to [0,newLength).
    TaintBridge.rewriteRanges(builder, out, TaintBridge.OpKind.SUBSET, builder, 0, newLength);
  }

  /**
   * {@code StringBuilder.reverse()}: each range is mirrored inside the unchanged length.
   *
   * @since 1.0.0
   */
  public static void propagateReverse(CharSequence builder) {
    if (builder == null) {
      return;
    }
    int length = builder.length();
    ArrayList<TaintBridge.Range> ranges = TaintBridge.lookup(builder);
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    if (ranges != null) {
      for (TaintBridge.Range range : ranges) {
        int start = Math.max(0, length - range.end);
        int end = Math.min(length, length - range.start);
        if (start < end) {
          out.add(new TaintBridge.Range(start, end, range.source));
        }
      }
    }
    // Mirroring is not a window op the store models; KEEP says "same text, mirrored offsets".
    TaintBridge.rewriteRanges(builder, out, TaintBridge.OpKind.KEEP, builder, 0, length);
  }

  /**
   * Generic sink check: emits one finding per tainted slice of every value and reports whether any
   * value carried taint. This is the entry a plugin uses for a sink the built-in advice does not
   * know about.
   *
   * @param sinkKind the sink label carried in the finding
   * @param values the values reaching the sink
   * @return true when at least one value was tainted
   * @since 1.0.0
   */
  public static boolean observeSink(String sinkKind, Object... values) {
    if (sinkKind == null || values == null) {
      return false;
    }
    // The render inside the emit is guarded separately (a toString sink would otherwise recurse);
    // this entry stays unguarded so a normal sink always reports.
    return observeSinkValues(sinkKind, values);
  }

  private static boolean observeSinkValues(String sinkKind, Object... values) {
    boolean tainted = false;
    for (Object value : values) {
      if (observeSinkValue(sinkKind, value, 0)) {
        tainted = true;
      }
    }
    return tainted;
  }

  /**
   * Answers whether any value carries taint, without emitting a finding.
   *
   * <p>This is the RASP decision when a deployment only needs the block/allow answer: the emit
   * side renders the value to text (which runs the object's {@code toString}) and walks every
   * slice for every subscriber, and a block decision needs none of that. A deployment that both
   * reports and blocks calls {@link #observeSink} instead, so the block decision and the finding
   * come from one walk.
   *
   * @param values the values about to reach the sink
   * @return true when any of them is tainted
   * @since 1.0.0
   */
  public static boolean hasTaintedSinkValue(Object... values) {
    if (values == null) {
      return false;
    }
    for (Object value : values) {
      if (containsTaint(value, 0)) {
        return true;
      }
    }
    return false;
  }

  /** Whether {@code value}, or an element of the collection shapes a sink accepts, is tainted. */
  private static boolean containsTaint(Object value, int depth) {
    if (value == null) {
      return false;
    }
    if (depth < 8 && value instanceof Object[]) {
      for (Object element : (Object[]) value) {
        if (containsTaint(element, depth + 1)) {
          return true;
        }
      }
      return false;
    }
    if (depth < 8 && value instanceof Iterable) {
      for (Object element : (Iterable<?>) value) {
        if (containsTaint(element, depth + 1)) {
          return true;
        }
      }
      return false;
    }
    if (depth < 8 && value instanceof java.util.Map) {
      for (Object element : ((java.util.Map<?, ?>) value).values()) {
        if (containsTaint(element, depth + 1)) {
          return true;
        }
      }
      return false;
    }
    return TaintBridge.isTainted(value);
  }

  /** Flattens arrays, {@link Iterable} and {@link java.util.Map} values so a collection sink works. */
  private static boolean observeSinkValue(String sinkKind, Object value, int depth) {
    if (value == null) {
      return false;
    }
    if (depth < 8 && value instanceof Object[]) {
      boolean tainted = false;
      for (Object element : (Object[]) value) {
        if (observeSinkValue(sinkKind, element, depth + 1)) {
          tainted = true;
        }
      }
      return tainted;
    }
    if (depth < 8 && value instanceof Iterable) {
      boolean tainted = false;
      for (Object element : (Iterable<?>) value) {
        if (observeSinkValue(sinkKind, element, depth + 1)) {
          tainted = true;
        }
      }
      return tainted;
    }
    if (depth < 8 && value instanceof java.util.Map) {
      boolean tainted = false;
      for (Object element : ((java.util.Map<?, ?>) value).values()) {
        if (observeSinkValue(sinkKind, element, depth + 1)) {
          tainted = true;
        }
      }
      return tainted;
    }
    // RASP needs the boolean even with no subscriber, so the taint question is always answered;
    // the emit is the part that can be skipped. With no subscriber the emit does nothing anyway,
    // and skipping it here also skips the string conversion of the value - which would run the
    // object's own toString - so a block-only deployment pays only the taint lookup.
    boolean tainted = TaintBridge.isTainted(value);
    if (tainted && TaintBridge.hasObservers()) {
      TaintBridge.emitValue(sinkKind, value);
    }
    return tainted;
  }

  public static void observeCommand(String argument) {
    TaintBridge.emit(TaintBridge.SINK_COMMAND, argument);
  }

  public static void observeCommandList(List<?> command) {
    if (command == null) {
      return;
    }
    for (Object value : command) {
      observeCommandValue(value);
    }
  }

  public static void observeCommandValue(Object value) {
    if (value instanceof String) {
      observeCommand((String) value);
    } else if (value instanceof String[]) {
      String[] array = (String[]) value;
      for (String element : array) {
        observeCommand(element);
      }
    } else if (value instanceof List) {
      observeCommandList((List<?>) value);
    }
  }

  public static void observeSql(String sql) {
    TaintBridge.emit(TaintBridge.SINK_SQL, sql);
  }

  /** Copy every distinct source label of {@code source} as a mark covering {@code [0,length)}. */
  private static void copyWhole(
      ArrayList<TaintBridge.Range> out, Object source, int length) {
    ArrayList<TaintBridge.Range> ranges = TaintBridge.lookup(source);
    if (ranges == null) {
      return;
    }
    for (TaintBridge.Range range : ranges) {
      // A source-less placeholder (the link unresolved to any label) is not attacker data.
      if (range.source == null || range.source.isEmpty() || hasSource(out, range.source)) {
        continue;
      }
      out.add(new TaintBridge.Range(0, length, range.source));
    }
  }

  /**
   * The nesting depth {@link #collectSources} expands before it stops wrapping.
   *
   * <p>The documented intent is "flat arrays and iterables", so a handful of levels covers every
   * real caller. The bound exists because an {@link Iterable} may yield itself: JDK
   * {@code Path} iterates its name elements, and a single-name path yields that very path on
   * every {@code next()}. Without a bound, {@code "prefix" + path} recursed until the stack died
   * (a {@code StackOverflowError} in the application, from a propagation helper). A depth limit
   * rather than an identity set: it costs one int on the hot path instead of an allocation.
   */
  private static final int MAX_SOURCE_DEPTH = 8;

  /** Flattens a bounded-depth array or {@link Iterable}, then copies whole marks from each leaf. */
  private static void collectSources(
      ArrayList<TaintBridge.Range> out, Object value, int length) {
    collectSources(out, value, length, 0);
  }

  private static void collectSources(
      ArrayList<TaintBridge.Range> out, Object value, int length, int depth) {
    if (value == null) {
      return;
    }
    if (value instanceof Object[] || value instanceof Iterable) {
      // A container's own registration covers the text it renders as a whole ("GET " + path,
      // String.format with a list, a join over a collection): copy it before expanding, so a
      // mark on the container survives even when its elements carry none.
      copyWhole(out, value, length);
      collectNumberSources(out, value, length, 0);
    }
    if (depth >= MAX_SOURCE_DEPTH) {
      // Deep enough to be a self-yielding iterable or a pathological nest: the container's own
      // mark was copied above, and expanding another level cannot add one.
      return;
    }
    if (value instanceof Object[]) {
      int expanded = 0;
      for (Object element : (Object[]) value) {
        collectSources(out, element, length, depth + 1);
        if (++expanded > MAX_SOURCE_ELEMENTS) {
          break;
        }
      }
    } else if (value instanceof Iterable) {
      int expanded = 0;
      for (Object element : (Iterable<?>) value) {
        // A container that yields itself (JDK Path's single-name iteration) adds nothing below
        // this level; its own mark was already copied.
        if (element == value) {
          break;
        }
        collectSources(out, element, length, depth + 1);
        if (++expanded > MAX_SOURCE_ELEMENTS) {
          break;
        }
      }
    } else {
      copyWhole(out, value, length);
      // A boxed primitive registered by value (a parsed number rendered back to text) has no
      // mark on the object itself; its registration is the origin.
      collectNumberSources(out, value, length, 0);
    }
  }

  /** Elements expanded from one iterable; a huge collection is already a known source set. */
  private static final int MAX_SOURCE_ELEMENTS = 4096;

  /**
   * Recompute builder ranges around the edit {@code [start, end)} whose replacement changes the
   * length by {@code delta}: ranges before stay, ranges after shift by {@code delta}, a straddling
   * range is split. {@code lookup} sees pre-edit coordinates because only this class rewrites them.
   */
  private static void copyAfterEdit(
      ArrayList<TaintBridge.Range> out,
      CharSequence builder,
      int start,
      int end,
      int delta) {
    ArrayList<TaintBridge.Range> ranges = TaintBridge.lookup(builder);
    if (ranges == null) {
      return;
    }
    for (TaintBridge.Range range : ranges) {
      if (range.end <= start) {
        out.add(range);
      } else if (range.start >= end) {
        addShifted(out, range.start + delta, range.end + delta, range.source);
      } else {
        int leftEnd = Math.min(range.end, start);
        if (range.start < leftEnd) {
          out.add(new TaintBridge.Range(range.start, leftEnd, range.source));
        }
        int rightStart = Math.max(range.start, end);
        if (rightStart < range.end) {
          addShifted(out, rightStart + delta, range.end + delta, range.source);
        }
      }
    }
  }

  private static void addShifted(
      ArrayList<TaintBridge.Range> out, int start, int end, String source) {
    if (start >= 0 && start < end) {
      out.add(new TaintBridge.Range(start, end, source));
    }
  }

  private static boolean hasSource(ArrayList<TaintBridge.Range> ranges, String source) {
    for (TaintBridge.Range range : ranges) {
      if (source.equals(range.source)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Copy ranges of {@code source} that overlap {@code [from, to)} into {@code out}, shifted so that
   * index {@code from} lands at {@code shift + from}.
   */
  /**
   * Like {@link #copyShifted}, but a zero-length mark on {@code source} (how {@link
   * Taint#tag(Object, String)} stores a non-{@link CharSequence} value) is read as covering the
   * whole requested window instead of being ignored.
   */
  private static void copyLenient(
      ArrayList<TaintBridge.Range> out, Object source, int shift, int from, int to) {
    ArrayList<TaintBridge.Range> ranges = TaintBridge.lookup(source);
    if (ranges == null || from >= to) {
      return;
    }
    int size = ranges.size();
    for (int i = 0; i < size; i++) {
      TaintBridge.Range range = ranges.get(i);
      int start;
      int end;
      if (range.end > range.start) {
        start = Math.max(range.start, from);
        end = Math.min(range.end, to);
      } else {
        start = from;
        end = to;
      }
      if (start < end) {
        out.add(new TaintBridge.Range(start + shift, end + shift, range.source));
      }
    }
  }

  private static void copyShifted(
      ArrayList<TaintBridge.Range> out, Object source, int shift, int from, int to) {
    ArrayList<TaintBridge.Range> ranges = TaintBridge.lookup(source);
    if (ranges == null || from >= to) {
      return;
    }
    // Copy first: source may be the builder whose list addRanges will mutate.
    int size = ranges.size();
    for (int i = 0; i < size; i++) {
      TaintBridge.Range range = ranges.get(i);
      if (range.end <= range.start && range.source != null && !range.source.isEmpty()) {
        // A whole-object slice (a value read through a link the interval cannot project, such as a
        // CharBuffer.toString() over attacker data): the whole appended window belongs to it.
        out.add(new TaintBridge.Range(from + shift, to + shift, range.source));
        continue;
      }
      int start = range.start > from ? range.start : from;
      int end = range.end < to ? range.end : to;
      if (start < end) {
        out.add(new TaintBridge.Range(start + shift, end + shift, range.source));
      }
    }
  }
}
