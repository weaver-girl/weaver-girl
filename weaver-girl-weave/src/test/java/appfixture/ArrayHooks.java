package appfixture;

/** Records array-access events. */
public final class ArrayHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void load(Object array, int index, Object value) {
    events.append("L").append(index).append('=').append(value).append(',');
  }

  public static void store(Object array, int index, Object value) {
    events.append("S").append(index).append('=').append(value).append(',');
  }

  public static void length(Object array, int length) {
    events.append("N").append(length).append(',');
  }

  private ArrayHooks() {}
}
