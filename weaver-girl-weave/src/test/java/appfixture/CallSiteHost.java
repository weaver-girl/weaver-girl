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

  public void callVoid(int[] values) {
    // A genuinely void JDK call whose site carries a return-value plan: the weaver must skip the
    // check (there is nothing on the stack to park). The array is the argument so a taint on it is
    // what the sink sees.
    java.util.Arrays.sort(values);
  }
}
