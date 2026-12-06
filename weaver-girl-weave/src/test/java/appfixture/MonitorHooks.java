package appfixture;

/** Records monitor events, and calls another method under the lock to prove no deadlock. */
public final class MonitorHooks {
  public static final StringBuilder events = new StringBuilder();
  /** Set from inside the hook to prove a hook runs with the monitor released (no deadlock). */
  public static volatile boolean hookCanCallLockingMethod;

  public static void beforeEnter(Object monitor) {
    events.append("E");
  }

  public static void afterExit() {
    events.append("X");
  }

  private MonitorHooks() {}
}
