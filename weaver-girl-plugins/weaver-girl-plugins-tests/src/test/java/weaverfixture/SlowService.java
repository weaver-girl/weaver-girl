package weaverfixture;

import java.util.concurrent.atomic.AtomicInteger;

/** A plain application class: a real join point for the method-level plugins. */
public class SlowService {

  /** Counts how many times the method body really ran, independent of what advice recorded. */
  public static final AtomicInteger RUNS = new AtomicInteger();

  /** Returns its input, or throws when the input is {@code boom}. */
  public String run(String input) {
    RUNS.incrementAndGet();
    if ("boom".equals(input)) {
      throw new IllegalStateException("boom requested");
    }
    return input;
  }

  /** Resets the counter between tests. */
  public static void reset() {
    RUNS.set(0);
  }
}
