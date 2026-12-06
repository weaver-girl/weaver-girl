package appfixture;

/** Records instanceof and checkcast observations. */
public final class TypeCheckHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void instanceOf(Object value, int result, String type) {
    events
        .append("I")
        .append(result)
        .append(':')
        .append(type.replace('/', '.'))
        .append(':')
        .append(value)
        .append(',');
  }

  public static void cast(Object value, String type) {
    events
        .append("C:")
        .append(type.replace('/', '.'))
        .append(':')
        .append(value)
        .append(',');
  }

  private TypeCheckHooks() {}
}
