package appfixture;

/** Records call-site return values. */
public final class CallReturnHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void returned(String owner, String name, String descriptor, Object value) {
    events.append(owner.replace('/', '.')).append('.').append(name).append("->").append(value)
        .append(';');
  }

  private CallReturnHooks() {}
}
