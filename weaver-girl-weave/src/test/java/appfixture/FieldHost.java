package appfixture;

/** A class that touches its field directly, so an instruction-level rewrite is observable. */
public class FieldHost {
  public int value;

  public int read() {
    return value;
  }

  public void write(int next) {
    value = next;
  }

  public int plusOne() {
    return value + 1;
  }
}
