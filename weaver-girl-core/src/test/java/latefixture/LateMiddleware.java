package latefixture;

/** An intermediate class, so the matcher has to walk more than one link. */
public class LateMiddleware extends LateBase {
  @Override
  public String handle() {
    return "middle";
  }

  public String ping() {
    return "pong";
  }
}
