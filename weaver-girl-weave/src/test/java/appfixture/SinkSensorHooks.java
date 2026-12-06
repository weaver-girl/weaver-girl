package appfixture;

/** Captures the sink checks the weaver emits (through {@code Taint.sink}). */
public final class SinkSensorHooks {
  public static final StringBuilder events = new StringBuilder();

  /**
   * Registered as a {@code TaintBridge.SinkObserver}? No: the weaver calls {@code Taint.sink}, and
   * {@code Taint} in turn calls {@code TaintPropagation.observeSink}. This class is unused as a
   * hook holder; the test reads the bridge's own sink history instead.
   */
  private SinkSensorHooks() {}

  /** Records one observed sink for a direct test of the weaver's emitted call shape. */
  public static void observed(String sinkKind, Object value) {
    events.append(sinkKind).append(':').append(value).append(',');
  }
}
