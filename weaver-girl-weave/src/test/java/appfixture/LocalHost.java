package appfixture;

/** Local-variable shapes: primitive copies, iinc, reference copies, and an allocation. */
public class LocalHost {
  public int copyAndAdd(int value) {
    int copy = value;
    return copy + 1;
  }

  public long doubleIt(long value) {
    long doubled = value * 2;
    return doubled;
  }

  public float halve(float value) {
    float half = value / 2;
    return half;
  }

  public double quarter(double value) {
    double result = value / 4;
    return result;
  }

  public int increment(int value) {
    value++;
    return value;
  }

  public String identity(String value) {
    return value;
  }

  public String storeAndReturn(String value) {
    String copy = value;
    return copy;
  }

  /** Numeric locals plus an allocation: its reference locals must be left alone. */
  public int createsAnObject(int value) {
    int doubled = value * 2;
    Object created = new Object();
    return created != null ? doubled : -1;
  }
}
