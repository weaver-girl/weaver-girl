package appfixture;

/** Records call-site argument reports. */
public final class CallArgsHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void call(String owner, String name, String descriptor, Object[] args) {
    events.append(owner.replace('/', '.')).append('.').append(name).append('(');
    for (int i = 0; i < args.length; i++) {
      events.append(args[i]).append(',');
    }
    events.append(");");
  }

  private CallArgsHooks() {}
}
