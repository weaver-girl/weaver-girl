package appfixture;

/** Hooks for the field-access test: record every access and optionally replace the value. */
public final class FieldHooks {
  public static final StringBuilder events = new StringBuilder();
  public static boolean doubleOnWrite;

  public static Object readHook(
      Object target, String owner, String fieldName, String descriptor) {
    events.append("r:").append(owner).append('.').append(fieldName).append(';');
    return 1;
  }

  public static Object writeHook(
      Object target, Object value, String owner, String fieldName, String descriptor) {
    events.append("w:").append(owner).append('.').append(fieldName).append(';');
    int stored = (Integer) value;
    if (doubleOnWrite) {
      stored *= 2;
    }
    return stored;
  }

  /**
   * The read-only observer the FIELD_ACCESS probe family lands on. Records the opcode and the
   * value, and answers nothing — an observation can never change what a field receives.
   */
  public static void observe(
      Object target,
      String owner,
      String fieldName,
      String descriptor,
      int opcode,
      Object value) {
    events
        .append("o:")
        .append(opcode)
        .append(':')
        .append(owner)
        .append('.')
        .append(fieldName)
        .append('=')
        .append(value)
        .append(';');
  }

  private FieldHooks() {}
}
