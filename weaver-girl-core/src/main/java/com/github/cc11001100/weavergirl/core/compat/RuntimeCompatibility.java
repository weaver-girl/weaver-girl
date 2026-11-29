package com.github.cc11001100.weavergirl.core.compat;

import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Detects runtime environment capabilities for compatibility-aware behavior.
 *
 * <p>Checks for:
 *
 * <ul>
 *   <li>Java version and features (Virtual Threads, sealed classes, etc.)
 *   <li>Framework presence (Spring Boot, Quarkus, Micronaut)
 *   <li>Reactive stack (WebFlux, Reactor)
 *   <li>GraalVM Native Image
 * </ul>
 *
 * @since 1.1.0
 */
public final class RuntimeCompatibility {

  private static final Logger log = LoggerFactory.getLogger(RuntimeCompatibility.class);

  private static final Map<String, Boolean> CAPABILITIES = new LinkedHashMap<>();
  private static final Map<String, String> FRAMEWORK_VERSIONS = new LinkedHashMap<>();

  static {
    detectAll();
  }

  private RuntimeCompatibility() {}

  private static void detectAll() {
    // Java version
    String javaVersion = System.getProperty("java.version", "unknown");
    String javaSpec = System.getProperty("java.specification.version", "1.8");
    int majorVersion = parseMajorVersion(javaSpec);
    CAPABILITIES.put("java.version." + majorVersion, true);
    FRAMEWORK_VERSIONS.put("java", javaVersion);

    // JVM vendor / implementation. This is what a multi-vendor compatibility test reads to
    // confirm the agent started under Zulu, Corretto, Temurin, OpenJ9, GraalVM, etc., and it lets
    // a plugin avoid vendor-specific assumptions (e.g. OpenJ9's class sharing).
    String vmName = System.getProperty("java.vm.name", "unknown");
    String vmVersion = System.getProperty("java.vm.version", "unknown");
    // java.vendor, not java.vm.name, distinguishes the distributions: Zulu, Corretto, Temurin and
    // system OpenJDK all report java.vm.name "OpenJDK 64-Bit Server VM". Only the vendor string
    // ("Azul Systems, Inc.", "Amazon.com Inc.", "Eclipse Adoptium", "Ubuntu") tells them apart.
    String vendor = System.getProperty("java.vendor", "unknown");
    FRAMEWORK_VERSIONS.put("jvm", vmName);
    FRAMEWORK_VERSIONS.put("jvm.version", vmVersion);
    FRAMEWORK_VERSIONS.put("jvm.vendor", vendor);
    CAPABILITIES.put("jvm.openj9", vmName.contains("OpenJ9") || vmName.contains("J9")
        || vendor.contains("IBM"));
    CAPABILITIES.put("jvm.graalvm", vmName.contains("GraalVM") || vendor.contains("GraalVM"));
    CAPABILITIES.put("jvm.hotspot", vmName.contains("HotSpot") || vmName.contains("OpenJDK 64-Bit"));
    CAPABILITIES.put("jvm.vendor.zulu", vendor.contains("Azul"));
    CAPABILITIES.put("jvm.vendor.corretto", vendor.contains("Amazon"));
    CAPABILITIES.put("jvm.vendor.temurin", vendor.contains("Adoptium") || vendor.contains("Temurin"));

    // Virtual Threads (Java 21+)
    CAPABILITIES.put("virtual-threads", majorVersion >= 21);

    // Sealed classes (Java 17+)
    CAPABILITIES.put("sealed-classes", majorVersion >= 17);

    // Record classes (Java 16+)
    CAPABILITIES.put("record-classes", majorVersion >= 16);

    // GraalVM Native Image
    boolean isNativeImage = System.getProperty("org.graalvm.nativeimage.imagecode") != null;
    CAPABILITIES.put("graalvm-native", isNativeImage);
    if (isNativeImage) {
      log.info("[Compat] Running in GraalVM Native Image mode — bytecode instrumentation limited");
    }

    // Framework detection
    detectFramework("Spring Boot", "org.springframework.boot.SpringBootVersion");
    detectFramework("Spring Framework", "org.springframework.core.SpringVersion");
    detectFramework("Quarkus", "io.quarkus.runtime.Quarkus");
    detectFramework("Micronaut", "io.micronaut.core.version.VersionUtils");
    detectFramework("Reactor", "reactor.core.publisher.Flux");
    detectFramework("WebFlux", "org.springframework.web.reactive.DispatcherHandler");
    detectFramework("gRPC", "io.grpc.Version");
    detectFramework("Kafka Client", "org.apache.kafka.common.utils.Utils");
    detectFramework("Redis (Jedis)", "redis.clients.jedis.Jedis");
    detectFramework("MongoDB Driver", "com.mongodb.MongoClientSettings");

    log.info(
        "[Compat] Runtime: Java {} (spec={}), capabilities={}",
        javaVersion,
        javaSpec,
        CAPABILITIES);
  }

  private static void detectFramework(String name, String className) {
    try {
      Class<?> clazz = Class.forName(className);
      CAPABILITIES.put(name.toLowerCase().replace(' ', '-'), true);
      // Try to get version
      try {
        if (name.equals("Spring Boot")) {
          String ver = (String) clazz.getMethod("getVersion").invoke(null);
          FRAMEWORK_VERSIONS.put(name, ver);
        } else if (name.equals("Spring Framework")) {
          String ver = (String) clazz.getMethod("getVersion").invoke(null);
          FRAMEWORK_VERSIONS.put(name, ver);
        }
      } catch (Exception ignored) {
        // Version not available
      }
      log.debug("[Compat] {} detected", name);
    } catch (ClassNotFoundException e) {
      CAPABILITIES.put(name.toLowerCase().replace(' ', '-'), false);
    }
  }

  private static int parseMajorVersion(String spec) {
    try {
      if (spec.startsWith("1.")) {
        return Integer.parseInt(spec.substring(2));
      }
      return Integer.parseInt(spec);
    } catch (NumberFormatException e) {
      return 8; // assume minimum
    }
  }

  // ===== Public API =====

  /**
   * Check if a specific capability is available.
   *
   * @param capability the capability name (e.g. "virtual-threads", "spring-boot")
   * @return true if available
   */
  public static boolean hasCapability(String capability) {
    return CAPABILITIES.getOrDefault(capability, false);
  }

  /** Check if Virtual Threads are available (Java 21+). */
  public static boolean hasVirtualThreads() {
    return hasCapability("virtual-threads");
  }

  /** Check if running in GraalVM Native Image mode. */
  public static boolean isNativeImage() {
    return hasCapability("graalvm-native");
  }

  /** The JVM implementation name (e.g. {@code OpenJDK 64-Bit Server VM}, Eclipse OpenJ9). */
  public static String getJvmName() {
    return FRAMEWORK_VERSIONS.getOrDefault("jvm", "unknown");
  }

  /** The JVM implementation version. */
  public static String getJvmVersion() {
    return FRAMEWORK_VERSIONS.getOrDefault("jvm.version", "unknown");
  }

  /** The JDK vendor string (e.g. Azul Systems, Amazon.com Inc., Eclipse Adoptium, Ubuntu). */
  public static String getJvmVendor() {
    return FRAMEWORK_VERSIONS.getOrDefault("jvm.vendor", "unknown");
  }

  /** Whether this JVM is Eclipse OpenJ9 (IBM's VM). */
  public static boolean isOpenJ9() {
    return hasCapability("jvm.openj9");
  }

  /** Whether this JVM is GraalVM (JIT or native). */
  public static boolean isGraalVm() {
    return hasCapability("jvm.graalvm") || isNativeImage();
  }

  /** Check if Spring Boot is present. */
  public static boolean hasSpringBoot() {
    return hasCapability("spring-boot");
  }

  /** Check if reactive stack (Reactor/WebFlux) is present. */
  public static boolean hasReactiveStack() {
    return hasCapability("reactor") || hasCapability("webflux");
  }

  /** Get the Java major version. */
  public static int getJavaMajorVersion() {
    String spec = System.getProperty("java.specification.version", "1.8");
    return parseMajorVersion(spec);
  }

  /** Get all detected capabilities. */
  public static Map<String, Boolean> getAllCapabilities() {
    return Collections.unmodifiableMap(new LinkedHashMap<>(CAPABILITIES));
  }

  /** Get detected framework versions. */
  public static Map<String, String> getFrameworkVersions() {
    return Collections.unmodifiableMap(new LinkedHashMap<>(FRAMEWORK_VERSIONS));
  }

  /** Generate a compatibility summary for logging. */
  public static String getSummary() {
    StringBuilder sb = new StringBuilder();
    sb.append("Runtime Compatibility:\n");
    sb.append("  Java: ").append(FRAMEWORK_VERSIONS.get("java")).append("\n");
    sb.append("  JVM: ").append(getJvmName()).append(" (").append(getJvmVersion())
        .append(", ").append(getJvmVendor()).append(")\n");
    sb.append("  Virtual Threads: ").append(hasVirtualThreads()).append("\n");
    sb.append("  GraalVM Native: ").append(isNativeImage()).append("\n");

    for (Map.Entry<String, Boolean> entry : CAPABILITIES.entrySet()) {
      if (!entry.getKey().startsWith("java.") && entry.getValue()) {
        sb.append("  ").append(entry.getKey()).append(": present\n");
      }
    }
    return sb.toString();
  }
}
