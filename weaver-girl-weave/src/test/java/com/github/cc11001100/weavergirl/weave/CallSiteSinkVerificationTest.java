package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.api.taint.TaintBridge;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * R2 regression: a call-site check must not make a class fail verification.
 *
 * <p>The reported failure was a {@code VerifyError} ("Bad type on operand stack") in a class's
 * static initializer whose argument to a {@code invokestatic} was a primitive, after a call-site
 * plan was woven. The verifier rejects a parked argument restored with the wrong opcode, and a
 * frame rebuilt from the verifier-visible type instead of the declared type. These tests load the
 * woven bytes in a fresh loader, so a bad transformation fails here as a real {@link VerifyError}.
 */
class CallSiteSinkVerificationTest {

  private TaintBridge.SinkObserver observer;
  private final List<String> findings = new ArrayList<>();

  @AfterEach
  void removeObserver() {
    if (observer != null) {
      TaintBridge.removeObserver(observer);
      observer = null;
    }
    Taint.closeScope();
  }

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        CallSiteSinkVerificationTest.class.getClassLoader().getResourceAsStream(resource)) {
      assertNotNull(in, "test class bytes must be on the classpath: " + resource);
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    }
  }

  private static Class<?> load(String className, byte[] bytes) throws Exception {
    ClassLoader loader =
        new ClassLoader(CallSiteSinkVerificationTest.class.getClassLoader()) {
          @Override
          protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals(className)) {
              Class<?> loaded = findLoadedClass(name);
              if (loaded == null) {
                loaded = defineClass(name, bytes, 0, bytes.length);
              }
              if (resolve) {
                resolveClass(loaded);
              }
              return loaded;
            }
            return super.loadClass(name, resolve);
          }
        };
    return loader.loadClass(className);
  }

  private static CallSiteSinkWeaver.Plan planAll(String owner, String name) {
    return new CallSiteSinkWeaver.Plan(owner, name, null, "probe-call", null);
  }

  /**
   * A wide primitive argument at a static call site inside {@code <clinit>} must survive the weave.
   * Before the fix, parking restored the argument with a reference load and the class failed to
   * verify at load time.
   */
  @Test
  void aWideArgumentInAStaticInitializerVerifies() throws Exception {
    byte[] woven =
        CallSiteSinkWeaver.weave(
            classBytes(appfixture.StaticInitHost.class),
            Collections.singletonList(new CallSiteSinkWeaver.Target(null, null)),
            Collections.singletonList(planAll("java/lang/String", "valueOf")));
    Class<?> host = load("appfixture.StaticInitHost", woven);
    String initialised = (String) host.getMethod("initialised").invoke(null);
    assertTrue(
        initialised != null && initialised.startsWith("42"),
        "the static initializer must have run: " + initialised);
  }

  /** A call site inside a branch and inside a catch handler must also verify. */
  @Test
  void callSitesInBranchesAndCatchHandlersVerify() throws Exception {
    byte[] woven =
        CallSiteSinkWeaver.weave(
            classBytes(appfixture.StaticInitHost.class),
            Collections.singletonList(new CallSiteSinkWeaver.Target(null, null)),
            Collections.singletonList(planAll("java/lang/String", "valueOf")));
    Class<?> host = load("appfixture.StaticInitHost", woven);
    Object instance = host.getDeclaredConstructor().newInstance();
    assertEquals(4, (int) host.getMethod("callInBranch", String.class).invoke(instance, "abcd"));
    assertEquals("x", host.getMethod("callInCatch", String.class).invoke(instance, "x"));
  }

  /** The check still fires after the fix: a tainted argument at the site reaches the sink. */
  @Test
  void theCheckStillFiresAfterVerification() throws Exception {
    findings.clear();
    observer =
        (source, sinkKind, argument, start, end) -> {
          if ("probe-call".equals(sinkKind)) {
            findings.add(sinkKind + ":" + source);
          }
        };
    TaintBridge.addObserver(observer);
    Taint.openScope();
    byte[] woven =
        CallSiteSinkWeaver.weave(
            classBytes(appfixture.StaticInitHost.class),
            Collections.singletonList(new CallSiteSinkWeaver.Target(null, null)),
            Collections.singletonList(planAll("java/lang/String", "valueOf")));
    Class<?> host = load("appfixture.StaticInitHost", woven);
    Object instance = host.getDeclaredConstructor().newInstance();
    String tainted = "boom";
    Taint.tag(tainted, "http.parameter:q");
    assertEquals(4, (int) host.getMethod("callInBranch", String.class).invoke(instance, tainted));
    assertTrue(findings.stream().anyMatch(f -> f.endsWith("http.parameter:q")), findings + "");
  }
}
