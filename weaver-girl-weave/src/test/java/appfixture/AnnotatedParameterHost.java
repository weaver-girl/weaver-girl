package appfixture;

/** A method whose parameter carries an annotation, for the parameter-annotation reader. */
public class AnnotatedParameterHost {

  public String take(@ParameterMarker String value, String plain) {
    return value + plain;
  }
}
