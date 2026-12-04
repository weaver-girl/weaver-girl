package appfixture;

/**
 * A class outside the hook base's own package, so the transformer's ignore rules let it be woven.
 *
 * <p>Its package is deliberately not {@code com.github.cc11001100.weavergirl.*}: an agent may not
 * rewrite itself, so a test of the rewrite path has to use a class that looks like an application
 * class.
 */
public class WovenTarget {
  public long work(long seed) {
    long value = seed;
    for (int i = 0; i < 8; i++) {
      value = value * 31 + (value >>> 7) + (i & 0xff);
    }
    return value;
  }

  public void other() {}
}
