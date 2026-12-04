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
}
