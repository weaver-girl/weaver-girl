package arithmeticfixture;

/** A host whose integer and floating arithmetic the derived-number transformer rewrites. */
public class ArithmeticHost {

  public int add(int a, int b) {
    return a + b;
  }

  public long mul(long a, long b) {
    return a * b;
  }

  public double half(double v) {
    return v / 2.0;
  }

  public float third(float v) {
    return v / 3.0f;
  }

  public int shift(int v) {
    return v << 2;
  }

  public String render(int v) {
    return "v=" + v;
  }
}
