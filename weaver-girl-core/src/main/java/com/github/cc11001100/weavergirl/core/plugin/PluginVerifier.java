package com.github.cc11001100.weavergirl.core.plugin;

import com.github.cc11001100.weavergirl.api.plugin.PluginMetadata;
import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Verifies plugin JAR integrity and metadata.
 *
 * <p>Checks:
 *
 * <ul>
 *   <li>Plugin metadata file presence and validity
 *   <li>SHA-256 checksum verification
 *   <li>Agent version compatibility
 *   <li>SPI declaration presence
 * </ul>
 *
 * @since 1.1.0
 */
public class PluginVerifier {

  private static final Logger log = LoggerFactory.getLogger(PluginVerifier.class);

  /** SPI service file path. */
  private static final String SPI_PATH =
      "META-INF/services/com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin";

  /** Verification result. */
  public static class VerificationResult {
    private final boolean valid;
    private final String error;
    private final PluginMetadata metadata;

    private VerificationResult(boolean valid, String error, PluginMetadata metadata) {
      this.valid = valid;
      this.error = error;
      this.metadata = metadata;
    }

    /** Whether the plugin passed verification. */
    public boolean isValid() {
      return valid;
    }

    /** Error message if invalid, null if valid. */
    public String getError() {
      return error;
    }

    /** Plugin metadata (null if metadata could not be read). */
    public PluginMetadata getMetadata() {
      return metadata;
    }

    public static VerificationResult ok(PluginMetadata metadata) {
      return new VerificationResult(true, null, metadata);
    }

    public static VerificationResult fail(String error) {
      return new VerificationResult(false, error, null);
    }

    public static VerificationResult fail(String error, PluginMetadata metadata) {
      return new VerificationResult(false, error, metadata);
    }
  }

  /**
   * Verify a plugin JAR file.
   *
   * @param jarPath path to the plugin JAR
   * @return verification result
   */
  public VerificationResult verify(String jarPath) {
    File jarFile = new File(jarPath);
    if (!jarFile.exists() || !jarFile.isFile()) {
      return VerificationResult.fail("JAR file not found: " + jarPath);
    }

    try (JarFile jar = new JarFile(jarFile)) {
      // 1. Check SPI declaration
      JarEntry spiEntry = jar.getJarEntry(SPI_PATH);
      if (spiEntry == null) {
        return VerificationResult.fail("Missing SPI declaration: " + SPI_PATH);
      }

      // 2. Read metadata (optional but recommended)
      PluginMetadata metadata = null;
      JarEntry metaEntry = jar.getJarEntry(PluginMetadata.METADATA_PATH);
      if (metaEntry != null) {
        try (InputStream is = jar.getInputStream(metaEntry)) {
          metadata = PluginMetadata.fromProperties(is);
        }
      } else {
        log.debug("[PluginVerifier] No metadata file in {}", jarPath);
      }

      // 3. Verify SHA-256 if metadata specifies one. The digest covers the jar entry
      // contents, not the file bytes, and leaves the metadata entry itself out: the
      // declared value lives there, so hashing the whole file could never match it.
      if (metadata != null
          && metadata.getExpectedSha256() != null
          && !metadata.getExpectedSha256().isEmpty()) {
        String actualSha256 = computeContentSha256(jar);
        if (!metadata.getExpectedSha256().equalsIgnoreCase(actualSha256)) {
          return VerificationResult.fail(
              "SHA-256 mismatch: expected "
                  + metadata.getExpectedSha256()
                  + " but got "
                  + actualSha256,
              metadata);
        }
        log.debug("[PluginVerifier] SHA-256 verified for {}", jarPath);
      }

      // 4. A plugin that bundles a class the agent already owns (core, the API, ByteBuddy) gets a
      //    second copy of that class instead of the shared one: its silent second registry, a
      //    split bridge, and a stale view of agent state. Refusing the jar here — before any of its
      //    classes load — is the honest answer, and the error names what to remove.
      java.util.List<String> bundled = bundledAgentClasses(jar);
      if (!bundled.isEmpty()) {
        return VerificationResult.fail(
            "Plugin bundles classes the agent already provides (remove them from the plugin jar): "
                + bundled,
            metadata);
      }

      return VerificationResult.ok(metadata);

    } catch (IOException e) {
      return VerificationResult.fail("Failed to read JAR: " + e.getMessage());
    }
  }

  /**
   * Package prefixes the agent owns, so a plugin jar that carries them is refused. The check is by
   * class file name, not by package, so the API/annotations are caught too (a plugin must never
   * bundle them: parent-first delegation keeps one shared copy, and a bundled copy defeats it).
   */
  static final String[] AGENT_OWNED_PREFIXES = {
    "com/github/cc11001100/weavergirl/core/",
    "com/github/cc11001100/weavergirl/api/",
    "com/github/cc11001100/weavergirl/annotation/",
    "net/bytebuddy/",
    "shaded/net/bytebuddy/",
    "org/objectweb/asm/"
  };

  /**
   * Class files in {@code jar} that the agent already owns, as dotted names, or an empty list. Only
   * top-level {@code .class} entries are considered; the plugin's own package is not one of the
   * prefixes, so a plugin that instruments similar names is unaffected.
   */
  static java.util.List<String> bundledAgentClasses(JarFile jar) {
    java.util.List<String> bundled = new ArrayList<>();
    Enumeration<JarEntry> entries = jar.entries();
    while (entries.hasMoreElements()) {
      JarEntry entry = entries.nextElement();
      String name = entry.getName();
      if (entry.isDirectory() || !name.endsWith(".class") || name.endsWith("module-info.class")) {
        continue;
      }
      for (String prefix : AGENT_OWNED_PREFIXES) {
        if (name.startsWith(prefix)) {
          bundled.add(name.substring(0, name.length() - ".class".length()).replace('/', '.'));
          break;
        }
      }
    }
    return bundled;
  }

  /**
   * SHA-256 of the jar's entry contents, excluding the metadata entry that declares the expected
   * value. Entries are fed in name order, each as its name, a zero byte, then its bytes, so two
   * jars with the same files in a different order still agree.
   */
  static String computeContentSha256(JarFile jar) throws IOException {
    List<String> names = new ArrayList<>();
    Enumeration<JarEntry> entries = jar.entries();
    while (entries.hasMoreElements()) {
      JarEntry entry = entries.nextElement();
      if (!entry.isDirectory() && !PluginMetadata.METADATA_PATH.equals(entry.getName())) {
        names.add(entry.getName());
      }
    }
    Collections.sort(names);
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] buffer = new byte[8192];
      for (String name : names) {
        digest.update(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        digest.update((byte) 0);
        try (InputStream is = jar.getInputStream(jar.getJarEntry(name))) {
          int read;
          while ((read = is.read(buffer)) != -1) {
            digest.update(buffer, 0, read);
          }
        }
      }
      return bytesToHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new RuntimeException("SHA-256 computation failed", e);
    }
  }

  /**
   * Compute SHA-256 hash of a file.
   *
   * @param file the file to hash
   * @return lowercase hex string of the SHA-256 digest
   */
  public static String computeSha256(File file) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      try (InputStream is = new FileInputStream(file)) {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = is.read(buffer)) != -1) {
          digest.update(buffer, 0, read);
        }
      }
      return bytesToHex(digest.digest());
    } catch (NoSuchAlgorithmException | IOException e) {
      throw new RuntimeException("SHA-256 computation failed", e);
    }
  }

  private static String bytesToHex(byte[] bytes) {
    StringBuilder sb = new StringBuilder(bytes.length * 2);
    for (byte b : bytes) {
      sb.append(String.format("%02x", b));
    }
    return sb.toString();
  }
}
