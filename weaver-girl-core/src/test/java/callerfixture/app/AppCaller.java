package callerfixture.app;

/** A business-shaped caller, in a package nothing filters. */
public final class AppCaller {
  public static long calls(int n) {
    return callerfixture.CallerTarget.callee(n);
  }
}
