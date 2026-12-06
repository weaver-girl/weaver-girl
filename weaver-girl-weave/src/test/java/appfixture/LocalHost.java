package appfixture;

/** Local-variable shapes: int/long/float/double copies, iinc, and a reference-only method. */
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
}
