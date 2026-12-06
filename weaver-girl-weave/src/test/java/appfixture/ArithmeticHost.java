package appfixture;

/** Arithmetic across every numeric category, including a boundary value that would overflow. */
public class ArithmeticHost {
  public int add(int a, int b) {
    return a + b;
  }

  public int shift(int a, int b) {
    return a << b;
  }

  public long multiply(long a, long b) {
    return a * b;
  }

  public long and(long a, long b) {
    return a & b;
  }

  public float half(float a) {
    return a / 2f;
  }

  public double scale(double a) {
    return a * 1.5d;
  }

  public int noArithmetic(int a) {
    return a;
  }
}
