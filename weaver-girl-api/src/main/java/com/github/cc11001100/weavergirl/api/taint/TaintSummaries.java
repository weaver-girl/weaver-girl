package com.github.cc11001100.weavergirl.api.taint;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Compiles the current request's taint labels into a small text digest, and restores it on the
 * receiving side.
 *
 * <p>A taint scope is per-process. When a request crosses a process boundary — an HTTP call to
 * another service, a message published to a queue — the receiving process sees clean {@code
 * String}s. The only way to carry the flow is to put a <em>summary</em> of the request's sources on
 * the wire and restore it on arrival.
 *
 * <p>A summary is a summary, not a per-value map: the receiver cannot know which of its inputs
 * corresponds to which upstream source, so it applies every label to every inbound value it chose
 * to mark. That is deliberate over-approximation — it may over-report, but it cannot lose a flow.
 * This is the same trade-off every cross-service IAST makes.
 *
 * <p>Wire format: URL-encoded labels joined by {@code ';'}. Labels are the same strings {@code
 * Taint.tag} records ({@code http.parameter:q}, {@code http.cookie:sid}, …); a label containing
 * {@code ';'} is percent-encoded, so a split on the separator is unambiguous.
 *
 * <p>Usage:
 *
 * <pre>
 * // producer: put the digest in the outgoing request header
 * String digest = TaintSummaries.captureCurrentScope();
 *
 * // consumer: on arrival, restore it onto the values it marks
 * TaintSummaries.restore(digest, inboundValue);
 * </pre>
 *
 * <p>Only the current thread's open scopes contribute. {@code captureCurrentScope()} outside any
 * scope answers an empty string, and {@code restore} of an empty or unparseable digest marks
 * nothing — a malformed header can never invent a finding.
 *
 * @since 1.0.0
 */
public final class TaintSummaries {

  /** The separator between labels in a digest. */
  public static final char SEPARATOR = ';';

  /**
   * How many distinct labels a digest may carry.
   *
   * <p>A digest travels in a request header, and servers reject oversized headers (Tomcat defaults
   * to 8 KiB). A request that tagged hundreds of parameters would otherwise produce a header the
   * next hop drops, losing the entire flow instead of part of it. Over this cap the extra labels
   * are dropped, keeping the first {@link #MAX_LABELS} — the same "keep a bounded shadow" choice
   * the in-process store makes, and the flow is over-approximated, never lost.
   */
  public static final int MAX_LABELS = 32;

  private TaintSummaries() {}

  /**
   * Captures every source label marked on this thread's open scopes.
   *
   * <p>The result is deduplicated in first-seen order, so two requests with the same sources produce
   * the same digest and a receiver's restore is idempotent.
   *
   * @return the digest, or an empty string when nothing is marked
   */
  public static String captureCurrentScope() {
    Set<String> labels = new LinkedHashSet<>();
    TaintBridge.collectCurrentScopeLabels(labels);
    return encode(labels);
  }

  /**
   * Captures the labels already present on {@code value}.
   *
   * <p>Narrower than {@link #captureCurrentScope()}: a caller that forwarded only one value (a token,
   * a job's payload) carries the summary of that value's own flow, not of the whole request.
   *
   * @param value the value being forwarded
   * @return the digest, or an empty string when the value is untainted
   */
  public static String captureOf(Object value) {
    if (value == null) {
      return "";
    }
    List<String> labels = TaintBridge.sources(value);
    if (labels.isEmpty()) {
      return "";
    }
    return encode(new LinkedHashSet<>(labels));
  }

  /**
   * Marks {@code target} with every label the digest names.
   *
   * <p>Restoring onto an already-marked value adds only the labels it did not carry, so a digest
   * applied twice does not duplicate ranges.
   *
   * @param digest the digest from {@link #captureCurrentScope()} or {@link #captureOf}, or null
   * @param target the value received from the upstream process
   * @return the number of labels applied
   */
  public static int restore(String digest, Object target) {
    if (digest == null || digest.isEmpty() || target == null) {
      return 0;
    }
    int applied = 0;
    for (String label : decode(digest)) {
      if (TaintBridge.hasSource(target, label)) {
        continue;
      }
      Taint.tag(target, label);
      applied++;
    }
    return applied;
  }

  /**
   * Parses a digest without touching any value.
   *
   * @param digest the digest, or null
   * @return the labels, never null
   */
  public static List<String> decode(String digest) {
    List<String> labels = new java.util.ArrayList<>();
    if (digest == null || digest.isEmpty()) {
      return labels;
    }
    int start = 0;
    for (int i = 0; i <= digest.length(); i++) {
      boolean end = i == digest.length();
      if (end || digest.charAt(i) == SEPARATOR) {
        if (i > start) {
          String label = percentDecode(digest.substring(start, i).trim());
          // A blank or whitespace-only segment is a malformed header, not a source label: a
          // receiver must never turn header noise into a finding.
          if (!label.isEmpty()) {
            labels.add(label);
          }
        }
        start = i + 1;
      }
    }
    return labels;
  }

  private static String encode(Set<String> labels) {
    StringBuilder digest = new StringBuilder(Math.min(labels.size(), MAX_LABELS) * 24);
    boolean first = true;
    int written = 0;
    for (String label : labels) {
      if (written >= MAX_LABELS) {
        break;
      }
      if (!first) {
        digest.append(SEPARATOR);
      }
      first = false;
      written++;
      digest.append(percentEncode(label));
    }
    return digest.toString();
  }

  /** Percent-encodes only the characters that would break the digest (the separator and '%'). */
  private static String percentEncode(String label) {
    StringBuilder encoded = new StringBuilder(label.length());
    for (int i = 0; i < label.length(); i++) {
      char c = label.charAt(i);
      if (c == SEPARATOR || c == '%') {
        encoded.append('%').append(hex(c));
      } else {
        encoded.append(c);
      }
    }
    return encoded.toString();
  }

  /** Decodes the subset {@link #percentEncode} produces; an incomplete escape is left as-is. */
  private static String percentDecode(String label) {
    if (label.indexOf('%') < 0) {
      return label;
    }
    StringBuilder decoded = new StringBuilder(label.length());
    for (int i = 0; i < label.length(); i++) {
      char c = label.charAt(i);
      if (c == '%' && i + 2 < label.length()) {
        int value = hexValue(label.charAt(i + 1), label.charAt(i + 2));
        if (value >= 0) {
          decoded.append((char) value);
          i += 2;
          continue;
        }
      }
      decoded.append(c);
    }
    return decoded.toString();
  }

  private static String hex(char c) {
    int value = c;
    return String.valueOf(new char[] {hexDigit((value >> 4) & 0xF), hexDigit(value & 0xF)});
  }

  private static char hexDigit(int value) {
    return (char) (value < 10 ? '0' + value : 'A' + (value - 10));
  }

  private static int hexValue(char high, char low) {
    int h = digit(high);
    int l = digit(low);
    if (h < 0 || l < 0) {
      return -1;
    }
    return (h << 4) | l;
  }

  private static int digit(char c) {
    if (c >= '0' && c <= '9') {
      return c - '0';
    }
    if (c >= 'A' && c <= 'F') {
      return c - 'A' + 10;
    }
    if (c >= 'a' && c <= 'f') {
      return c - 'a' + 10;
    }
    return -1;
  }
}
