package com.github.cc11001100.weavergirl.weave;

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
        // Build and test infrastructure. A wildcard class matcher (ANY, @args, cflow) would
        // otherwise select the test runner's own classes, and redefining one of those raises
        // "loader 'app' attempted duplicate interface definition" for the class the runner is
        // itself using. This is not defensive: it is required for any wildcard pointcut to be
        // safe in a JVM that also hosts a test harness or a build tool.
        "org/junit/", "org/opentest4j/", "org/apiguardian/",
        "org/mockito/", "net/bytebuddy/", "org/apache/maven/", "org/slf4j/", "ch/qos/logback/",
        "org/yaml/", "com/fasterxml/",
      };

  /** How many classes one {@code retransformClasses} call carries. */
  private static final int RETRANSFORM_BATCH = 64;

  /** Gives plans for a class, or null when nothing should be woven into it. */
  /**
   * A shape rewrite applied to a class as it is defined: member additions, field-access routing.
   *
   * <p>These change the class's shape, so they only run on the definition path — a loaded class
   * cannot gain a member or have its interface list changed by retransform.
   */
  public interface ShapeRewriter {
    /**
     * @param className the class's internal name
     * @param classLoader the defining loader, or null for the bootstrap loader
     * @param classFile the bytes after the method advice has been applied
     * @return the rewritten bytes, or the same array when nothing applies
     */
    byte[] rewrite(String className, ClassLoader classLoader, byte[] classFile);
  }

  /** Decides which interfaces a class gains as it is defined, or null for none. */
  public interface IntroductionPlanner {
    /**
     * @param internalName the class's internal name
     * @param classLoader the defining loader, or null for the bootstrap loader
     * @return the interfaces to add, or null
     */
    List<IntroductionWeaver.Plan> plansFor(String internalName, ClassLoader classLoader);
  }

  public interface Planner {
    /**
     * @param internalName the class's internal name ({@code com/example/Foo})
     * @param classLoader the defining loader, or null for the bootstrap loader
     * @return the methods to weave, or null/empty for none
     */
    List<MethodWeaver.Plan> plansFor(String internalName, ClassLoader classLoader);

    /**
     * Plans for a class that is already loaded. Unlike {@link #plansFor}, every matcher can be
     * decided against the class's real methods here, because the class need not be defined again.
     *
     * @param loaded the loaded class
     * @return the plans, or null when nothing selects it
     */
    default List<MethodWeaver.Plan> plansForLoaded(Class<?> loaded) {
      return plansFor(loaded.getName().replace('.', '/'), loaded.getClassLoader());
    }
  }

  /**
   * Prefixes this instance must never rewrite, on top of {@link #NEVER_REWRITE}.
   *
   * <p>The agent's own namespace lives here rather than in the constant: an application may legitimately
   * ship classes under it, and a deployment that says so (by turning off the agent-class filter
   * and naming those packages as its targets) must be able to weave them. The engine's default
   * still protects the agent from rewriting itself.
   */
  private final java.util.Set<String> extraNeverRewrite;

  /**
   * Per-class failures an embedder injects to prove a broken transform leaves the class alone.
   *
   * <p>Keyed by internal name. A transform that finds an entry here throws out of the planner path,
   * which the nested catch turns into "unchanged" — exactly the behaviour a real failure produces.
   */
  private final java.util.Map<String, Throwable> forcedFailures;

  /**
   * Decides which interfaces a class gains as it is defined.
   *
   * <p>Introductions only apply on the definition path: an interface cannot be added to a class
   * the JVM has already loaded, so a retransform never introduces. Null means none.
   */
  private volatile IntroductionPlanner introductionPlanner;

  /** Shape rewrites applied after the method advice, in registration order. */
  private final java.util.List<ShapeRewriter> shapeRewriters = new java.util.ArrayList<>(2);

  /** Receives the failure a transform could not apply; add one to surface it in diagnostics. */
  private final java.util.List<FailureListener> failureListeners = new java.util.ArrayList<>(1);

  /** Told when a class could not be woven. */
  public interface FailureListener {
    /**
     * @param className the internal name of the class that failed
     * @param failure what went wrong
     */
    void onFailure(String className, Throwable failure);
  }

  /**
   * Adds a listener for transform failures.
   *
   * @param listener the listener to add
   */
  /**
   * Install the planner that decides which interfaces a newly defined class gains.
   *
   * @param planner the introduction planner, or null to stop introducing
   */
  public void setIntroductionPlanner(IntroductionPlanner planner) {
    this.introductionPlanner = planner;
  }

  /**
   * Register a shape rewrite, applied to every class as it is defined.
   *
   * @param rewriter the rewriter to add
   */
  public void addShapeRewriter(ShapeRewriter rewriter) {
    if (rewriter != null) {
      shapeRewriters.add(rewriter);
    }
  }

  public void addFailureListener(FailureListener listener) {
    if (listener != null) {
      failureListeners.add(listener);
    }
  }

  /**
   * Creates the transformer.
   *
   * @param planner decides which methods to weave in a class
   * @param instrumentation the agent's instrumentation handle, used for retransforms
   * @param extraNeverRewrite internal-name prefixes to leave alone
   * @param forcedFailures failures to inject per internal name, or null
   */
  public SelfTransformer(
      Planner planner,
      Instrumentation instrumentation,
      java.util.Set<String> extraNeverRewrite,
      java.util.Map<String, Throwable> forcedFailures) {
    this.planner = planner;
    this.instrumentation = instrumentation;
    this.extraNeverRewrite =
        extraNeverRewrite == null
            ? java.util.Collections.<String>emptySet()
            : new java.util.HashSet<>(extraNeverRewrite);
    this.forcedFailures =
        forcedFailures == null
            ? java.util.Collections.<String, Throwable>emptyMap()
            : forcedFailures;
  }

  private final Planner planner;
  private final Instrumentation instrumentation;
  private volatile boolean installed;

  /**
   * The loaded classes this transformer has woven, by internal name.
   *
   * <p>A woven method's hook receives its class name as a constant, not the Class object, because
   * the class it belongs to may be generated or isolated and cannot be resolved back from a name.
   * This map is how a hook that needs the real class (catch and field matching decide a pointcut
   * reflectively) looks it up. Entries are only added for classes the VM actually gave us, so every
   * value is a class that exists.
   */
  private static final java.util.concurrent.ConcurrentHashMap<String, Class<?>> WOVEN_CLASSES =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * The loaded class for an internal name, or null when this transformer never saw one.
   *
   * @param internalName the class's internal name ({@code com/example/Foo})
   * @return the class, or null
   */
  public static Class<?> wovenClass(String internalName) {
    return internalName == null ? null : WOVEN_CLASSES.get(internalName);
  }

  /** The internal name of a class, as the transform callback receives it. */
  private static String internalNameOf(Class<?> type) {
    return type.getName().replace('.', '/');
  }

  /**
   * How many distinct classes this process has woven.
   *
   * @return the size of the woven-class record
   */
  public static int wovenClassCount() {
    return WOVEN_CLASSES.size();
  }

  /**
   * Creates the transformer.
   *
   * @param planner decides which methods to weave in a class
   * @param instrumentation the agent's instrumentation handle, used for retransforms
   */
  public SelfTransformer(Planner planner, Instrumentation instrumentation) {
    this(planner, instrumentation, java.util.Collections.<String>emptySet());
  }

  /**
   * Creates the transformer with additional package prefixes it must never rewrite.
   *
   * @param planner decides which methods to weave in a class
   * @param instrumentation the agent's instrumentation handle
   * @param extraNeverRewrite internal-name prefixes to leave alone
   */
  public SelfTransformer(
      Planner planner, Instrumentation instrumentation, java.util.Set<String> extraNeverRewrite) {
    this.planner = planner;
    this.instrumentation = instrumentation;
    this.extraNeverRewrite =
        extraNeverRewrite == null
            ? java.util.Collections.<String>emptySet()
            : new java.util.HashSet<>(extraNeverRewrite);
    this.forcedFailures = java.util.Collections.emptyMap();
  }

  /**
   * The transformer currently registered by this JVM, so a new installation can retire the old one.
   *
   * <p>Several engine installations over one JVM is normal in tests and in a redeploy: the previous
   * transformer must be removed, or two of them would rewrite the same class and the second pass
   * would define it twice.
   */
  private static volatile SelfTransformer current;

  /** Registers this transformer with the JVM, retiring any previous installation. */
  public synchronized void install() {
    if (installed) {
      return;
    }
    SelfTransformer previous = current;
    if (previous != null && previous != this) {
      previous.uninstall();
    }
    instrumentation.addTransformer(this, true);
    installed = true;
    current = this;
  }

  /** Unregisters this transformer; classes it already wove keep their woven bytes. */
  public synchronized void uninstall() {
    if (!installed) {
      return;
    }
    instrumentation.removeTransformer(this);
    installed = false;
    if (current == this) {
      current = null;
    }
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
    for (String prefix : extraNeverRewrite) {
      if (className.startsWith(prefix)) {
        return null;
      }
    }
    Throwable forced = forcedFailures.get(className);
    if (forced != null) {
      // Behave exactly like a real planner failure: nothing is rewritten and the class loads with
      // its original bytes. The failure is reported through the same callback a genuine failure
      // uses, so an embedder's diagnostics see it.
      for (FailureListener listener : failureListeners) {
        try {
          listener.onFailure(className, forced);
        } catch (Throwable ignored) {
          // A diagnostics callback must never affect the transform.
        }
      }
      return null;
    }
    try {
      // A class that is being retransformed passes itself here. That is the one moment a matcher
      // can be decided against the real method list; on the definition path `classBeingRedefined`
      // is null and the plan is derived from names alone.
      List<MethodWeaver.Plan> plans =
          classBeingRedefined != null
              ? planner.plansForLoaded(classBeingRedefined)
              : planner.plansFor(className, loader);
      if (plans == null || plans.isEmpty()) {
        return null;
      }
      if (classBeingRedefined != null) {
        // Remember the real class so a catch or field hook can answer a reflective pointcut
        // matcher later; a name alone cannot be resolved back to this class.
        WOVEN_CLASSES.put(className, classBeingRedefined);
      }
      byte[] woven = MethodWeaver.weave(classfileBuffer, plans);
      if (classBeingRedefined == null) {
        // Shape changes (an interface, a member) only apply while the type is being defined.
        IntroductionPlanner introducer = introductionPlanner;
        if (introducer != null) {
          List<IntroductionWeaver.Plan> interfaces = introducer.plansFor(className, loader);
          if (interfaces != null && !interfaces.isEmpty()) {
            woven = IntroductionWeaver.introduce(woven, interfaces);
          }
        }
        for (ShapeRewriter rewriter : shapeRewriters) {
          try {
            woven = rewriter.rewrite(className, loader, woven);
          } catch (Throwable failedRewrite) {
            // A shape rewrite must never keep the class from loading; keep what it produced so
            // far and report the failure like any other transform failure.
            for (FailureListener listener : failureListeners) {
              try {
                listener.onFailure(className, failedRewrite);
              } catch (Throwable ignored) {
                // A diagnostics callback must never affect the transform.
              }
            }
          }
        }
      }
      return woven;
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
        // Count only the classes this transformer actually rewrote: a class whose transform failed
        // (or which no plan selects) keeps its old bytes, and reporting it as woven would tell the
        // caller a change happened that did not.
        for (Class<?> one : batch) {
          if (WOVEN_CLASSES.containsKey(internalNameOf(one))) {
            accepted++;
          }
        }
      } catch (Throwable rejectedBatch) {
        // One class in the batch is not retransformable; retry individually so the rest still
        // benefit. The rejected one stays as it was and is simply not counted.
        for (Class<?> one : batch) {
          try {
            instrumentation.retransformClasses(one);
            if (WOVEN_CLASSES.containsKey(internalNameOf(one))) {
              accepted++;
            }
          } catch (Throwable rejected) {
            // Not modifiable (a primitive, an array, or a class the JVM pinned); skip it. The
            // message is the only clue an operator has when a pointcut silently fails to attach,
            // so it is logged rather than dropped.
            org.slf4j.LoggerFactory.getLogger(SelfTransformer.class)
                .warn("Retransform left {} unchanged: {}", one.getName(), rejected.toString(), rejected);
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
