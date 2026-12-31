package com.example.preview;

/** A subclass, so a preview decides {@code subclassOf(PreviewTarget)} from the header alone. */
public class PreviewChild extends PreviewTarget {
  public long childWork(long seed) {
    return seed + 1;
  }
}
