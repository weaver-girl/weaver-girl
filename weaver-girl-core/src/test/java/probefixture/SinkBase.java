package probefixture;

/** A framework-style base class: a sink declared here should reach every subclass. */
public class SinkBase {
  public String handle(String value) {
    return value;
  }
}
