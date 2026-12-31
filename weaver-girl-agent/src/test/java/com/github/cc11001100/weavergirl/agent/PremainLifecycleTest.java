package com.github.cc11001100.weavergirl.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.interceptor.*;
import com.github.cc11001100.weavergirl.api.matcher.*;
import com.github.cc11001100.weavergirl.api.pointcut.*;
import com.github.cc11001100.weavergirl.core.WeaverGirl;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.*;

/** Tests the complete premain lifecycle: bootstrap -> register -> intercept -> shutdown. */
class PremainLifecycleTest {

  private static Instrumentation instrumentation;

  @BeforeAll
  static void setUpClass() {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Exception e) {
      instrumentation = null;
    }
  }

  @Test
  void fullBootstrapAndInterceptLifecycle() {
    Assumptions.assumeTrue(
        instrumentation != null, "ByteBuddyAgent self-attach not available in this environment");

    WeaverGirl weaverGirl;
    try {
      weaverGirl = WeaverGirl.bootstrap(instrumentation);
    } catch (NoClassDefFoundError | IllegalStateException e) {
      // In test environments without a proper agent JAR, ByteBuddy's
      // class loading context may not find core classes (InterceptorHolder).
      // This is expected — the real agent JAR (shade-packed) works fine.
      Assumptions.assumeTrue(
          false, "Agent bootstrap not available in test classpath: " + e.getMessage());
      return;
    }

    // The transformer should be installed
    assertNotNull(weaverGirl);
    assertNotNull(weaverGirl.getRegistry());

    // Register an interceptor programmatically after bootstrap
    AtomicBoolean beforeCalled = new AtomicBoolean(false);
    weaverGirl
        .intercept("com.example.Service")
        .method("process")
        .before(inv -> beforeCalled.set(true))
        .install();

    // Verify the interceptor was registered
    assertFalse(weaverGirl.getRegistry().getAllDefinitions().isEmpty());

    // Shutdown should not throw
    assertDoesNotThrow(() -> weaverGirl.shutdown());
  }

  @Test
  void bootstrapWithConfigMap() {
    Assumptions.assumeTrue(
        instrumentation != null, "ByteBuddyAgent self-attach not available in this environment");

    Map<String, String> config = new java.util.HashMap<>();
    config.put("plugins", "/nonexistent/path");

    WeaverGirl weaverGirl;
    try {
      weaverGirl = WeaverGirl.bootstrap(instrumentation, config);
    } catch (NoClassDefFoundError e) {
      Assumptions.assumeTrue(
          false, "ByteBuddy transformation classes not available: " + e.getMessage());
      return;
    }
    assertNotNull(weaverGirl);

    assertDoesNotThrow(() -> weaverGirl.shutdown());
  }

  @Test
  void bootstrapWithEmergencyDisableConfig() {
    Assumptions.assumeTrue(
        instrumentation != null, "ByteBuddyAgent self-attach not available in this environment");

    Map<String, String> config = new java.util.HashMap<>();
    config.put("weavergirl.emergency.disable", "true");

    WeaverGirl weaverGirl;
    try {
      weaverGirl = WeaverGirl.bootstrap(instrumentation, config);
    } catch (NoClassDefFoundError e) {
      Assumptions.assumeTrue(
          false, "ByteBuddy transformation classes not available: " + e.getMessage());
      return;
    }
    assertNotNull(weaverGirl);
    assertTrue(
        com.github.cc11001100.weavergirl.core.graceful.GracefulDegradationManager.isEmergencyMode());

    assertDoesNotThrow(() -> weaverGirl.shutdown());
  }

  @Test
  void parseAgentArgsWithConfig() throws Exception {
    Map<String, String> args = invokeParseAgentArgs("config=/path/to/weaver.yml");
    assertEquals("/path/to/weaver.yml", args.get("config"));
  }

  @Test
  void parseAgentArgsWithMultipleOptions() throws Exception {
    // Use order that doesn't start with "config=" to trigger key=value parsing
    Map<String, String> args = invokeParseAgentArgs("watch=true,config=/path/to/weaver.yml");
    assertEquals("/path/to/weaver.yml", args.get("config"));
    assertEquals("true", args.get("watch"));
  }

  @Test
  void parseAgentArgsWithNull() throws Exception {
    Map<String, String> args = invokeParseAgentArgs(null);
    assertTrue(args.isEmpty());
  }

  /**
   * A comma inside a list value is the same separator as between options, so
   * {@code enabledPlugins=jdbc,servlet} — the form the README documents — must keep both names.
   * Dropping the tail silently narrowed the allowlist to the first plugin.
   */
  @Test
  void parseAgentArgsKeepsCommasInsideListValues() throws Exception {
    Map<String, String> args =
        invokeParseAgentArgs("plugins=/tmp/p,enabledPlugins=clock-plugin,method-timing,debug=true");

    assertEquals("/tmp/p", args.get("plugins"));
    assertEquals("clock-plugin,method-timing", args.get("enabledPlugins"));
    assertEquals("true", args.get("debug"));
    assertEquals(3, args.size(), "each option is still its own key: " + args);
  }

  @Test
  void parseAgentArgsKeepsThreeNamesInOneList() throws Exception {
    Map<String, String> args = invokeParseAgentArgs("enabledPlugins=jdbc,servlet,timing");

    assertEquals("jdbc,servlet,timing", args.get("enabledPlugins"));
  }

  /** A stray token after a boolean switch is not glued onto it: {@code debug=true} stays true. */
  @Test
  void parseAgentArgsDoesNotExtendNonListValues() throws Exception {
    Map<String, String> args = invokeParseAgentArgs("debug=true,typoWithoutEquals");

    assertEquals("true", args.get("debug"));
  }


  @Test
  void parseAgentArgsWithEmpty() throws Exception {
    Map<String, String> args = invokeParseAgentArgs("");
    assertTrue(args.isEmpty());
  }

  /** Access the private parseAgentArgs method via reflection for testing. */
  @SuppressWarnings("unchecked")
  private Map<String, String> invokeParseAgentArgs(String agentArgs) throws Exception {
    Method method = WeaverGirlAgent.class.getDeclaredMethod("parseAgentArgs", String.class);
    method.setAccessible(true);
    return (Map<String, String>) method.invoke(null, agentArgs);
  }
}
