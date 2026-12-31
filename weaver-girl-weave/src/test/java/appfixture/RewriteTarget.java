package appfixture;

/** A class that returns its arguments, so a rewrite is observable in the result. */
public class RewriteTarget {
  public int echoInt(int value) {
    return value;
  }

  public String echoRef(String value) {
    return value;
  }

  public long echoMixed(long number, String text, boolean flag) {
    return number + (text == null ? 0 : 1) + (flag ? 1 : 0);
  }

  /**
   * Every narrow/wide primitive sort as an argument, so the rewrite path's boxing and unboxing
   * covers byte, char, short, float and double — not only int, long and boolean.
   */
  public double echoAllPrimitives(
      byte b, char c, short s, float f, double d, boolean z, int i) {
    return b + c + s + f + d + (z ? 1 : 0) + i;
  }
}
