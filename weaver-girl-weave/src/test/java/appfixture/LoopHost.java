package appfixture;

/** A target with loops and a loop-free method, so back-edge reporting is observable. */
public class LoopHost {
  public int forLoop(int n) {
    int total = 0;
    for (int i = 0; i < n; i++) {
      total += i;
    }
    return total;
  }

  public int whileLoop(int n) {
    int total = 0;
    while (n > 0) {
      total += n;
      n--;
    }
    return total;
  }

  public int noLoop(int a, int b) {
    return a + b;
  }
}
