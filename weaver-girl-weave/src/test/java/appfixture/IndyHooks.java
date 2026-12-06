package appfixture;

/** Records invokedynamic sites. */
public final class IndyHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void site(String bootstrapOwner, String bootstrapName, String name, String desc) {
    events.append(bootstrapOwner.replace('/', '.')).append('#').append(bootstrapName).append(';');
  }

  public static void argument(
      String site, int index, String kind, String owner, String name, String desc) {
    events.append(site).append('[').append(index).append("]=").append(kind).append(':');
    if (!owner.isEmpty()) {
      events.append(owner).append('.');
    }
    events.append(name).append(desc).append(';');
  }

  private IndyHooks() {}
}
