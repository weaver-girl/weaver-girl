package com.github.cc11001100.weavergirl.weave.nativehook;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * Loads the JVMTI + libffi bridge that makes native methods observable, and reports whether it is
 * available in this JVM.
 *
 * <p>The C bridge lives in {@code weaver-girl-weave-native} (source, and a prebuilt shared library
 * for the platforms the release ships). It is loaded here by extracting the right resource from the
 * classpath to a file — the JVM has no way to load a library from inside a jar.
 *
 * <p>Loading the library runs its {@code JNI_OnLoad}, which turns on the {@code NativeMethodBind}
 * event and starts replacing bound native entries. {@link #isSupported()} therefore means "a
 * dispatcher is in the path of every native method bound from now on".
 *
 * <p>On a platform with no shipped library, or a JVM without JVMTI, {@link #isSupported()} is false
 * and {@link NativeHookActivator} leaves the layer off; everything else in the agent keeps working.
 *
 * @since 1.0.0
 */
public final class NativeBridge {

  private static final String RESOURCE_DIR = "/com/github/cc11001100/weavergirl/weave/nativehook/lib/";

  private static volatile Boolean supported;
  private static volatile boolean loaded;

  private NativeBridge() {}

  /**
   * Whether this JVM can intercept native methods at the entry level.
   *
   * @return true when the bridge loaded and JVMTI reported success
   */
  public static boolean isSupported() {
    if (supported != null) {
      return supported;
    }
    synchronized (NativeBridge.class) {
      if (supported == null) {
        supported = load() && isSupported0();
      }
      return supported;
    }
  }

  /** Tells the bridge whether to run its dispatchers; false makes every native call cheap. */
  public static void setDisabled(boolean disabled) {
    if (isSupported()) {
      setDisabled0(disabled);
    }
  }

  /**
   * Loads the platform library from the classpath, once.
   *
   * @return true when the JNI methods are callable
   */
  public static boolean load() {
    if (loaded) {
      return true;
    }
    synchronized (NativeBridge.class) {
      if (loaded) {
        return true;
      }
      String library = platformLibraryName();
      if (library == null) {
        return false;
      }
      try {
        File extracted = extract(library);
        System.load(extracted.getAbsolutePath());
        loaded = true;
        return true;
      } catch (Throwable unavailable) {
        return false;
      }
    }
  }

  /**
   * The library name for this OS and architecture, or null when the combination is not shipped.
   *
   * @return the file name, or null
   */
  static String platformLibraryName() {
    String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
    String base = null;
    if (os.contains("linux") && (arch.equals("amd64") || arch.equals("x86_64"))) {
      base = "libweaver_native_hook-linux-x86_64.so";
    } else if (os.contains("linux") && (arch.equals("aarch64") || arch.equals("arm64"))) {
      base = "libweaver_native_hook-linux-aarch64.so";
    }
    return base;
  }

  /**
   * Extracts the resource and loads it from a path that names the bytes it holds.
   *
   * <p>The path used to be a fixed {@code /tmp/weaver-girl-native-<name>.so}. Two JVMs on one
   * machine (a parallel test run, a redeploy, two agents) then wrote the same file: the loser mapped
   * a library that another process was rewriting, and the VM segfaulted inside the next native
   * call it made — measured as an intermittent {@code SIGSEGV} in
   * {@code UnixFileSystem.createDirectory0} and {@code inotifyRmWatch}, 2 crashes in 8 runs while
   * a build was running in another session. Naming the file after its content means every JVM
   * maps exactly the bytes it extracted, and the same bytes are reused on later starts.
   */
  private static File extract(String library) throws Exception {
    // The agent runs inside an isolated child-first loader, so this class's own loader is the one
    // that can see the library packaged in the agent jar; ask it, not a hard-coded path.
    InputStream in = NativeBridge.class.getResourceAsStream(RESOURCE_DIR + library);
    if (in == null) {
      in = NativeBridge.class.getClassLoader().getResourceAsStream(RESOURCE_DIR.substring(1) + library);
    }
    if (in == null) {
      throw new java.io.FileNotFoundException("no native bridge resource " + RESOURCE_DIR + library);
    }
    // Read the bytes once: the name depends on them, and the file must hold exactly those bytes.
    byte[] bytes = readAll(in);
    String digest;
    try {
      java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
      digest = fingerprint(sha.digest(bytes));
    } catch (java.security.NoSuchAlgorithmException unavailable) {
      // SHA-256 is mandatory on every JVM; fall back to a length+identity that is still per-build.
      digest = bytes.length + "-" + System.identityHashCode(bytes);
    }
    String base = "weaver-girl-native-" + digest + "-" + library;
    File out = new File(System.getProperty("java.io.tmpdir"), base);
    if (out.isFile() && out.length() == bytes.length) {
      return out; // a previous start extracted exactly these bytes
    }
    // Write to a private file first, then move it into place: a reader never sees a partial copy.
    File staged = File.createTempFile("weaver-native-", ".so");
    staged.deleteOnExit();
    try (OutputStream target = new FileOutputStream(staged)) {
      target.write(bytes);
    }
    if (!staged.renameTo(out) && !out.isFile()) {
      // Rename can lose a race with another JVM doing the same thing; an existing copy of the same
      // bytes is exactly what this call wanted.
      throw new java.io.IOException("cannot publish native bridge to " + out);
    }
    return out;
  }

  /** The first 16 hex characters of a digest: enough to separate builds, short enough for a name. */
  private static String fingerprint(byte[] digest) {
    StringBuilder out = new StringBuilder(16);
    for (int i = 0; i < digest.length && out.length() < 16; i++) {
      int value = digest[i] & 0xFF;
      if (value < 16) {
        out.append('0');
      }
      out.append(Integer.toHexString(value));
    }
    return out.toString();
  }

  /** Reads a stream fully; small resources only (the native bridge is tens of kilobytes). */
  private static byte[] readAll(InputStream in) throws java.io.IOException {
    try (InputStream source = in) {
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(65536);
      byte[] buffer = new byte[8192];
      int read;
      while ((read = source.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    }
  }

  private static native boolean isSupported0();

  private static native void setDisabled0(boolean disabled);

  /**
   * Tells the bridge a method is wanted, so its {@code NativeMethodBind} callback replaces that
   * method's entry. Only registered methods are ever wrapped — arbitrary JDK natives (some are
   * called by the VM directly, inside call paths that cannot run JNI) are left untouched.
   *
   * @param ownerInternalName the internal name
   * @param methodName the method name
   * @param descriptor the JVM descriptor, or "" when any overload is wanted
   */
  static native void addRule(String ownerInternalName, String methodName, String descriptor);

  /** Drops every rule; methods already wrapped keep their dispatcher. */
  static native void clearRules();

  /**
   * Registers a method with the bridge so its bind is intercepted, if the bridge is active.
   *
   * @param ownerInternalName the internal name
   * @param methodName the method name
   * @param descriptor the JVM descriptor, or "" for any overload
   */
  public static void register(String ownerInternalName, String methodName, String descriptor) {
    if (load()) {
      addRule(ownerInternalName, methodName, descriptor == null ? "" : descriptor);
    }
  }

  /** Drops every rule the bridge knows about. */
  public static void clear() {
    if (load()) {
      clearRules();
    }
  }
}
