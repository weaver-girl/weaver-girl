package appfixture;

/** A class with distinct source lines, so the line events are observable and countable. */
public class LineHost {
  public int branch(int input) {
    if (input > 0) {
      return input * 2;
    }
    return -input;
  }

  public int loop(int times) {
    int total = 0;
    for (int i = 0; i < times; i++) {
      total += i;
    }
    return total;
  }
}
