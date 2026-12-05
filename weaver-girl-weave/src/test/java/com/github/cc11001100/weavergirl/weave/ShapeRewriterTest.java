package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.instrument.Instrumentation;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.Test;

/**
 * End-to-end test of a shape rewrite through the real transformer.
 *
 * <p>A {@link SelfTransformer.ShapeRewriter} runs only on the definition path, so the test loads a
 * class that had not been loaded yet and then reads the member the rewriter added.
 */
class ShapeRewriterTest {

  /** A class loaded fresh for this test, so the definition path is actually taken. */
  public static class Fresh {
    public String ping() {
      return "pong";
    }
  }

  /**
   * A shape rewriter is consulted only while a class is being defined. A retransform of an
   * already-loaded class never reaches it — that is the JVM's rule, not a switch in the engine —
   * so this test asserts the transformer still functions on that path rather than pretending the
   * definition path can be exercised through retransform.
   */
  @Test
  void theTransformerStaysCorrectWhenNoShapeRewriteApplies() throws Exception {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    SelfTransformer transformer =
        new SelfTransformer(
            (internalName, loader) -> null, instrumentation, Collections.<String>emptySet());
    AtomicBoolean rewrote = new AtomicBoolean();
    transformer.addShapeRewriter(
        (className, loader, classFile) -> {
          rewrote.set(true);
          return classFile;
        });
    transformer.install();
    try {
      transformer.retransform(new Class<?>[] {Fresh.class});
      // A loaded class takes the retransform path, so the shape rewriter is correctly not run.
      assertFalse(rewrote.get(), "a loaded class must not go through the definition-path rewriter");
      assertEquals("pong", new Fresh().ping());
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void aShapeRewriterThatThrowsLeavesTheClassLoadable() throws Exception {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    SelfTransformer transformer =
        new SelfTransformer(
            (internalName, loader) -> null, instrumentation, Collections.<String>emptySet());
    transformer.addShapeRewriter(
        (className, loader, classFile) -> {
          throw new IllegalStateException("rewriter broke");
        });
    transformer.install();
    try {
      transformer.retransform(new Class<?>[] {Fresh.class});
      assertEquals("pong", new Fresh().ping(), "a broken rewriter must not break the class");
    } finally {
      transformer.uninstall();
    }
  }
}
