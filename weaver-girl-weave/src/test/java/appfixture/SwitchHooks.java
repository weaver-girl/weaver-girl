package appfixture;

/** Records switch dispatch keys and the arm that ran. */
public final class SwitchHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void chosen(String method, int site, int key) {
    events.append(method).append('#').append(site).append('=').append(key).append(',');
  }

  public static void arm(String method, int site, int index) {
    events.append(method).append('#').append(site).append("->").append(index).append(',');
  }

  private SwitchHooks() {}
}
