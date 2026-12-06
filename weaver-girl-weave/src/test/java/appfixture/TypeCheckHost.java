package appfixture;

/** A target whose methods test and convert types. */
public class TypeCheckHost {
  public boolean isString(Object value) {
    return value instanceof String;
  }

  public String cast(Object value) {
    return (String) value;
  }

  public boolean noCheck(int value) {
    return value > 0;
  }

  /** A live local at the first slot past the parameters, read after an instanceof. */
  public int markerSurvivesInstanceOf(Object value) {
    int marker = 7;
    boolean matched = value instanceof String;
    return matched ? marker : marker + 1;
  }
}
