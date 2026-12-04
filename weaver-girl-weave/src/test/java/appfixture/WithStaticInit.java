package appfixture;

/** A class with a static initializer, to prove it still initializes when woven. */
public class WithStaticInit {
  public static int initialized;

  static {
    initialized = 42;
  }
}
