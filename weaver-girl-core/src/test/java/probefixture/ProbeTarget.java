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

  // --- the 1.1.0 families: line, loop, type check, constants, call sites ---

  public int loops(int times) {
    int total = 0;
    for (int i = 0; i < times; i++) {
      total += i;
    }
    return total;
  }

  public boolean isText(Object value) {
    return value instanceof String;
  }

  public String castToText(Object value) {
    return (String) value;
  }

  public Class<?> classLiteral() {
    return String.class;
  }

  public int numericLiteral() {
    return 42;
  }

  public int callWithArguments(String value) {
    return value.length();
  }

  /** Two different callees in one body, so a callee narrowing can be told apart. */
  public int parseThenLength(String value) {
    int parsed = Integer.parseInt(value);
    return parsed + value.length();
  }

  public String callWithReturn(String value) {
    return String.valueOf(value);
  }

  /** A call whose throw escapes the method: there is no caller try/catch around it. */
  public int callThatThrows(String value) {
    return Integer.parseInt(value);
  }

  /** A call whose throw the method handles itself: no throw report is expected. */
  public int callThatThrowsButIsCaught(String value) {
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException expected) {
      return -1;
    }
  }

  /** A field read and write directly inside a body, so field access is observable. */
  public int fieldValue;

  public int readField() {
    return fieldValue;
  }

  public void writeField(int next) {
    fieldValue = next;
  }
}
