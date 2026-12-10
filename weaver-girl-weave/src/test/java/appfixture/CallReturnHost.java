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

  /** A call that throws: {@code parseInt} on a non-numeric string. */
  public int parseIntThatThrows(String value) {
    return Integer.parseInt(value);
  }

  /** A try around one call must not suppress reporting of a call outside its range. */
  public int halfGuarded(String bad, String good) {
    try {
      Integer.parseInt(bad);
    } catch (NumberFormatException ignored) {
      // The caller handles this throw; the call below is outside the range.
    }
    return Integer.parseInt(good);
  }

  /** A call inside the caller's own try, whose handler therefore owns the throw. */
  public String catchTheThrow(String value) {
    try {
      return String.valueOf(Integer.parseInt(value));
    } catch (NumberFormatException expected) {
      return "caught";
    }
  }
}
