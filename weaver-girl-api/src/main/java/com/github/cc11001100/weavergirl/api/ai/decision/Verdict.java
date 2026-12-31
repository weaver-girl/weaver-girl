package com.github.cc11001100.weavergirl.api.ai.decision;

/**
 * What a judgement concluded — the three-way verdict every AI decision shares.
 *
 * <p>The vocabulary is deliberately small and ordered by sedateness, so a deterministic engine and
 * a language model can be compared on the same scale and a caller can make one threshold decision
 * without knowing which engine answered.
 *
 * @since 1.2.0
 */
public enum Verdict {
  /** A real, actionable item — report it or act on it. */
  CONFIRMED,
  /** Plausible but unproven — report with lower confidence, keep for review. */
  SUSPICIOUS,
  /** The input does not lead to the dangerous or interesting outcome — suppress and record why. */
  FALSE_POSITIVE
}
