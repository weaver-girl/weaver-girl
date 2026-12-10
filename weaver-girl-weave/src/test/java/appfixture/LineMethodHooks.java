package appfixture;

/** The {@code (String,int)} line hook, which also records the method each line belongs to. */
public final class LineMethodHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void line(String method, int line) {
    events.append(method).append(':').append(line).append(',');
  }

  private LineMethodHooks() {}
}
