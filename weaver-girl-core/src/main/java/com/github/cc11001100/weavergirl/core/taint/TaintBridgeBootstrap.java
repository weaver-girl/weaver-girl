package com.github.cc11001100.weavergirl.core.taint;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

/**
 * Bootstrap half of the taint instrumentation: appends the {@code TaintBridge} (and the append-only
 * helpers the inlined advice reads) to the bootstrap class loader, then installs the JDK string /
 * process / executor transformers once.
 *
 * <p>Split out of {@code TaintInstrumentation} (which keeps the transformers and advice classes) so the
 * one-time bootstrap with its temp-jar handling and status flags has a single home. {@code
 * TaintInstrumentation} keeps {@code install()} and the status getters as same-name delegates.
 *
 * @since 1.0.0
 */
final class TaintBridgeBootstrap {

  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(TaintInstrumentation.class);

  static final String BRIDGE = "com.github.cc11001100.weavergirl.api.taint.TaintBridge";

  /**
   * The classes appended to the bootstrap loader. Append-only helpers only: the advice inlines calls
   * to them into {@code java.lang.String}/{@code StringBuilder}, where the app loader cannot see the
   * agent's copy.
   */
  static final String[] BRIDGE_RESOURCES = {
    "com/github/cc11001100/weavergirl/api/taint/TaintBridge.class",
    "com/github/cc11001100/weavergirl/api/taint/TaintBridge$Range.class",
    "com/github/cc11001100/weavergirl/api/taint/TaintBridge$Scope.class",
    "com/github/cc11001100/weavergirl/api/taint/TaintBridge$SnapshotData.class",
    // STACK's initial value: appended class initialisers cannot resolve an anonymous subclass of
    // ThreadLocal that is not in this jar, and TaintBridge's static init fails without it.
    "com/github/cc11001100/weavergirl/api/taint/TaintBridge$EmptyScopeStack.class",
    "com/github/cc11001100/weavergirl/api/taint/TaintBridge$SinkObserver.class",
    "com/github/cc11001100/weavergirl/api/taint/TaintBridge$WrappedRunnable.class",
    "com/github/cc11001100/weavergirl/api/taint/TaintBridge$WrappedCallable.class",
    "com/github/cc11001100/weavergirl/api/taint/TaintPropagation.class",
    "com/github/cc11001100/weavergirl/api/taint/TaintConcat.class",
    // RASP: the refusal block throws this from a woven call; a JDK class carrying the check must
    // be able to resolve it.
    "com/github/cc11001100/weavergirl/api/taint/TaintBlockedException.class"
  };

  private static volatile boolean installed;
  private static volatile boolean jdkInstrumented;
  private static volatile boolean concatInstrumented;
  private static volatile boolean executorInstrumented;
  private static volatile Throwable installFailure;

  /** The bridge jar appended to the bootstrap loader; kept open for the JVM's lifetime. */
  private static volatile JarFile bridgeJar;

  private TaintBridgeBootstrap() {}

  static boolean isJdkInstrumented() {
    return jdkInstrumented;
  }

  static boolean isConcatInstrumented() {
    return concatInstrumented;
  }

  static boolean isExecutorInstrumented() {
    return executorInstrumented;
  }

  static Throwable installFailure() {
    return installFailure;
  }

  /**
   * Append the bridge and install the JDK transformers once. {@code onBridgeReady} runs after the
   * bridge is on the bootstrap loader, where the transformers can be installed.
   */
  static synchronized void install(Instrumentation instrumentation, Runnable instrumentJdk) {
    if (installed || instrumentation == null) {
      return;
    }
    try {
      if (!alreadyLoaded(instrumentation, BRIDGE)) {
        appendBridge(instrumentation);
      }
      Class<?> bridge = Class.forName(BRIDGE);
      if (bridge.getClassLoader() == null) {
        instrumentJdk.run();
        jdkInstrumented = true;
        executorInstrumented = true;
        // Only when the bridge sits on the bootstrap loader can every application class resolve
        // TaintConcat, so the concat rewrite is tied to the same condition.
        instrumentation.addTransformer(TaintConcatTransformer.INSTANCE, true);
        concatInstrumented = true;
        TaintWarmup.warmScopeBranches();
      } else {
        log.info(
            "Taint bridge already loaded by {}; JDK string and process advice skipped",
            bridge.getClassLoader());
      }
      installed = true;
    } catch (Throwable t) {
      installFailure = t;
      log.warn("Taint instrumentation failed: {}", t.toString());
    }
  }

  private static boolean alreadyLoaded(Instrumentation instrumentation, String name) {
    for (Class<?> type : instrumentation.getAllLoadedClasses()) {
      if (name.equals(type.getName())) {
        return true;
      }
    }
    return false;
  }

  private static void appendBridge(Instrumentation instrumentation) throws Exception {
    File jar = File.createTempFile("weaver-taint-bridge-", ".jar");
    jar.deleteOnExit();
    ClassLoader loader = TaintInstrumentation.class.getClassLoader();
    JarOutputStream output = new JarOutputStream(new FileOutputStream(jar));
    try {
      byte[] buffer = new byte[4096];
      for (String resource : BRIDGE_RESOURCES) {
        InputStream input = loader.getResourceAsStream(resource);
        if (input == null) {
          throw new IllegalStateException("Missing taint bridge class: " + resource);
        }
        try {
          output.putNextEntry(new JarEntry(resource));
          int read;
          while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
          }
          output.closeEntry();
        } finally {
          input.close();
        }
      }
    } finally {
      output.close();
    }
    // Keep a strong reference rather than inlining it: the bootstrap loader reads the jar during
    // later class loading, so it must outlive the install. Closing it raises "ZipFile closed" on
    // some JVMs.
    bridgeJar = new JarFile(jar);
    instrumentation.appendToBootstrapClassLoaderSearch(bridgeJar);
  }
}
