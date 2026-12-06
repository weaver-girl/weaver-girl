package appfixture;

/** Records allocation events. */
public final class AllocationHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void allocated(Object object, String type, int length) {
    events.append(type.replace('/', '.')).append(':').append(length).append(',');
  }

  private AllocationHooks() {}
}
