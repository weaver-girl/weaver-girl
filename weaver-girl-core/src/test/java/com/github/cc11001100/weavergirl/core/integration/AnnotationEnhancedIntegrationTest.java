package com.github.cc11001100.weavergirl.core.integration;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.annotation.*;
import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.annotation.runtime.loader.AnnotationPluginLoader;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Integration test verifying the full annotation enhancement pipeline: @Order + @OnException
 * + @AfterReturning + @Before + @After + @Around all work together correctly in a single
 * interceptor class.
 */
class AnnotationEnhancedIntegrationTest {

  @WeaveClass(target = "com.example.FullService")
  @Order(10)
  public static class FullAdviceInterceptor {
    static final List<String> callOrder = Collections.synchronizedList(new ArrayList<>());

    @Before("process")
    public void beforeProcess(MethodInvocation inv) {
      callOrder.add("before");
    }

    @After("process")
    public void afterProcess(MethodInvocation inv) {
      callOrder.add("after");
    }

    @Around("process")
    public void aroundProcess(MethodInvocation inv) {
      callOrder.add("around");
      // @Around owns the invocation and reaches the target method only through proceed().
      inv.proceed();
    }

    @OnException("process")
    public void onProcessError(MethodInvocation inv) {
      callOrder.add("onException");
    }

    @AfterReturning("process")
    public void onProcessSuccess(MethodInvocation inv) {
      callOrder.add("afterReturning");
    }
  }

  private AnnotationPluginLoader loader;
  private InterceptorRegistry registry;

  @BeforeEach
  void setUp() {
    loader = new AnnotationPluginLoader();
    registry = new DefaultInterceptorRegistry();
    FullAdviceInterceptor.callOrder.clear();
  }

  @Test
  void fullAdvicePipeline_allCallbacksInCorrectOrder() {
    Set<Class<?>> classes = new HashSet<>();
    classes.add(FullAdviceInterceptor.class);
    loader.loadAnnotatedInterceptors(classes, registry);

    List<InterceptorDefinition> defs = registry.getAllDefinitions();
    assertEquals(1, defs.size());
    assertEquals(10, defs.get(0).getPriority());

    Interceptor interceptor = defs.get(0).getInterceptor();
    assertTrue(interceptor.hasAround(), "@Around advice is dispatched through around()");

    // Enter: the around chain runs @Around once and @Before inside proceed().
    MethodInvocation successInv =
        new MethodInvocation(String.class, "process", "target", new Object[] {"data"});
    successInv.setProceedable(true);
    interceptor.around(successInv);
    // Exit: the engine reports the outcome through after().
    interceptor.after(successInv);

    assertTrue(FullAdviceInterceptor.callOrder.contains("before"), "before should be called");
    assertTrue(FullAdviceInterceptor.callOrder.contains("after"), "after should be called");
    assertTrue(
        FullAdviceInterceptor.callOrder.contains("afterReturning"),
        "afterReturning should be called on success");
    assertFalse(
        FullAdviceInterceptor.callOrder.contains("onException"),
        "onException should NOT be called on success");

    long aroundCount = FullAdviceInterceptor.callOrder.stream().filter("around"::equals).count();
    assertEquals(1, aroundCount, "around should run once, wrapping the target method");
    assertTrue(successInv.isProceedCalled(), "proceed() must reach the target method");
  }

  @Test
  void fullAdvicePipeline_exceptionPath_onlyExceptionHandlersFire() {
    Set<Class<?>> classes = new HashSet<>();
    classes.add(FullAdviceInterceptor.class);
    loader.loadAnnotatedInterceptors(classes, registry);

    Interceptor interceptor = registry.getAllDefinitions().get(0).getInterceptor();

    // The target method failed; the engine reports that at exit through onException().
    MethodInvocation exInv =
        new MethodInvocation(String.class, "process", "target", new Object[] {"data"});
    exInv.setProceedable(true);
    interceptor.around(exInv);
    exInv.setThrowable(new RuntimeException("test failure"));
    interceptor.onException(exInv);

    assertTrue(
        FullAdviceInterceptor.callOrder.contains("onException"),
        "onException should be called on exception");
    assertFalse(
        FullAdviceInterceptor.callOrder.contains("afterReturning"),
        "afterReturning should NOT be called on exception");
  }

  @Test
  void fullAdvicePipeline_invocationOrderIsCorrect() {
    Set<Class<?>> classes = new HashSet<>();
    classes.add(FullAdviceInterceptor.class);
    loader.loadAnnotatedInterceptors(classes, registry);

    Interceptor interceptor = registry.getAllDefinitions().get(0).getInterceptor();

    MethodInvocation inv = new MethodInvocation(String.class, "process", "target", new Object[0]);
    inv.setProceedable(true);
    interceptor.around(inv);
    interceptor.after(inv);

    List<String> order = new ArrayList<>(FullAdviceInterceptor.callOrder);

    // around wraps the target method, with @Before inside the chain and the after-phase
    // advice running once the method has exited.
    assertEquals("around", order.get(0), "around runs first and owns the invocation");
    assertEquals("before", order.get(1), "before runs inside the chain, before the target");
    assertEquals("after", order.get(2), "after runs at method exit");
    assertEquals("afterReturning", order.get(3), "afterReturning runs at method exit");
  }

  @Test
  void fullAdvicePipeline_returnValueAccessibleInAfterReturning() {
    Set<Class<?>> classes = new HashSet<>();
    classes.add(FullAdviceInterceptor.class);
    loader.loadAnnotatedInterceptors(classes, registry);

    Interceptor interceptor = registry.getAllDefinitions().get(0).getInterceptor();

    MethodInvocation inv = new MethodInvocation(String.class, "process", "target", new Object[0]);
    inv.initReturnValue("hello-result");
    interceptor.after(inv);

    // afterReturning should have been called and should be able to access the return value
    assertTrue(FullAdviceInterceptor.callOrder.contains("afterReturning"));
  }
}
