package appfixture;

/** A class with one annotated method and one plain method, for the method-table reader. */
public class AnnotatedHost {
  @TracedMarker
  public String traced(String value) {
    return value;
  }

  public String plain(String value) {
    return value;
  }
}
