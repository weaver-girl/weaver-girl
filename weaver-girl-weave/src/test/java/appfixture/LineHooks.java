package appfixture;

/** The hook a line rewrite emits; records the line numbers it was told about. */
public final class LineHooks {
  public static final StringBuilder lines = new StringBuilder();

  public static void line(int line) {
    lines.append(line).append(',');
  }

  private LineHooks() {}
}
