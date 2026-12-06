package appfixture;

/** A class that calls its own helpers, so the call events are observable. */
public class CallHost {
  public String outer(String value) {
    return inner(value) + "!";
  }

  public String inner(String value) {
    return "inner:" + value;
  }

  public int boom() {
    return Integer.parseInt("not a number");
  }
}
