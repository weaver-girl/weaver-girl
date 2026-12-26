package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.springmvc.SpringMvcPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import java.lang.reflect.Method;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.mvc.Controller;
import org.springframework.web.servlet.mvc.SimpleControllerHandlerAdapter;

/**
 * The Spring MVC plugin, exercised against a real {@code HandlerAdapter} implementation.
 *
 * <p>{@code SimpleControllerHandlerAdapter} declares {@code handle} itself, which is the join point
 * the plugin selects with {@code interceptImplementing(HandlerAdapter) + methodPattern("handle.*")}.
 * The dispatch below is the real adapter dispatch, not a stub: the plugin's timing advice wraps the
 * call the dispatcher would make.
 */
class SpringMvcPluginEndToEndTest extends HarnessSupport {

  private static final Class<?> ADAPTER = SimpleControllerHandlerAdapter.class;

  @Test
  void aControllerInvocationPublishesSlowSpringMvc() throws Exception {
    try (PluginTestHarness harness =
        harness().config("springmvc", "slowRequestThreshold", "0").install(new SpringMvcPlugin())) {
      assertTrue(harness.isActive("springmvc"), "spring-webmvc is on the test class path");
      harness.weave(ADAPTER);

      HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
      HttpServletResponse response = Mockito.mock(HttpServletResponse.class);
      Controller controller = (req, res) -> new ModelAndView();
      ModelAndView result = dispatch(ADAPTER, controller, request, response);
      assertNotNull(result, "the real adapter must return the controller's ModelAndView");

      InterceptorEvent event = event("springmvc", "slow-springmvc");
      assertNotNull(event, "an adapter dispatch must publish slow-springmvc\n" + record());
      assertEquals("handle", event.getMethodName());
      assertEquals(ADAPTER.getSimpleName(), event.getClassName());
    }
  }

  @Test
  void aFailingControllerIsReportedAsAnError() throws Exception {
    try (PluginTestHarness harness = harness().install(new SpringMvcPlugin())) {
      harness.weave(ADAPTER);

      HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
      HttpServletResponse response = Mockito.mock(HttpServletResponse.class);
      Controller controller =
          (req, res) -> {
            throw new IllegalStateException("controller failed");
          };
      try {
        dispatch(ADAPTER, controller, request, response);
      } catch (Exception expected) {
        // The adapter propagates it; the event is what this test is about.
      }

      assertNotNull(
          event("springmvc", "springmvc-error"),
          "a failing controller must publish springmvc-error\n" + record());
    }
  }

  private static ModelAndView dispatch(
      Class<?> adapterType,
      Controller controller,
      HttpServletRequest request,
      HttpServletResponse response)
      throws Exception {
    Object adapter = adapterType.getDeclaredConstructor().newInstance();
    Method handle =
        adapterType.getMethod(
            "handle", HttpServletRequest.class, HttpServletResponse.class, Object.class);
    return (ModelAndView) handle.invoke(adapter, request, response, controller);
  }
}
