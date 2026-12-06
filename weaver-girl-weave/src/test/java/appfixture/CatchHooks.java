package appfixture;

/** Records caught-exception events. */
public final class CatchHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void caught(Object thrown, String declaredType) {
    events
        .append(declaredType.replace('/', '.'))
        .append(':')
        .append(thrown.getClass().getName())
        .append(',');
  }

  private CatchHooks() {}
}
