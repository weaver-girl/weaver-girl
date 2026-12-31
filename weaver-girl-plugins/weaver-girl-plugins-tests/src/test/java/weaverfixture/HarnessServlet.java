package weaverfixture;

import java.io.IOException;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServlet;

/**
 * A servlet that declares {@code service(ServletRequest, ServletResponse)} in its own body.
 *
 * <p>This is the shape the servlet plugin's {@code bySuperClass(javax.servlet.http.HttpServlet) +
 * byName("service")} pointcut needs: the weaver only visits a class's own method table, and
 * {@code javax.servlet} is on the engine's never-rewrite list, so the superclass's declaration is
 * not a join point. A subclass that merely inherited {@code service} would never be woven.
 *
 * <p>Lives outside {@code com.github.cc11001100.weavergirl.*} on purpose: the default
 * {@code ignoreAgentClasses} filter excludes that namespace, so a fixture there would never be
 * woven either.
 */
public class HarnessServlet extends HttpServlet {

  private static final long serialVersionUID = 1L;

  /** Set by the woven body, so a test can prove the original method really ran. */
  public static volatile String lastServiceCall;

  /** The MDC {@code traceId} as seen from inside the method body, i.e. what a log line would carry. */
  public static volatile String mdcTraceIdDuringCall;

  /** The whole MDC map as seen from inside the method body, for assertion messages. */
  public static volatile String mdcMapDuringCall;

  @Override
  public void service(ServletRequest req, ServletResponse res)
      throws ServletException, IOException {
    lastServiceCall = "service";
    mdcTraceIdDuringCall = org.slf4j.MDC.get("traceId");
    mdcMapDuringCall = String.valueOf(org.slf4j.MDC.getCopyOfContextMap());
  }
}
