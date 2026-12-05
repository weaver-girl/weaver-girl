package appfixture;

/** A class whose methods can be replaced outright by a substitution plan. */
public class SubstitutionHost {
  public String value = "original";

  public String get() {
    return value;
  }

  public void set(String next) {
    value = next;
  }

  public int number() {
    return 7;
  }

  public String describe() {
    return "real";
  }
}
