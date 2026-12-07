package probefixture;

/**
 * A plain application class with one method per instruction family a probe can observe.
 *
 * <p>Outside the agent's own package on purpose: the engine never rewrites
 * {@code com.github.cc11001100.weavergirl.*}.
 */
public class ProbeTarget {
  public int add(int a, int b) {
    return a + b;
  }

  public int narrow(double value) {
    return (int) value;
  }

  public String classify(int value) {
    if (value > 5) {
      return "big";
    }
    return "small";
  }

  public int[] createArray(int size) {
    return new int[size];
  }

  public long readArray(long[] values, int index) {
    return values[index];
  }

  public int locked(int value) {
    // A synchronized *block* has monitorenter/monitorexit bytecode; a synchronized *method* only
    // carries the ACC_SYNCHRONIZED flag, which MonitorWeaver's block path does not see.
    Object lock = this;
    synchronized (lock) {
      return value + 1;
    }
  }

  public String literal() {
    return "probe-literal";
  }

  public int withLocal(int value) {
    int copy = value;
    return copy;
  }

  public void catchIt() {
    try {
      throw new IllegalStateException("boom");
    } catch (IllegalStateException expected) {
      // caught inside the method: only CatchWeaver sees this
    }
  }

  public void throwIt() {
    throw new IllegalStateException("thrown");
  }

  public java.util.function.Supplier<String> lambda(String value) {
    return () -> value;
  }

  public String sinkArg(String value) {
    return "seen:" + value.length();
  }

  public String passThrough(String value) {
    return value;
  }

  public String callJdk(String value) {
    return String.valueOf(value);
  }

  public String raspSink(String value) {
    return "ran:" + value.length();
  }
}
