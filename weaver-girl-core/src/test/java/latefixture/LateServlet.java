package latefixture;

/**
 * Stands in for a servlet: it implements a marker interface (the stand-in for HttpServlet) and is
 * loaded only after the agent installed, which is when a real application server loads its servlets.
 */
public class LateServlet implements LateContract {
  @Override
  public String ping() {
    return "pong";
  }
}
