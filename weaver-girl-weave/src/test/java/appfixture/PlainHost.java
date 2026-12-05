package appfixture;

/** A class with no knowledge of {@link Greeter}; the introduction adds it at load time. */
public class PlainHost {
  public String own() {
    return "own";
  }
}
