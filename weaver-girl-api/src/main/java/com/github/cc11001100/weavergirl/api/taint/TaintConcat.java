package com.github.cc11001100.weavergirl.api.taint;

import java.util.ArrayList;
import java.util.List;

/**
 * Runtime half of the {@code invokedynamic} concatenation hook. Java 9+ compiles {@code a + b} to
 * {@code StringConcatFactory.makeConcatWithConstants} instead of a {@code StringBuilder}, so the
 * string advice never sees it. The agent rewrites each such call site to pass the runtime values and
 * a template to this class after the concat has produced its result.
 *
 * <p>The template is the concat recipe with {@code \u0002} constants resolved at transform time and
 * one {@code \u0001} placeholder for every dynamic argument, so argument positions in the result can
 * be reconstructed without touching the call site again.
 *
 * <p>Bootstrap-safe: only JDK types and {@link TaintBridge}, so the same class can be appended to
 * the bootstrap loader and resolved from every application class.
 *
 * @since 1.0.0
 */
public final class TaintConcat {

  private TaintConcat() {}

  /**
   * Copies taint from the concat arguments onto the result. Returns the same result so the rewritten
   * call site stays a drop-in replacement.
   *
   * @param result the string the concat produced
   * @param template recipe text with {@code \u0001} placeholders, constants already inlined
   * @param args the dynamic arguments in descriptor order
   * @return {@code result}, unchanged
   */
  public static String propagate(String result, String template, Object[] args) {
    if (result == null || template == null || args == null || !TaintBridge.hasScope()) {
      return result;
    }
    ArrayList<TaintBridge.Range> out = new ArrayList<TaintBridge.Range>();
    int position = 0;
    int argIndex = 0;
    boolean aligned = true;
    for (int i = 0; i < template.length(); i++) {
      char current = template.charAt(i);
      if (current != '\u0001') {
        position++;
        continue;
      }
      if (argIndex >= args.length) {
        aligned = false;
        break;
      }
      Object value = args[argIndex++];
      String text = String.valueOf(value);
      copyValue(out, value, text, position);
      position += text.length();
    }
    if (!aligned) {
      // A malformed recipe must not silently drop the flow. Fall back to a whole-result mark.
      ArrayList<TaintBridge.Range> fallback = new ArrayList<TaintBridge.Range>();
      wholeResult(fallback, args, result.length());
      out = fallback;
    }
    if (!out.isEmpty()) {
      TaintBridge.setRanges(result, out);
    }
    return result;
  }

  /**
   * Call-site half of the {@code String.intern()} hook (the method is native, so no advice can run
   * inside it). The rewritten call site duplicates the receiver, runs {@code intern} on one copy,
   * and passes both here; the canonical instance's origin is recorded for the current request and
   * the canonical instance is returned unchanged. {@code ldc} of an interned constant is a pool
   * reference and carries no call site, so it is untouched.
   *
   * @param source the receiver of {@code intern()}
   * @param result the canonical instance the call returned
   * @return {@code result}
   * @since 1.0.0
   */
  public static String propagateInternResult(String source, String result) {
    try {
      TaintPropagation.propagateInternResult(source, result);
    } catch (Throwable ignored) {
      // The rewrite must never change the call's result.
    }
    return result;
  }

  /**
   * A {@code String::intern} method reference: the SAM receives the receiver, interns it, and the
   * result's origin is recorded for this request. This shape matches the functional interface
   * exactly, so pointing a lambda call site's implementation handle here needs no adaptation.
   *
   * @param source the string to intern
   * @return the canonical instance
   * @since 1.0.0
   */
  public static String internWithTaint(String source) {
    String result = source == null ? null : source.intern();
    try {
      TaintPropagation.propagateInternResult(source, result);
    } catch (Throwable ignored) {
      // The rewrite must never change the call's result.
    }
    return result;
  }

  private static void copyValue(
      ArrayList<TaintBridge.Range> out, Object value, String text, int offset) {
    int length = text.length();
    boolean any = false;
    List<TaintBridge.Range> ranges = TaintBridge.lookup(value);
    if (ranges != null) {
      for (TaintBridge.Range range : ranges) {
        int start = range.start;
        int end = range.end;
        if (start >= end) {
          // A non-CharSequence was tagged as a whole object: its textual form is the whole slice.
          start = 0;
          end = length;
        }
        start = Math.max(0, Math.min(start, length));
        end = Math.max(0, Math.min(end, length));
        if (start < end) {
          out.add(new TaintBridge.Range(offset + start, offset + end, range.source));
          any = true;
        }
      }
    }
    if (any || value == null) {
      return;
    }
    // A bootstrapped concat of a primitive renders a boxed number: a parsed request number or
    // one derived from request data. It carries no object identity, so the lookup above misses
    // it; the number registries are the only origin left, and the rendered window is the whole
    // slice of this argument.
    List<TaintBridge.Range> numeric = TaintPropagation.numberRanges(value);
    if (numeric == null || numeric.isEmpty()) {
      numeric = TaintPropagation.derivedRanges(value);
    }
    if (numeric == null || numeric.isEmpty()) {
      numeric = TaintPropagation.derivedRangesDecimal(value);
    }
    if (numeric == null) {
      return;
    }
    for (TaintBridge.Range range : numeric) {
      if (range.source != null) {
        out.add(new TaintBridge.Range(offset, offset + length, range.source));
      }
    }
  }

  private static void wholeResult(
      ArrayList<TaintBridge.Range> out, Object[] args, int resultLength) {
    if (resultLength <= 0) {
      return;
    }
    for (Object value : args) {
      List<TaintBridge.Range> ranges = TaintBridge.lookup(value);
      if (ranges == null) {
        // A primitive concat argument has no identity; its registries supply the fallback.
        ranges = TaintPropagation.numberRanges(value);
        if (ranges == null || ranges.isEmpty()) {
          ranges = TaintPropagation.derivedRanges(value);
        }
        if (ranges == null || ranges.isEmpty()) {
          ranges = TaintPropagation.derivedRangesDecimal(value);
        }
      }
      if (ranges == null) {
        continue;
      }
      for (TaintBridge.Range range : ranges) {
        String source = range.source;
        if (source == null || containsSource(out, source)) {
          continue;
        }
        out.add(new TaintBridge.Range(0, resultLength, source));
      }
    }
  }

  private static boolean containsSource(List<TaintBridge.Range> ranges, String source) {
    for (TaintBridge.Range range : ranges) {
      if (source.equals(range.source)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Runtime half of the {@code System.arraycopy} call-site rewrite: a {@code char[]}/{@code byte[]}
   * copied into a fresh array keeps the source window's slices, rebased onto the destination.
   *
   * <p>Called from rewritten application bytecode, so it is bootstrap-safe and never throws.
   * Destinations that are not a {@code char[]}/{@code byte[]} (an {@code Object[]} of arbitrary
   * beans) are left unmarked: an element's own identity is what a later read resolves, not the
   * array's slices.
   *
   * @param dest the array the copy wrote into
   * @param source the array the bytes/chars came from
   * @param from first copied index of the source
   * @param to one past the last copied source index
   * @since 1.1.0
   */
  public static void propagateArrayCopyCall(Object dest, Object source, int from, int to) {
    try {
      TaintPropagation.propagateArrayCopy(dest, source, from, to);
    } catch (Throwable ignored) {
      // a rewritten call site must never change what the application observed
    }
  }
}
