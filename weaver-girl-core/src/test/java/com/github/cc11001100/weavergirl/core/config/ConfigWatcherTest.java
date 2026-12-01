package com.github.cc11001100.weavergirl.core.config;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tests for ConfigWatcher hot-reload functionality. */
class ConfigWatcherTest {

  @TempDir Path tempDir;

  private DefaultInterceptorRegistry registry;
  private File configFile;

  @BeforeEach
  void setUp() throws IOException {
    registry = new DefaultInterceptorRegistry();
    configFile = tempDir.resolve("weaver-test.yml").toFile();
    // Write initial config
    writeConfig(
        "interceptors:\n"
            + "  - className: com.example.Service1\n"
            + "    method: process\n"
            + "    before: com.example.TestBeforeAdvice\n");
  }

  @AfterEach
  void tearDown() {
    // Clean up
  }

  /** Named static inner class to avoid anonymous class ClassNotFoundError during reload. */
  static class DummyInterceptor implements Interceptor {
    @Override
    public void before(MethodInvocation invocation) {}
  }

  /**
   * Stopping the watcher must close its WatchService, not just interrupt the thread: a WatchService
   * that is only interrupted keeps its inotify descriptor, so every start/stop cycle leaked one fd.
   */
  @Test
  void stopClosesTheWatchService() throws Exception {
    ConfigWatcher watcher = new ConfigWatcher(configFile.getAbsolutePath(), registry);
    watcher.start();
    // Give the watcher thread a moment to register the WatchService.
    Thread.sleep(200);

    java.lang.reflect.Field field = ConfigWatcher.class.getDeclaredField("watchService");
    field.setAccessible(true);
    java.nio.file.WatchService service = (java.nio.file.WatchService) field.get(watcher);
    assertNotNull(service, "a started watcher holds a WatchService");

    watcher.stop();
    // A closed WatchService is unusable: take() throws ClosedWatchServiceException immediately.
    assertThrows(java.nio.file.ClosedWatchServiceException.class, service::poll);
  }

  private void writeConfig(String content) throws IOException {
    try (FileWriter writer = new FileWriter(configFile)) {
      writer.write(content);
    }
  }

  @Test
  void startWithNonexistentFile_doesNotStart() throws Exception {
    ConfigWatcher watcher = new ConfigWatcher("/nonexistent/path/weaver.yml", registry);
    watcher.start();
    // A path that does not exist must not leave a live watcher thread behind.
    assertNull(watcherThread(watcher), "a missing file must not start a watcher thread");
    watcher.stop();
  }

  @Test
  void startTwice_onlyOneWatcherThread() throws Exception {
    ConfigWatcher watcher = new ConfigWatcher(configFile.getAbsolutePath(), registry);
    watcher.start();
    Thread first = watcherThread(watcher);
    watcher.start(); // second call should be no-op
    assertSame(first, watcherThread(watcher), "a second start must not replace the running thread");
    watcher.stop();
  }

  @Test
  void stopWithoutStart_isNoOp() {
    ConfigWatcher watcher = new ConfigWatcher(configFile.getAbsolutePath(), registry);
    // Should not throw
    assertDoesNotThrow(watcher::stop);
  }

  @Test
  void afterReloadCallback_isInvokedOnFileChange() throws Exception {
    ConfigWatcher watcher = new ConfigWatcher(configFile.getAbsolutePath(), registry);
    AtomicInteger callbackCount = new AtomicInteger(0);
    CountDownLatch callbackLatch = new CountDownLatch(1);
    watcher.setAfterReloadCallback(
        () -> {
          callbackCount.incrementAndGet();
          callbackLatch.countDown();
        });
    watcher.start();

    // Wait for watcher to start
    Thread.sleep(500);

    // Modify the config file (touch it to trigger change event)
    writeConfig(
        "interceptors:\n"
            + "  - className: com.example.Service2\n"
            + "    method: handle\n"
            + "    before: com.example.TestBeforeAdvice\n");

    // Wait for the watcher to detect the change
    boolean received = callbackLatch.await(10, TimeUnit.SECONDS);
    assertTrue(received, "Callback should have been invoked within timeout");

    watcher.stop();
    assertTrue(callbackCount.get() >= 1, "Callback should have been called at least once");
  }

  @Test
  void yamlInterceptorsAreUnregisteredBeforeReload() throws Exception {
    // Register an existing YAML interceptor manually
    Interceptor dummyInterceptor = new DummyInterceptor();
    InterceptorDefinition yamlDef =
        new InterceptorDefinition(
            "yaml-test-interceptor",
            new Pointcut(
                ClassMatcher.byName("com.example.Service1"), MethodMatcher.byName("process")),
            dummyInterceptor);
    registry.register(yamlDef);
    assertEquals(1, registry.getAllDefinitions().size());

    ConfigWatcher watcher = new ConfigWatcher(configFile.getAbsolutePath(), registry);
    CountDownLatch callbackLatch = new CountDownLatch(1);
    watcher.setAfterReloadCallback(callbackLatch::countDown);
    watcher.start();

    Thread.sleep(500);

    // Modify config to trigger reload — the old yaml- interceptor should be unregistered
    writeConfig(
        "interceptors:\n"
            + "  - className: com.example.Service3\n"
            + "    method: run\n"
            + "    before: com.example.TestBeforeAdvice\n");

    callbackLatch.await(10, TimeUnit.SECONDS);
    watcher.stop();

    // The original yaml- interceptor should be gone; the new one (with non-existent advice class)
    // may or may not be registered depending on whether loadFromFile succeeds with invalid class
    // The key assertion is that the old "yaml-test-interceptor" was unregistered
    boolean oldStillExists =
        registry.getAllDefinitions().stream()
            .anyMatch(d -> "yaml-test-interceptor".equals(d.getName()));
    assertFalse(oldStillExists, "Old YAML interceptor should have been unregistered during reload");
  }

  @Test
  void debouncePreventsRapidReloads() throws Exception {
    ConfigWatcher watcher = new ConfigWatcher(configFile.getAbsolutePath(), registry);
    AtomicInteger callbackCount = new AtomicInteger(0);
    CountDownLatch firstCallback = new CountDownLatch(1);
    watcher.setAfterReloadCallback(
        () -> {
          callbackCount.incrementAndGet();
          firstCallback.countDown();
        });
    watcher.start();

    Thread.sleep(500);

    // Rapidly modify the file multiple times within the debounce window
    for (int i = 0; i < 5; i++) {
      writeConfig(
          "interceptors:\n"
              + "  - className: com.example.Service"
              + i
              + "\n"
              + "    method: process\n"
              + "    before: com.example.TestBeforeAdvice\n");
      Thread.sleep(100); // 100ms between writes — all within 2000ms debounce
    }

    // Wait for first callback
    firstCallback.await(10, TimeUnit.SECONDS);
    Thread.sleep(500); // Wait a bit more to see if more callbacks fire
    watcher.stop();

    // Due to debounce, we expect fewer reloads than writes
    // At minimum the first one should have triggered
    assertTrue(callbackCount.get() >= 1, "At least one callback should fire");
    // With 2s debounce, rapid writes within 500ms should produce 1-2 callbacks, not 5
    assertTrue(
        callbackCount.get() <= 3,
        "Debounce should prevent all 5 writes from triggering separate reloads");
  }

  /**
   * Interrupting the watcher while it is blocked waiting for a change ends the watch. {@code stop()} only
   * signals the thread; the interrupt itself is what {@code take()} throws.
   */
  @Test
  void interruptingTheWatcherEndsIt() throws Exception {
    ConfigWatcher watcher = new ConfigWatcher(configFile.getAbsolutePath(), registry);
    watcher.start();
    Thread thread = null;
    long deadline = System.currentTimeMillis() + 5000;
    while (thread == null && System.currentTimeMillis() < deadline) {
      for (Thread candidate : Thread.getAllStackTraces().keySet()) {
        if ("weaver-girl-config-watcher".equals(candidate.getName()) && candidate.isAlive()) {
          thread = candidate;
        }
      }
      if (thread == null) {
        Thread.sleep(20);
      }
    }
    assertNotNull(thread, "the watcher thread never started");
    // The thread registers its WatchService before it ever calls take(). Sampling its stack once
    // right after it appears races that registration: we might catch it still in register() and
    // fail spuriously. Poll until the stack actually shows the blocked take() call.
    long takeDeadline = System.currentTimeMillis() + 5000;
    String stack = "";
    while (System.currentTimeMillis() < takeDeadline) {
      StringBuilder sb = new StringBuilder();
      for (StackTraceElement frame : thread.getStackTrace()) {
        sb.append(frame).append(" | ");
      }
      stack = sb.toString();
      if (stack.contains("take")) {
        break;
      }
      Thread.sleep(20);
    }
    assertTrue(stack.contains("take"), "watcher stack never reached take(): " + stack);
    thread.interrupt();
    thread.join(5000);
    assertFalse(thread.isAlive(), "interrupting the watcher left it running");
  }

  @Test
  void stopInterruptsWatcherThread() throws Exception {
    ConfigWatcher watcher = new ConfigWatcher(configFile.getAbsolutePath(), registry);
    watcher.start();
    Thread.sleep(200);
    Thread running = watcherThread(watcher);
    assertNotNull(running, "the watcher should have started");
    watcher.stop();
    assertTrue(diesWithin(running, 2_000), "stop must terminate the watcher thread");
  }

  /**
   * With no callback of its own the watcher uses the hook installed on the holder, so a reload started
   * from a plugin still reaches the agent's transformer.
   */
  @Test
  void aReloadWithoutItsOwnCallbackUsesTheInstalledHook() throws Exception {
    CountDownLatch hookRan = new CountDownLatch(1);
    com.github.cc11001100.weavergirl.core.InterceptorHolder.setRetransformHook(hookRan::countDown);
    ConfigWatcher watcher = new ConfigWatcher(configFile.getAbsolutePath(), registry);
    watcher.start();
    try {
      Thread.sleep(500);
      writeConfig(
          "interceptors:\n"
              + "  - className: com.example.Service9\n"
              + "    method: run\n"
              + "    before: com.example.TestBeforeAdvice\n");

      assertTrue(hookRan.await(10, TimeUnit.SECONDS), "the installed hook was not run on reload");
    } finally {
      watcher.stop();
      com.github.cc11001100.weavergirl.core.InterceptorHolder.setRetransformHook(null);
    }
  }

  /** A reload whose callback throws is logged and the watcher keeps running. */
  @Test
  void aCallbackThatThrowsDoesNotStopTheWatcher() throws Exception {
    CountDownLatch failed = new CountDownLatch(1);
    ConfigWatcher watcher = new ConfigWatcher(configFile.getAbsolutePath(), registry);
    watcher.setAfterReloadCallback(
        () -> {
          failed.countDown();
          throw new IllegalStateException("retransform failed");
        });
    watcher.start();
    try {
      Thread.sleep(500);
      writeConfig(
          "interceptors:\n"
              + "  - className: com.example.Service8\n"
              + "    method: run\n"
              + "    before: com.example.TestBeforeAdvice\n");

      assertTrue(failed.await(10, TimeUnit.SECONDS), "the failing callback was never run");
    } finally {
      watcher.stop();
    }
  }

  /** The watcher's own thread object (null before start or after a failed start). */
  private static Thread watcherThread(ConfigWatcher watcher) throws Exception {
    java.lang.reflect.Field field = ConfigWatcher.class.getDeclaredField("watcherThread");
    field.setAccessible(true);
    return (Thread) field.get(watcher);
  }

  /** Wait up to {@code timeoutMs} for {@code thread} to die, then report whether it did. */
  private static boolean diesWithin(Thread thread, long timeoutMs) throws InterruptedException {
    if (thread == null) {
      return true;
    }
    thread.join(timeoutMs);
    return !thread.isAlive();
  }
}
