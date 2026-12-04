package appfixture;

/** Plain getter/setter pair, so a field-accessor plan can be exercised end to end. */
public class FieldTarget {
  private int value;

  public int getValue() {
    return value;
  }

  public void setValue(int newValue) {
    this.value = newValue;
  }
}
