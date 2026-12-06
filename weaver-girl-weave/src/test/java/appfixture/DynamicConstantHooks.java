package appfixture;

/** Records method-handle and dynamic constants loaded by a method. */
public final class DynamicConstantHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void onHandle(
      String method, String owner, String name, String descriptor, int tag) {
    events
        .append(method)
        .append(':')
        .append(owner)
        .append('.')
        .append(name)
        .append(descriptor)
        .append('#')
        .append(tag)
        .append(',');
  }

  public static void onCondy(
      String method,
      String name,
      String descriptor,
      String bootstrapOwner,
      String bootstrapName,
      int argumentCount) {
    events
        .append(method)
        .append(':')
        .append(name)
        .append(':')
        .append(descriptor)
        .append(':')
        .append(bootstrapOwner)
        .append('.')
        .append(bootstrapName)
        .append('/')
        .append(argumentCount)
        .append(',');
  }

  private DynamicConstantHooks() {}
}
