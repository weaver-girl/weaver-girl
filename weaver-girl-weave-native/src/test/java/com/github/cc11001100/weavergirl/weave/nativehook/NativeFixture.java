package com.github.cc11001100.weavergirl.weave.nativehook;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Compiles a tiny JNI fixture library for the host, so a test can drive a real library native.
 *
 * <p>The fixture is a class with one {@code native} method and a matching JNI symbol. That is the
 * shape the native hook layer is for: a method that is bound by the JVM's JNI resolution, which
 * happens after the bridge loaded, so the dispatcher gets in front of it.
 */
final class NativeFixture {

  private final File library;

  private NativeFixture(File library) {
    this.library = library;
  }

  File library() {
    return library;
  }

  /**
   * Builds the fixture, or returns null when the host cannot (no compiler or no JDK headers).
   *
   * @return the fixture, or null
   */
  static NativeFixture build() {
    try {
      String javaHome = System.getProperty("java.home");
      File include = new File(javaHome, "include");
      File linuxInclude = new File(include, "linux");
      if (!include.isDirectory() || !linuxInclude.isDirectory()) {
        return null;
      }
      File dir = Files.createTempDirectory("weaver-native-fixture").toFile();
      dir.deleteOnExit();
      File source = new File(dir, "fixture.c");
      String c =
          "#include <jni.h>\n"
              + "JNIEXPORT jint JNICALL Java_"
              + jniName("com.github.cc11001100.weavergirl.weave.nativehook.NativeFixture$NativeFixtureHost.add")
              + "(JNIEnv *env, jclass cls, jint a, jint b) {\n"
              + "  return a + b;\n"
              + "}\n";
      Files.write(source.toPath(), c.getBytes(StandardCharsets.UTF_8));
      File out = new File(dir, "libfixture.so");
      Process process =
          new ProcessBuilder(
                  "gcc", "-shared", "-fPIC", "-O2", "-o", out.getAbsolutePath(),
                  source.getAbsolutePath(),
                  "-I" + include.getAbsolutePath(), "-I" + linuxInclude.getAbsolutePath())
              .redirectErrorStream(true)
              .start();
      // readAllBytes() is a JDK 9+ API; the project compiles tests against the JDK 8 surface,
      // so read the stream by hand.
      java.io.ByteArrayOutputStream collected = new java.io.ByteArrayOutputStream();
      java.io.InputStream in = process.getInputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        collected.write(buffer, 0, read);
      }
      if (process.waitFor() != 0) {
        return null;
      }
      out.deleteOnExit();
      return new NativeFixture(out);
    } catch (IOException | InterruptedException unavailable) {
      return null;
    }
  }

  /** The JNI symbol for a dotted class/method: underscores escape first, then separators. */
  private static String jniName(String dotted) {
    return dotted.replace("_", "_1").replace(".", "_").replace("$", "_00024");
  }

  /** A class with one native method, loaded by {@link #load()}. */
  public static final class NativeFixtureHost {
    public static native int add(int a, int b);
  }

  /**
   * Loads the fixture into {@link NativeFixtureHost}.
   *
   * @param fixture the built fixture
   */
  void load() {
    System.load(library.getAbsolutePath());
  }
}
