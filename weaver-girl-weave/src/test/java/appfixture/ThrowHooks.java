package appfixture;

/** Records the throw events the throw weave emits. */
public final class ThrowHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void thrown(Throwable t, int line) {
    events.append(t.getClass().getSimpleName()).append('@').append(line).append(';');
  }

  private ThrowHooks() {}
}
