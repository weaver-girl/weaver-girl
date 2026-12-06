package appfixture;

/** A target whose methods catch exceptions they handle themselves. */
public class CatchHost {
  public int safeDivide(int a, int b) {
    try {
      return a / b;
    } catch (ArithmeticException e) {
      return -1;
    }
  }

  public int multi(boolean explode) {
    try {
      if (explode) {
        throw new IllegalStateException("boom");
      }
      return 1;
    } catch (NullPointerException | IllegalStateException e) {
      return -2;
    }
  }

  public int uncaught(int a, int b) {
    return a / b;
  }
}
