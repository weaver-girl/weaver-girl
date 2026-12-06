package appfixture;

/** Methods whose arguments or returned value are handed to a sink check. */
public class SinkSensorHost {
  public int sinkArg(String first, int second, long third) {
    return first.length() + second + (int) third;
  }

  public String sinkReturn(String prefix, String value) {
    // Returns the argument unchanged: a concatenation here would go through StringBuilder, and
    // this test module carries no taint advice for the JDK string operations.
    return value;
  }

  public void plain(String value) {
    // not selected: nothing to observe
    System.out.println(value);
  }

  public static double staticWide(double value) {
    return value * 2;
  }

  /** A live body local past the parameters, to catch a scratch slot that clobbers it. */
  public String markerSurvivesSensor(String value) {
    int marker = 7;
    String result = value + ":" + marker;
    return result;
  }
}
