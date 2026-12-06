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

  private FieldHooks() {}
}
