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
}
