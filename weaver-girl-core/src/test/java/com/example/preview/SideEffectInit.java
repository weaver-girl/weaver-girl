package com.example.preview;

/**
 * A class whose initializer must never run during a preview.
 *
 * <p>Its answer does not matter; what matters is that a preview of it leaves this error pending.
 * A test then loads it and must see {@link ExceptionInInitializerError} — the positive proof that
 * the preview read the class file instead of defining the class.
 */
public class SideEffectInit {
  static {
    if (true) {
      throw new IllegalStateException("SideEffectInit was initialized");
    }
  }

  public long work(long seed) {
    return seed;
  }
}
