package appfixture;

/** Records numeric conversions: the source value and the converted value. */
public final class ConversionHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void converted(String className, String method, int opcode, Object source, Object converted) {
    events.append(method).append(':').append(opcode).append(':')
        .append(source).append("->").append(converted).append(',');
  }

  private ConversionHooks() {}
}
