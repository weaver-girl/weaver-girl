package appfixture;

/** A target whose string literals are rewritten observably. */
public class ConstantHost {
  public String secret() {
    return "password=hunter2";
  }

  public int number() {
    return 42;
  }
}
