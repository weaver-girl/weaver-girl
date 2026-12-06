package appfixture;

/** A target that returns values from JDK calls, which cannot be woven and so must be seen here. */
public class CallReturnHost {
  public String substring(String value) {
    return value.substring(1);
  }

  public int parseInt(String value) {
    return Integer.parseInt(value);
  }

  public long max(long a, long b) {
    return Math.max(a, b);
  }

  public void copy(Object[] source, Object[] target) {
    System.arraycopy(source, 0, target, 0, source.length);
  }

  public int untouched(String value) {
    return value.length();
  }
}
