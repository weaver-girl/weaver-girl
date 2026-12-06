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
}
