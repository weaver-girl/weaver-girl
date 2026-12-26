package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.servlet.ServletPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import java.util.Collections;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import weaverfixture.HarnessServlet;

/**
 * The servlet plugin, exercised against a real {@code HttpServlet} subclass.
 *
 * <p>The join point is {@code bySuperClass(javax.servlet.http.HttpServlet) + byName("service")}. The
 * subclass must <em>declare</em> {@code service} for the weaver to visit it, and the servlet API
 * itself is on the engine's never-rewrite list, so {@link HarnessServlet} declares the method in its
 * own body. The fixture lives outside the agent's namespace for the same reason.
 */
class ServletPluginEndToEndTest extends HarnessSupport {

  @Test
  void aRequestPublishesTheHttpMethodAndUri() throws Exception {
    try (PluginTestHarness harness = harness().install(new ServletPlugin())) {
      assertTrue(harness.isActive("servlet"), "javax.servlet is on the test class path");
      harness.weave(HarnessServlet.class);

      HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
      Mockito.when(request.getMethod()).thenReturn("GET");
      Mockito.when(request.getRequestURI()).thenReturn("/harness/probe");
      Mockito.when(request.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
      Mockito.when(request.getHeader(Mockito.anyString())).thenReturn(null);
      HttpServletResponse response = Mockito.mock(HttpServletResponse.class);

      new HarnessServlet().service(request, response);

      assertEquals("service", HarnessServlet.lastServiceCall, "the woven method must still run");
      InterceptorEvent event = event("servlet", "request");
      assertNotNull(event, "a servlet request must publish a request event\n" + record());
      assertEquals("GET", event.getAttributes().get("httpMethod"));
      assertEquals("/harness/probe", event.getAttributes().get("uri"));
      assertEquals("service", event.getMethodName());
    }
  }

  @Test
  void aSlowRequestIsReportedAsSlow() throws Exception {
    try (PluginTestHarness harness =
        harness().config("servlet", "slowThreshold", "0").install(new ServletPlugin())) {
      harness.weave(HarnessServlet.class);

      HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
      Mockito.when(request.getMethod()).thenReturn("POST");
      Mockito.when(request.getRequestURI()).thenReturn("/harness/slow");
      Mockito.when(request.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
      Mockito.when(request.getHeader(Mockito.anyString())).thenReturn(null);
      HttpServletResponse response = Mockito.mock(HttpServletResponse.class);

      new HarnessServlet().service(request, response);

      InterceptorEvent slow = event("servlet", "slow-request");
      assertNotNull(slow, "a request over the threshold must publish slow-request\n" + record());
      assertEquals("/harness/slow", slow.getAttributes().get("uri"));
    }
  }
}
