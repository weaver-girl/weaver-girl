package appfixture;

/** Records reads and writes of numeric local slots. */
public final class LocalHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void local(String method, int slot, int opcode, Object value) {
    events
        .append(method)
        .append('#')
        .append(slot)
        .append(':')
        .append(opcode)
        .append('=')
        .append(value)
        .append(',');
  }

  private LocalHooks() {}
}
