package appfixture;

/** Records invokedynamic sites. */
public final class IndyHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void site(String bootstrapOwner, String bootstrapName, String name, String desc) {
    events.append(bootstrapOwner.replace('/', '.')).append('#').append(bootstrapName).append(';');
  }

  private IndyHooks() {}
}
