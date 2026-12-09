package appfixture;

/** A target that calls JDK methods which can never be woven, so call-site capture is the only way. */
public class CallArgsHost {
  public int parse(String value) {
    return Integer.parseInt(value);
  }

  public int length(String value) {
    return value.length();
  }

  public long max(long a, long b) {
    return Math.max(a, b);
  }

  public long untouched(String value) {
    return value.length();
  }

  /** A constructor call whose argument is the only place the value is visible. */
  public Object construct(String value) {
    return new StringBuilder(value);
  }

  /** A call with every primitive type as an argument, so every box branch runs. */
  public String primitives(int i, long l, float f, double d, boolean z, byte b, char c,
      short s) {
    return String.valueOf(i) + l + f + d + z + b + c + s;
  }

  /** A lambda creation site: its dynamic argument is the captured value. */
  public java.util.function.Supplier<String> lambdaSite(String value) {
    return () -> value;
  }
}
