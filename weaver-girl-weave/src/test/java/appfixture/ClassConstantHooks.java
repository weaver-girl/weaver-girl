package appfixture;

/** Records class constants loaded by a method. */
public final class ClassConstantHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void constant(String method, String typeDescriptor) {
    events.append(method).append(':').append(typeDescriptor).append(',');
  }

  private ClassConstantHooks() {}
}
