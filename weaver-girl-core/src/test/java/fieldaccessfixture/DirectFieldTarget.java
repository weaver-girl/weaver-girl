package fieldaccessfixture;

/**
 * A plain application class that touches its field directly inside method bodies.
 *
 * <p>Deliberately outside the agent's own package: the engine never rewrites
 * {@code com.github.cc11001100.weavergirl.*}, so a fixture there would never be woven and the test
 * would prove nothing.
 */
public class DirectFieldTarget {
  public int value;

  public int read() {
    return value;
  }

  public void write(int next) {
    value = next;
  }
}
