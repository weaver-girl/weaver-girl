package appfixture;

/** Numeric literals across every constant-encoding shape javac emits. */
public class NumericConstantHost {
  public int small() {
    return 42;
  }

  public int tiny() {
    return -1;
  }

  public int large() {
    return 100000;
  }

  public long big() {
    return 5000000000L;
  }

  public float half() {
    return 0.5f;
  }

  public double quarter() {
    return 0.25;
  }

  public int computed(int value) {
    return value + 7;
  }

  public int pass(int value) {
    return value;
  }
}
