package appfixture;

/** Records numeric constants a woven method loads. */
public final class NumericConstantHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void constant(String method, int opcode, Object value) {
    events.append(method).append(':').append(opcode).append('=').append(value).append(',');
  }

  private NumericConstantHooks() {}
}
