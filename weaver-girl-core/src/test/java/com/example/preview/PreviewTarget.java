package com.example.preview;

/**
 * A class outside the agent's own packages, so the engine's ignore rules let it be woven.
 *
 * <p>It implements {@link PreviewBase} so {@code implementing(...)} can be decided from the class
 * file header, and carries one annotated method so {@code @annotation(...)} can be decided from
 * its method table. The static method exists so a preview's per-method plan list has a shape that
 * the carry protocol cannot weave the same way as an instance method.
 */
public class PreviewTarget implements PreviewBase {

  public String name() {
    return "preview";
  }

  public long work(long seed) {
    return seed * 31 + 7;
  }

  public void other() {}

  @PreviewMarked
  public String marked() {
    return "marked";
  }

  public static String helper() {
    return "helper";
  }
}
