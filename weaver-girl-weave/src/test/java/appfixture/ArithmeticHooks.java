package appfixture;

/** Records arithmetic results. */
public final class ArithmeticHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void result(String className, String method, int opcode, Object value) {
    events.append(method).append(':').append(opcode).append('=').append(value).append(',');
  }

  private ArithmeticHooks() {}
}
