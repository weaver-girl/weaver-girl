package probefixture;

/**
 * A plain application class with one method per instruction family a probe can observe.
 *
 * <p>Outside the agent's own package on purpose: the engine never rewrites
 * {@code com.github.cc11001100.weavergirl.*}.
 */
public class ProbeTarget {
  public int add(int a, int b) {
    return a + b;
  }

  public int narrow(double value) {
    return (int) value;
  }

  public String classify(int value) {
    if (value > 5) {
      return "big";
    }
    return "small";
  }
}
