package appfixture;

/** Records loop back-edges. */
public final class LoopHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void loop(String method, int site) {
    events.append(method).append('#').append(site).append(',');
  }

  private LoopHooks() {}
}
