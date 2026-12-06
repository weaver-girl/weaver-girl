package appfixture;

/** The hooks a call rewrite emits, in both the thin and the full style. */
public final class CallHooks {
  public static final StringBuilder events = new StringBuilder();

  // --- THIN style -------------------------------------------------------------------------------

  public static void before(String owner, String descriptor) {
    events.append("B(").append(owner.replace('/', '.')).append(descriptor).append(")");
  }

  public static void after() {
    events.append("A");
  }

  public static void thrown(Throwable t) {
    events.append("T(").append(t.getClass().getSimpleName()).append(")");
  }

  // --- FULL style -------------------------------------------------------------------------------

  public static void beforeFull(String owner, String name, String descriptor) {
    events
        .append("B(")
        .append(owner.replace('/', '.'))
        .append('#')
        .append(name)
        .append(descriptor)
        .append(")");
  }

  public static void afterFull(String owner, String name, String descriptor, long nanos) {
    events.append("A(").append(name).append(",").append(nanos >= 0 ? "y" : "n").append(")");
  }

  public static void thrownFull(String owner, String name, String descriptor, Throwable t) {
    events.append("T(").append(name).append(",").append(t.getClass().getSimpleName()).append(")");
  }

  private CallHooks() {}
}
