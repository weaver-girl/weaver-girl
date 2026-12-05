package appfixture;

/** Hooks for the field-access test: record every access and optionally replace the value. */
public final class FieldHooks {
  public static final StringBuilder events = new StringBuilder();
  public static boolean doubleOnWrite;

  public static Object readHook(Object target) {
    events.append("r");
    return 1;
  }

  public static Object writeHook(Object target, Object value) {
    events.append("w");
    int stored = (Integer) value;
    if (doubleOnWrite) {
      stored *= 2;
    }
    return stored;
  }

  private FieldHooks() {}
}
