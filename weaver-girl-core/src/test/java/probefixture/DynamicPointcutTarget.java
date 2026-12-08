package probefixture;

/**
 * A hot target a pointcut can be added to at runtime, for {@code DynamicPointcutProbe}.
 *
 * <p>Outside the agent's own package on purpose: the engine never rewrites
 * {@code com.github.cc11001100.weavergirl.*}, so a target inside it would silently never be woven
 * and the probe would measure nothing (the first version of the probe did exactly that: the
 * definition registered, the retransform reported 0 classes, and the hook never fired).
 */
public final class DynamicPointcutTarget {

  private DynamicPointcutTarget() {}

  private static final String[] S = {"abcdefghijklmnopqrstuvwxyz"};

  /** Keeps the loops from being dead-code eliminated. */
  public static volatile long sink;

  /** One "request": 300 substring calls. */
  public static long business(int ignored) {
    String value = S[0];
    long sum = 0;
    for (int k = 0; k < 300; k++) {
      sum += value.substring(2, 10).length();
    }
    return sum;
  }

  /**
   * A second method the class already declares, used to distinguish "the plan grew" from "the same
   * method gained a hook": a definition that matches this one is a new method for the woven plan,
   * while one that matches {@link #business(int)} is already there.
   */
  public static long other(int ignored) {
    return business(ignored);
  }
}
