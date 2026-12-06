package appfixture;

/** A class that throws and catches its own exception, so the throw site is observable. */
public class ThrowHost {
  public int swallowed(int input) {
    try {
      if (input < 0) {
        throw new IllegalArgumentException("negative: " + input); // line 8
      }
      return input;
    } catch (IllegalArgumentException caught) {
      return -1;
    }
  }

  public int escapes(int input) {
    if (input < 0) {
      throw new IllegalStateException("escaped: " + input); // line 18
    }
    return input;
  }
}
