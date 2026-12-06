package appfixture;

/** A target with both a synchronized method and a synchronized block, so both shapes are tested. */
public class MonitorHost {
  public synchronized int synchronizedMethod(int value) {
    return value + 1;
  }

  public static synchronized int staticSynchronizedMethod(int value) {
    return value * 2;
  }

  public int block(int value) {
    synchronized (this) {
      return value - 1;
    }
  }

  public int insideHookWouldDeadlock(int value) {
    synchronized (this) {
      return value;
    }
  }
}
