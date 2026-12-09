package appfixture;

/** Methods that call JDK methods which can never be woven, so only the caller sees the arguments. */
public class CallSiteHost {
  public String callJdk(String value) {
    return String.valueOf(value);
  }

  public String callTwoArgs(String value, String ignored) {
    // Two parameters so only the planned position (0) is handed to the sink.
    return String.valueOf(value) + ignored.length();
  }

  public int callInstance(String value) {
    return value.length();
  }

  public int callOther(String value) {
    return value.length() + 1;
  }

  /** Calls a JDK method whose result is attacker-visible: it is what a sink check must see. */
  public long callAndUseKey(long key) {
    return Math.abs(key);
  }

  /** Calls a JDK method and uses its result: a refused call must deliver the zero value. */
  public int callParseAndUse(String value) {
    return Integer.parseInt(value);
  }

  /** Calls a boxed-primitive factory per type, so every box/load/store branch is exercised. */
  public String callBoxed(int i, long l, float f, double d, boolean z, byte b, char c, short s) {
    return String.valueOf(i) + l + f + d + z + b + c + s;
  }

  /** Each return type's zero path: a refused call must leave a value of the right shape. */
  public long callZeroLong(long key) {
    return Math.abs(key);
  }

  public double callZeroDouble(double v) {
    return Math.sqrt(v);
  }

  public boolean callZeroBoolean(String v) {
    return Boolean.parseBoolean(v);
  }

  /** Refused calls of each return type: a String argument taints the call, and the zero value
   * delivered for a long / double / float / boolean return must be the type's default. */
  public long callZeroLongOfString(String v) {
    return Long.parseLong(v);
  }

  public double callZeroDoubleOfString(String v) {
    return Double.parseDouble(v);
  }

  public float callZeroFloatOfString(String v) {
    return Float.parseFloat(v);
  }

  public boolean callZeroBooleanOfString(String v) {
    return Boolean.parseBoolean(v);
  }

  public Object callZeroObjectOfString(String v) {
    return new StringBuilder(v);
  }

  public void callVoid(int[] values) {
    // A genuinely void JDK call whose site carries a return-value plan: the weaver must skip the
    // check (there is nothing on the stack to park). The array is the argument so a taint on it is
    // what the sink sees.
    java.util.Arrays.sort(values);
  }
}
