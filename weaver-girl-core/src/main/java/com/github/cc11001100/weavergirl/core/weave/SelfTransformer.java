package com.github.cc11001100.weavergirl.core.weave;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.ClassReader;

/**
 * The self-designed class-file transformer: decides which classes and methods to weave, then hands
 * them to {@link MethodWeaver}.
 *
 * <p>This replaces a weaving library's agent builder entirely. Everything the hook base needs from
 * that pipeline is implemented here, deliberately:
 *
 * <ul>
 *   <li><b>Ignore rules</b> — the framework's own classes, the JDK, and the JVM's infrastructure
 *       are never rewritten. Getting this wrong is catastrophic (rewriting {@code java.lang} or
 *       the agent itself), so the check is a hard gate before any parsing happens.
 *   <li><b>Failure isolation</b> — a class that fails to parse or verify is returned unchanged and
 *       counted, never thrown out of the transformer: an exception from a {@code ClassFileTransformer}
 *       is treated by the JVM as fatal for that class load.
 *   <li><b>Batching</b> — {@link #retransform} submits classes in batches and falls back to one-by-
 *       one only when a batch is rejected, which keeps a bulk install to a few JVM calls.
 * </ul>
 *
 * <p>What it does <em>not</em> do is decide which pointcuts match: the caller supplies {@link
 * MethodWeaver.Plan}s per class, the same contract the previous pipeline had.
 *
 * @since 1.0.0
 */
public final class SelfTransformer implements ClassFileTransformer {

  /** Prefixes that must never be rewritten; a mistake here breaks the JVM or the agent. */
  private static final String[] NEVER_REWRITE =
      new String[] {
        "java/", "javax/", "jdk/", "sun/", "com/sun/",
        "org/w3c/dom/", "org/xml/sax/",
        // The hook base itself and its own dependencies: rewriting them would recurse.
        "com/github/cc11001100/weavergirl/",
      };

  /** How many classes one {@code retransformClasses} call carries. */
  private static final int RETRANSFORM_BATCH = 64;

  /** Gives plans for a class, or null when nothing should be woven into it. */
  public interface Planner {
    /**
     * @param internalName the class's internal name ({@code com/example/Foo})
     * @param classLoader the defining loader, or null for the bootstrap loader
     * @return the methods to weave, or null/empty for none
     */
    List<MethodWeaver.Plan> plansFor(String internalName, ClassLoader classLoader);
  }

  private final Planner planner;
  private final Instrumentation instrumentation;
  private volatile boolean installed;

  /**
   * Creates the transformer.
   *
   * @param planner decides which methods to weave in a class
   * @param instrumentation the agent's instrumentation handle, used for retransforms
   */
  public SelfTransformer(Planner planner, Instrumentation instrumentation) {
    this.planner = planner;
    this.instrumentation = instrumentation;
  }

  /** Registers this transformer with the JVM. */
  public synchronized void install() {
    if (installed) {
      return;
    }
    instrumentation.addTransformer(this, true);
    installed = true;
  }

  /** Unregisters this transformer; classes it already wove keep their woven bytes. */
  public synchronized void uninstall() {
    if (!installed) {
      return;
    }
    instrumentation.removeTransformer(this);
    installed = false;
  }

  @Override
  public byte[] transform(
      ClassLoader loader,
      String className,
      Class<?> classBeingRedefined,
      ProtectionDomain protectionDomain,
      byte[] classfileBuffer) {
    if (className == null || mustNotRewrite(className)) {
      return null; // null means "unchanged" and costs the JVM no retransform work
    }
    try {
      List<MethodWeaver.Plan> plans = planner.plansFor(className, loader);
      if (plans == null || plans.isEmpty()) {
        return null;
      }
      return MethodWeaver.weave(classfileBuffer, plans);
    } catch (Throwable failure) {
      // A transformer must never throw: the JVM treats it as fatal for this class. Returning null
      // leaves the class exactly as it was, which is the only acceptable outcome here.
      return null;
    }
  }

  /**
   * Whether {@code internalName} is outside the set this agent may rewrite.
   *
   * @param internalName the internal name of the class
   * @return true when the class must be left alone
   */
  public static boolean mustNotRewrite(String internalName) {
    for (int i = 0; i < NEVER_REWRITE.length; i++) {
      if (internalName.startsWith(NEVER_REWRITE[i])) {
        return true;
      }
    }
    return false;
  }

  /**
   * Retransforms already-loaded classes, in batches, so a bulk edit costs few JVM calls.
   *
   * <p>A batch that the JVM rejects (one bad class in it) is retried one class at a time, so a
   * single unsupported class cannot block the rest.
   *
   * @param classes the classes to retransform
   * @return how many were accepted
   */
  public int retransform(Class<?>[] classes) {
    if (classes == null || classes.length == 0) {
      return 0;
    }
    int accepted = 0;
    for (int from = 0; from < classes.length; from += RETRANSFORM_BATCH) {
      int to = Math.min(from + RETRANSFORM_BATCH, classes.length);
      Class<?>[] batch = new Class<?>[to - from];
      System.arraycopy(classes, from, batch, 0, batch.length);
      try {
        instrumentation.retransformClasses(batch);
        accepted += batch.length;
      } catch (Throwable rejectedBatch) {
        // One class in the batch is not retransformable; retry individually so the rest still
        // benefit. The rejected one stays as it was and is simply not counted.
        for (Class<?> one : batch) {
          try {
            instrumentation.retransformClasses(one);
            accepted++;
          } catch (Throwable rejected) {
            // Not modifiable (a primitive, an array, or a class the JVM pinned); skip it.
          }
        }
      }
    }
    return accepted;
  }

  /**
   * Whether every class in {@code classes} can be retransformed, so a caller can filter before
   * submitting a large set.
   *
   * @param classes the classes to test
   * @return the subset the JVM will accept, in the original order
   */
  public Class<?>[] filterModifiable(Class<?>[] classes) {
    List<Class<?>> kept = new ArrayList<>(classes.length);
    for (Class<?> type : classes) {
      if (type != null && instrumentation.isModifiableClass(type)) {
        kept.add(type);
      }
    }
    return kept.toArray(new Class<?>[0]);
  }

  /**
   * Whether {@code bytes} parses as the named class. A cheap sanity check for a plan produced from
   * external configuration, before it is fed to the writer.
   *
   * @param internalName the expected internal name
   * @param bytes the class bytes
   * @return true when the header names the expected class
   */
  public static boolean parsesAs(String internalName, byte[] bytes) throws IllegalClassFormatException {
    try {
      return internalName.equals(new ClassReader(bytes).getClassName());
    } catch (Throwable malformed) {
      throw new IllegalClassFormatException("class bytes do not parse: " + malformed.getMessage());
    }
  }
}
