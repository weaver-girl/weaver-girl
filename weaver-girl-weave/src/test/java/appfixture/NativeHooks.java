package appfixture;

/** The hooks a woven native method calls. */
public final class NativeHooks {
  public static final StringBuilder events = new StringBuilder();

  public static Object enter(
      String owner, String name, String descriptor, Object target, Object[] args) {
    events.append("E:");
    return null;
  }

  public static void exit(Object carried) {
    events.append("X:");
  }

  public static void thrown(Object carried, Throwable thrown) {
    events.append("T:");
  }

  private NativeHooks() {}
}
