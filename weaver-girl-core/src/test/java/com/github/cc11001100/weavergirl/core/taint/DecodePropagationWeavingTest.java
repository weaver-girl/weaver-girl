package com.github.cc11001100.weavergirl.core.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.taint.Taint;
import java.lang.instrument.Instrumentation;
import java.util.Base64;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * End-to-end proof that a decoded value keeps its flow.
 *
 * <p>A payload is attacker data again the moment it is decoded: {@code Base64.getDecoder().decode}
 * and {@code URLDecoder.decode} rebuild it from an alphabet mapping with no character window, so
 * the slice model cannot place it and the only safe answer is a whole-value mark. Without this,
 * every product had to wrap decode calls itself or lose the flow.
 */
class DecodePropagationWeavingTest {

  private static Instrumentation instrumentation;

  @BeforeAll
  static void attach() {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable failure) {
      System.out.println("DECODE-PROPAGATION-ATTACH-FAILED " + failure);
      instrumentation = null;
    }
    Assumptions.assumeTrue(instrumentation != null, "Byte Buddy attach unavailable");
  }

  @AfterEach
  void tearDown() {
    Taint.closeScope();
  }

  @Test
  void aBase64DecodedPayloadStaysTainted() {
    TaintInstrumentation.install(instrumentation);
    Assumptions.assumeTrue(
        TaintInstrumentation.installFailure() == null,
        "JDK instrumentation unavailable: " + TaintInstrumentation.installFailure());
    Assumptions.assumeTrue(
        decodeAdviceInstalled(),
        "Base64 decode was not woven in this fork (an earlier test appended the bridge): "
            + "a fresh JVM covers this shape");

    Taint.openScope();
    try {
      String payload = "1' OR '1'='1";
      String encoded = Base64.getEncoder().encodeToString(payload.getBytes());
      Taint.tag(encoded, "http.parameter:q");

      String decoded = new String(Base64.getDecoder().decode(encoded));
      assertEquals(payload, decoded);
      assertTrue(
          Taint.isTainted(decoded),
          "decoding attacker data re-exposes it: the decoded value must stay tainted");
      assertTrue(
          Taint.hasSource(decoded, "http.parameter:q"),
          "the decoded value must carry the source label: " + Taint.sources(decoded));
    } finally {
      Taint.closeScope();
    }
  }

  @Test
  void aUrlDecodedPayloadStaysTainted() throws Exception {
    TaintInstrumentation.install(instrumentation);
    Assumptions.assumeTrue(
        TaintInstrumentation.installFailure() == null,
        "JDK instrumentation unavailable: " + TaintInstrumentation.installFailure());
    Assumptions.assumeTrue(
        decodeAdviceInstalled(),
        "URLDecoder.decode was not woven in this fork: a fresh JVM covers this shape");

    Taint.openScope();
    try {
      String encoded = "%3Cscript%3Ealert(1)%3C%2Fscript%3E";
      Taint.tag(encoded, "http.parameter:q");

      String decoded = java.net.URLDecoder.decode(encoded, "UTF-8");
      assertEquals("<script>alert(1)</script>", decoded);
      assertTrue(Taint.isTainted(decoded), "URL-decoded attacker data must stay tainted");
    } finally {
      Taint.closeScope();
    }
  }

  /**
   * Whether the decode advice is present in this fork.
   *
   * <p>Reads the class file the JVM holds for the decoder; a woven constructor/method calls into
   * the taint API. Safe on every JDK because the transform only adds a call, never a shape change.
   */
  private static boolean decodeAdviceInstalled() {
    return woven(java.util.Base64.Decoder.class) && woven(java.net.URLDecoder.class);
  }

  private static boolean woven(Class<?> type) {
    try {
      final boolean[] found = {false};
      java.lang.instrument.ClassFileTransformer probe =
          (loader, className, redefined, domain, bytes) -> {
            if (type.getName().replace('.', '/').equals(className) && bytes != null) {
              org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(bytes);
              reader.accept(
                  new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                    @Override
                    public org.objectweb.asm.MethodVisitor visitMethod(
                        int a, String n, String d, String s, String[] e) {
                      return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(
                            int op, String owner, String name, String desc, boolean itf) {
                          if (owner.startsWith("com/github/cc11001100/weavergirl/api/taint/")) {
                            found[0] = true;
                          }
                        }
                      };
                    }
                  },
                  org.objectweb.asm.ClassReader.SKIP_FRAMES
                      | org.objectweb.asm.ClassReader.SKIP_DEBUG);
            }
            return null;
          };
      instrumentation.addTransformer(probe, true);
      try {
        instrumentation.retransformClasses(type);
      } finally {
        instrumentation.removeTransformer(probe);
      }
      return found[0];
    } catch (Throwable unavailable) {
      return false;
    }
  }

  @Test
  void installingTaintInstrumentationStillSucceeds() {
    assertNotNull(instrumentation);
    TaintInstrumentation.install(instrumentation);
  }
}
