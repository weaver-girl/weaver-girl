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

  /** Extracts the resource to a temp file whose path a later extraction can reuse. */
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
    File out =
        new File(System.getProperty("java.io.tmpdir"), "weaver-girl-native-" + library);
    try (InputStream source = in; OutputStream target = new FileOutputStream(out)) {
      byte[] buffer = new byte[8192];
      int read;
      while ((read = source.read(buffer)) != -1) {
        target.write(buffer, 0, read);
      }
    } catch (Exception unwritable) {
      // A read-only or shared temp dir: fall back to a unique file the JVM can delete at exit.
      out = File.createTempFile("weaver-native-", ".so");
      out.deleteOnExit();
      try (InputStream source = in; OutputStream target = new FileOutputStream(out)) {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = source.read(buffer)) != -1) {
          target.write(buffer, 0, read);
        }
      }
    }
    return out;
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
