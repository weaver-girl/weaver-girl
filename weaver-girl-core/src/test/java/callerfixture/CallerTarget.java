package callerfixture;

/** An application-side class outside the agent namespace; a caller capture must find it. */
public final class CallerTarget {
  public static volatile long sink;

  public static long callee(int n) {
    return n + 1L;
  }
}
