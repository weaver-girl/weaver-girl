package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.trace.TraceCorrelationPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import weaverfixture.HarnessServlet;

/**
 * The trace-correlation plugin, exercised through a real servlet.
 *
 * <p>Its default entry-point pattern selects classes whose simple name ends in {@code Servlet},
 * {@code Controller} or {@code Filter}. The fixture is a real {@code HttpServlet} subclass that
 * declares its own {@code service}, so the advice lands on a method the engine may actually weave.
 * The emitted {@code trace} event carries the id that was put into the MDC for the rest of the
 * request, which is the value users read in their logs.
 */
class TraceCorrelationPluginEndToEndTest extends HarnessSupport {

  @Test
  void aServletInvocationPublishesATraceId() throws Exception {
    try (PluginTestHarness harness = harness().install(new TraceCorrelationPlugin())) {
      assertTrue(harness.isActive("trace-correlation"));
      harness.weave(HarnessServlet.class);

      HarnessServlet.lastServiceCall = null;
      HarnessServlet.mdcTraceIdDuringCall = null;
      new HarnessServlet().service(servletRequest(), mockResponse());

      assertEquals("service", HarnessServlet.lastServiceCall, "the woven method must still run");

      InterceptorEvent event = eventOfMethod("trace-correlation", "trace", "service");
      assertNotNull(event, "an entry point must publish a trace event\n" + record());
      assertEquals("HarnessServlet", event.getClassName());
      String traceId = event.getAttributes().get("traceId");
      assertNotNull(traceId, "the trace event must carry the id: " + event.getAttributes());
      assertTrue(traceId.length() > 0, "the trace id must not be empty");
      assertEquals(
          traceId,
          HarnessServlet.mdcTraceIdDuringCall,
          "the same id must be visible in the MDC while the request runs, because that is what a"
              + " log line emitted inside the request carries. mdcMap="
              + HarnessServlet.mdcMapDuringCall
              + " events="
              + record());
    }
  }

  private static HttpServletRequest servletRequest() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getMethod()).thenReturn("GET");
    when(request.getRequestURI()).thenReturn("/harness/trace");
    when(request.getHeaderNames()).thenReturn(java.util.Collections.emptyEnumeration());
    return request;
  }

  private static HttpServletResponse mockResponse() {
    return mock(HttpServletResponse.class);
  }
}
