package latefixture;

/**
 * A class a name-pattern pointcut is meant to select, with a method that must get a hook and
 * siblings that must not.
 *
 * <p>The selected methods are ordinary instance methods whose names share no literal prefix, so the
 * matcher can only decide them from the method table: this is the shape a product's
 * {@code methodPattern} rule uses.
 */
public class LatePatternTarget implements LateContract {

  /** Matches a {@code work.*} pattern. */
  public String worker() {
    return "worker";
  }

  /** Also matches {@code work.*}. */
  public String workplace(int count) {
    return "workplace" + count;
  }

  /** Does not match the pattern: its bytes must stay untouched. */
  public String idle() {
    return "idle";
  }

  @Override
  public String ping() {
    return "pong";
  }
}
