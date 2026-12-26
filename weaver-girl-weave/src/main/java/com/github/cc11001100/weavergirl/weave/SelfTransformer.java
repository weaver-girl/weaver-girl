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
        // The jacoco runtime is a -javaagent like the ones above. Weaving a class it instrumented
        // recurses through its probe callback into the harness's own advice until the stack dies;
        // see core's TransformIgnorePolicy for the measured loop.
        "org/jacoco/",
      };

  /** How many classes one {@code retransformClasses} call carries. */
  private static final int RETRANSFORM_BATCH = 64;

  /**
   * Class names that are never selected by a wildcard plan, though they may be woven by a plan that
   * names them explicitly.
   *
   * <p>These are the classes a broad matcher should not touch, taken from jvm-sandbox's
   * {@code UnsupportedMatcher}:
   *
   * <ul>
   *   <li>{@code $$Lambda$} — a lambda's body runs on a path the VM itself dispatches; weaving it
   *       is unstable and offers nothing a method-level pointcut can use.
   *   <li>CGLIB proxy/enhancer classes — generated, run the original method many times over, and a
   *       hook there fires for the proxy and the target both.
   * </ul>
   */
  private static final String[] NEVER_WILDCARD =
      new String[] {"$$Lambda$", "$$EnhancerByCGLIB$$", "$$FastClassByCGLIB$$",
        "$$EnhancerBySpringCGLIB$$", "$$FastClassBySpringCGLIB$$"};

  /**
   * Whether a class is a generated type a wildcard plan must not select.
   *
   * <p>A plan that names the class explicitly still matches it: an operator who knows which lambda's
   * body or which generated proxy they want is making a deliberate choice, and the engine should
   * not override it.
   *
   * @param internalName the class's internal name
   * @return true when only an explicit plan may weave it
   */
  public static boolean isGeneratedType(String internalName) {
    for (int i = 0; i < NEVER_WILDCARD.length; i++) {
      if (internalName.contains(NEVER_WILDCARD[i])) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether a method is one a wildcard plan must not select.
   *
   * <p>{@code static void main(String[])} is the process entry point: a hook there that throws
   * changes whether the JVM ever runs the application, and jvm-sandbox's matcher skips it for exactly
   * that reason. An explicit plan may still select it.
   *
   * @param methodName the method name
   * @param descriptor the method's JVM descriptor
   * @param access the method's access flags
   * @return true when only an explicit plan may weave it
   */
  public static boolean isProtectedJoinPoint(String methodName, String descriptor, int access) {
    return "main".equals(methodName)
        && "([Ljava/lang/String;)V".equals(descriptor)
        && (access & org.objectweb.asm.Opcodes.ACC_PUBLIC) != 0
        && (access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0;
  }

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

  /**
   * Decides which {@code native} methods of a class to turn into Java wrappers.
   *
   * <p>Only consulted on the definition path: the JVM forbids a retransform from changing a
   * method's modifiers, so a native method cannot be wrapped once its class is loaded.
   */
  public interface NativePlanner {
    /**
     * @param internalName the class's internal name
     * @param classLoader the defining loader, or null for the bootstrap loader
     * @return the native methods to wrap, or null/empty for none
     */
    List<NativeMethodWeaver.Plan> nativePlansFor(String internalName, ClassLoader classLoader);
  }

  /**
   * Decides which methods of a class have their outgoing calls reported.
   *
   * <p>Call-site events apply on both paths: inserting a hook around an {@code invoke} does not
   * change a class's shape, so a retransform can add them to an already-loaded class.
   */
  public interface CallSitePlanner {
    /**
     * @param internalName the class's internal name
     * @param classLoader the defining loader, or null
     * @param loaded the class being retransformed, or null on the definition path
     * @return the methods whose calls are reported, or null/empty for none
     */
    List<CallWeaver.Target> targetsFor(
        String internalName, ClassLoader classLoader, Class<?> loaded);

    /**
     * @param internalName the class's internal name
     * @param classLoader the defining loader, or null
     * @param loaded the class being retransformed, or null on the definition path
     * @return the callees to report, or null/empty for none
     */
    List<CallWeaver.Plan> plansFor(String internalName, ClassLoader classLoader, Class<?> loaded);
  }

  /**
   * Decides which methods of a class have their throw sites reported.
   *
   * <p>Throw-site events apply on both paths, for the same reason call-site events do.
   */
  public interface ThrowSitePlanner {
    /**
     * @param internalName the class's internal name
     * @param classLoader the defining loader, or null
     * @param loaded the class being retransformed, or null on the definition path
     * @return the methods whose throws are reported, or null/empty for none
     */
    List<ThrowWeaver.Plan> plansFor(String internalName, ClassLoader classLoader, Class<?> loaded);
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

    /**
     * Plans for a class the JVM is defining, decided from its class file header where the type
     * itself is not yet available.
     *
     * <p>A class matcher that can only be decided against the loaded type (an interface, a
     * superclass) can still be answered from the superclass and interface names the class file
     * carries. A planner that can do so overrides this; the default ignores the header and falls
     * back to the name-only {@link #plansFor}.
     *
     * @param internalName the class's internal name
     * @param classLoader the defining loader, or null
     * @param superName the internal name of its superclass, or null when unknown
     * @param interfaces the internal names of its direct interfaces, or null when unknown
     * @return the methods to weave, or null/empty for none
     * @since 1.0.0
     */
    default List<MethodWeaver.Plan> plansForBeingDefined(
        String internalName, ClassLoader classLoader, String superName, String[] interfaces) {
      return plansFor(internalName, classLoader);
    }

    /**
     * Plans for a class the JVM is defining, with its class-file bytes.
     *
     * <p>The transform callback holds the class's bytes, and they are the only copy guaranteed to
     * be this loader's definition: a class defined from a byte array that was never on the class
     * path cannot be read back as a resource at all, so a planner that needs the method table would
     * silently emit no plans for it. The header-only form above stays for callers that have no
     * bytes; this one lets a planner decide every matcher from the very bytes being woven.
     *
     * @param internalName the class's internal name
     * @param classLoader the defining loader, or null
     * @param superName the internal name of its superclass, or null when unknown
     * @param interfaces the internal names of its direct interfaces, or null when unknown
     * @param classfileBuffer the bytes the JVM is about to define (or redefine) from
     * @return the methods to weave, or null/empty for none
     * @since 1.2.0
     */
    default List<MethodWeaver.Plan> plansForBeingDefined(
        String internalName,
        ClassLoader classLoader,
        String superName,
        String[] interfaces,
        byte[] classfileBuffer) {
      return plansForBeingDefined(internalName, classLoader, superName, interfaces);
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

  /** Decides which native methods become Java wrappers; definition path only. */
  private volatile NativePlanner nativePlanner;

  /** Decides which methods have their outgoing calls reported; both paths. */
  private volatile CallSitePlanner callSitePlanner;

  /** Decides which methods have their throw sites reported; both paths. */
  private volatile ThrowSitePlanner throwSitePlanner;

  /** Instruction-level rewriting steps applied after the method/plan weavers, in order. */
  private final java.util.List<ExtraWeaver> extraWeavers = new java.util.ArrayList<>(2);

  /** Set once the native prefix has been registered on this transformer. */
  private volatile boolean nativePrefixRegistered;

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
   * An instruction-level rewriting step (string constants, allocations, invokedynamic sites,
   * monitors…). Unlike the definition-only shape rewrites, these insert hooks next to an
   * instruction and change no class shape, so they run on both the definition and retransform
   * paths. The planner may return the same array it was given for a class it does not want.
   */
  public interface ExtraWeaver {
    /**
     * @param internalName the class's internal name
     * @param classLoader the defining loader, or null
     * @param loaded the class being retransformed, or null on the definition path
     * @param classFile the bytes after the earlier steps
     * @return the rewritten bytes, or the same array when nothing applies
     */
    byte[] apply(String internalName, ClassLoader classLoader, Class<?> loaded, byte[] classFile);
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

  /**
   * Install the planner that decides which native methods become Java wrappers.
   *
   * <p>Registering a planner also registers the proxy prefix with this transformer, once, in
   * {@link #install()}. A prefix only applies to the transformer it was registered on, so this is
   * the only place that guarantees the rewrite and its binding stay together.
   *
   * @param planner the native planner, or null to stop wrapping native methods
   */
  public void setNativePlanner(NativePlanner planner) {
    this.nativePlanner = planner;
  }

  /**
   * Whether this JVM can retry a native resolution with a prefix removed.
   *
   * @return true when {@code setNativeMethodPrefix} is supported
   */
  public boolean nativePrefixSupported() {
    return instrumentation.isNativeMethodPrefixSupported();
  }

  /**
   * Install the planner that decides which methods have their outgoing calls reported.
   *
   * @param planner the call-site planner, or null to stop reporting calls
   */
  public void setCallSitePlanner(CallSitePlanner planner) {
    this.callSitePlanner = planner;
  }

  /**
   * Install the planner that decides which methods have their throw sites reported.
   *
   * @param planner the throw-site planner, or null to stop reporting throws
   */
  public void setThrowSitePlanner(ThrowSitePlanner planner) {
    this.throwSitePlanner = planner;
  }

  /**
   * Register an instruction-level rewriting step.
   *
   * @param weaver the step to add
   */
  public void addExtraWeaver(ExtraWeaver weaver) {
    if (weaver != null) {
      extraWeavers.add(weaver);
    }
  }

  /** Report a failure from a rewriting step to the failure listeners. */
  private void reportFailure(String className, Throwable failure) {
    for (FailureListener listener : failureListeners) {
      try {
        listener.onFailure(className, failure);
      } catch (Throwable ignored) {
        // A diagnostics callback must never affect the transform.
      }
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
    this(planner, instrumentation, extraNeverRewrite, forcedFailures, null);
  }

  public SelfTransformer(
      Planner planner,
      Instrumentation instrumentation,
      java.util.Set<String> extraNeverRewrite,
      java.util.Map<String, Throwable> forcedFailures,
      java.util.Map<ClassIdentity, String> planSignatures) {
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
    this.methodPlanSignatures =
        planSignatures == null
            ? new java.util.concurrent.ConcurrentHashMap<ClassIdentity, String>()
            : planSignatures;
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
  private static final java.util.concurrent.ConcurrentHashMap<ClassIdentity, Class<?>>
      WOVEN_CLASSES = new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * The most recently woven class per internal name, for the name-only lookup.
   *
   * <p>It exists so {@link #wovenClass(String)} stays a single map read: the name form is the
   * identity a constructor, class initializer, field accessor and argument-rewrite hook carry,
   * and those hooks ask this on every call. A name that exists in two isolated loaders records
   * the later one; a caller that knows its loader uses {@link #wovenClass(ClassLoader, String)}
   * and never sees the ambiguity.
   */
  private static final java.util.concurrent.ConcurrentHashMap<String, Class<?>> WOVEN_BY_NAME =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * The class file as the JVM handed it to us the first time a class was woven.
   *
   * <p>A retransform passes the <em>current</em> (already woven) bytes to {@code transform}, so
   * "return the input unchanged" cannot un-weave anything. Restoring a class after its last
   * definition was removed needs the original bytes, and this is where they are kept. Bounded and
   * best-effort: entries are dropped when a restore succeeds (the class is back to its original
   * definition, so nothing needs the snapshot any more) or when the cap is reached, in which case
   * a later restore simply leaves the class woven — the pre-fix behaviour, no worse.
   */
  private static final java.util.concurrent.ConcurrentHashMap<ClassIdentity, byte[]> ORIGINAL_BYTES =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** How many classes may keep an original-byte snapshot; a woven class is usually a small set. */
  private static final int MAX_ORIGINAL_SNAPSHOTS = 4096;

  /** Set for the duration of a {@link #retransform(Class[], boolean)} restore pass. */
  private static final ThreadLocal<Boolean> RESTORE_THIS_CALL = new ThreadLocal<Boolean>();

  /** The classes actually restored by the pass running on this thread, so the caller can count them. */
  private static final ThreadLocal<java.util.Set<String>> RESTORED_THIS_PASS =
      new ThreadLocal<java.util.Set<String>>();

  /**
   * The method-plan fingerprint this transformer last emitted for each class.
   *
   * <p>Every retransform that returns different bytes makes the JVM discard the class's compiled
   * code, so a reload that would emit the same plans must answer {@code null} instead. This map is
   * how that comparison is made: a pointcut edit that adds a hook to an already-woven method, or
   * replaces that hook's implementation, keeps the same {@code (method, mode, hook names)} plan.
   * A plan with a newly selected method changes the fingerprint and is woven as usual.
   *
   * <p>The value also carries how many instruction-level weavers were registered at that weave: an
   * extra weaver rewrites call sites, throw sites or constants independently of the plans, so a
   * class must be revisited when a new one appears even if the plans are equal.
   */
  private final java.util.Map<ClassIdentity, String> methodPlanSignatures;

  /** One stable string for the ordered plan list; see {@link MethodWeaver.Plan#signature()}. */
  private static String signatureOf(List<MethodWeaver.Plan> plans) {
    return signatureOf(plans, false);
  }

  private static String signatureOf(List<MethodWeaver.Plan> plans, boolean extraWeaversActive) {
    StringBuilder out = new StringBuilder(plans.size() * 48 + 8);
    out.append('#').append(extraWeaversActive).append('\n');
    for (int i = 0; i < plans.size(); i++) {
      out.append(plans.get(i).signature()).append('\n');
    }
    return out.toString();
  }

  /**
   * The loaded class for an internal name, or null when this transformer never saw one.
   *
   * @param internalName the class's internal name ({@code com/example/Foo})
   * @return the class, or null
   */
  public static Class<?> wovenClass(String internalName) {
    if (internalName == null) {
      return null;
    }
    // The name-only form is the compatibility entry point for callers that cannot name a loader
    // (a woven constant carries the name, not the loader). When one name exists in two loaders
    // this returns the most recently recorded one; every caller that does know the class (the
    // retransform bookkeeping, the hook's own loader) must use {@link #wovenClass(ClassLoader,
    // String)} instead, which never answers across loaders. Keeping a second index rather than
    // scanning the keys keeps this lookup O(1): the name form is on a woven method's path for
    // constructors, class initializers, field accessors and argument rewrites.
    return WOVEN_BY_NAME.get(internalName);
  }

  /**
   * The loaded class for an internal name in a specific loader.
   *
   * <p>This is the form every caller that has the loader must use: a name and a loader are one
   * identity, and the two copies in two isolated loaders are two different classes.
   *
   * @param loader the defining loader, or null for the bootstrap loader
   * @param internalName the class's internal name ({@code com/example/Foo})
   * @return the class, or null when this transformer never wove one under that identity
   */
  public static Class<?> wovenClass(ClassLoader loader, String internalName) {
    if (internalName == null) {
      return null;
    }
    ClassIdentity.purge(WOVEN_CLASSES);
    return WOVEN_CLASSES.get(ClassIdentity.of(loader, internalName));
  }

  /**
   * Whether a loaded class was woven by this engine.
   *
   * <p>The answer is keyed by the class itself (its loader and name), not by its name alone, so
   * an identically named class in another isolated loader does not borrow this one's answer.
   *
   * @param type the loaded class, or null
   * @return true when this class carries this engine's weave
   */
  public static boolean isWoven(Class<?> type) {
    return type != null && wovenClass(type.getClassLoader(), internalNameOf(type)) != null;
  }

  /** Records that {@code type} carries this engine's weave, under its own loader and name. */
  private static void recordWoven(Class<?> type) {
    ClassIdentity key = ClassIdentity.of(type.getClassLoader(), internalNameOf(type));
    ClassIdentity.purge(WOVEN_CLASSES);
    WOVEN_CLASSES.put(key, type);
    // The name index answers the name-only hook without a scan; the later write wins when one
    // name exists in two loaders, and the loader-aware lookup never consults it.
    WOVEN_BY_NAME.put(key.internalName(), type);
  }

  /** Drops the record that {@code (loader, internalName)} was woven (a restore pass). */
  private static void forgetWovenClass(ClassLoader loader, String internalName) {
    WOVEN_CLASSES.remove(ClassIdentity.of(loader, internalName));
    // Remove the name index only when it still points at this loader's class: another isolated
    // loader may hold the same name, and a restore of one must not blank the other's name-only
    // answer.
    Class<?> named = WOVEN_BY_NAME.get(internalName);
    if (named != null && named.getClassLoader() == loader) {
      WOVEN_BY_NAME.remove(internalName, named);
    }
  }

  /**
   * Forget every record this engine holds for classes defined by {@code loader}.
   *
   * <p>Called when a plugin's class loader is closed and will no longer be used. The keys hold
   * their loaders weakly, so the entries would disappear on their own once the loader is
   * unreachable — but an operator hot-unloading a plugin expects the state to go away at the
   * unload, not at some later collection, and the plan/snapshot records are the ones a re-load of
   * the same jar would otherwise inherit. A loader that is still live and still in use is not
   * affected by any other caller.
   *
   * @param loader the loader to forget, or null (which never matches a real loader)
   * @return how many records were dropped
   */
  public static int forgetLoader(ClassLoader loader) {
    if (loader == null) {
      return 0;
    }
    int dropped = 0;
    dropped += dropLoader(WOVEN_CLASSES, loader);
    dropped += dropLoader(ORIGINAL_BYTES, loader);
    purgeNameIndex(loader);
    return dropped;
  }

  /**
   * Drops the name-index entries whose class the loader defined.
   *
   * <p>Recomputed from the identity map: the index exists only to make the name-only lookup a
   * single read, so it never carries an answer the identity map does not.
   */
  private static void purgeNameIndex(ClassLoader loader) {
    for (java.util.Map.Entry<String, Class<?>> entry : WOVEN_BY_NAME.entrySet()) {
      if (entry.getValue() != null && entry.getValue().getClassLoader() == loader) {
        WOVEN_BY_NAME.remove(entry.getKey(), entry.getValue());
      }
    }
  }

  /**
   * Forget every per-class record this transformer instance keeps for {@code loader}.
   *
   * <p>The instance map is the emitted-plan fingerprint; a reload builds a new transformer over
   * a caller-owned map, so this is the per-instance companion of the static
   * {@link #forgetLoader(ClassLoader)}.
   *
   * @param loader the loader to forget
   */
  public void forgetLoaderState(ClassLoader loader) {
    if (loader == null) {
      return;
    }
    dropLoader(methodPlanSignatures, loader);
  }

  /** Removes every entry of {@code map} whose identity names {@code loader}. */
  private static <V> int dropLoader(java.util.Map<ClassIdentity, V> map, ClassLoader loader) {
    int dropped = 0;
    for (ClassIdentity key : map.keySet()) {
      if (key.loader() == loader) {
        if (map.remove(key) != null) {
          dropped++;
        }
      }
    }
    return dropped;
  }

  /** Whether the restore pass running on this thread actually put {@code internalName} back. */
  private static boolean restoredNow(String internalName) {
    java.util.Set<String> restored = RESTORED_THIS_PASS.get();
    return restored != null && restored.contains(internalName);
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
    ClassIdentity.purge(WOVEN_CLASSES);
    return WOVEN_CLASSES.size();
  }

  /**
   * The classes this transformer actually redefined, by internal name.
   *
   * <p>The caller (a diagnostics view or a test harness) needs to tell "this class was visited and
   * no plan selected it" from "this class was woven". The static record is process-wide and survives
   * an engine reinstall, which is what a reload needs; a caller that wants this engine's own work
   * filters the set by the names it submitted.
   *
   * @return a snapshot of the internal names, never null
   */
  public java.util.Set<String> wovenClasses() {
    ClassIdentity.purge(WOVEN_CLASSES);
    java.util.Set<String> names = new java.util.HashSet<>();
    for (ClassIdentity key : WOVEN_CLASSES.keySet()) {
      names.add(key.internalName());
    }
    return names;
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
   * Creates a transformer that records its emitted plans in a caller-owned map.
   *
   * <p>A reload builds a fresh transformer, and the "did the bytes change?" record has to survive
   * across rebuilds: a per-instance map would make every reload see "nothing woven before" and
   * resubmit every matching class, which is exactly the deopt this record exists to avoid. The
   * owner (the agent's {@code WeaverTransformer}) keeps the map for the process's life.
   *
   * @param planner decides which methods to weave
   * @param instrumentation the agent's instrumentation handle
   * @param planSignatures the caller-owned record of the last emitted plan per class
   */
  public SelfTransformer(
      Planner planner,
      Instrumentation instrumentation,
      java.util.Map<ClassIdentity, String> planSignatures) {
    this(planner, instrumentation, java.util.Collections.<String>emptySet(), null, planSignatures);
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
    this(planner, instrumentation, extraNeverRewrite, null, null);
  }

  /**
   * The transformer currently registered by this JVM, so a new installation can retire the old one.
   *
   * <p>Several engine installations over one JVM is normal in tests and in a redeploy: the previous
   * transformer must be removed, or two of them would rewrite the same class and the second pass
   * would define it twice.
   */
  private static volatile SelfTransformer current;

  /**
   * The transformer installed on this JVM, or null when none is.
   *
   * <p>A caller outside this module (the registry, whose definitions decide what the engine weaves)
   * needs a way to ask for the one retransform a definition removal implies without holding an
   * engine reference. It must only be used the way {@link #restore(Class[])} is meant to be: after
   * the definitions that selected a class are gone.
   *
   * @return the active transformer, or null
   */
  public static SelfTransformer installed() {
    return current;
  }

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
    registerNativePrefixIfNeeded();
  }

  /**
   * Told the loaded class the first time this transformer sees one, before it is woven.
   *
   * <p>This is how the native hook layer gets a chance to register a native method whose class has
   * just loaded: a native method's implementation binds at the first call (or at {@code
   * System.load}), and the {@code NativeMethodBind} event reaches it only if a rule exists by then.
   * The transformer is the only place that sees every class at definition time.
   */
  public interface ClassLoadListener {
    /**
     * @param className the class's internal name
     * @param classLoader the defining loader, or null for the bootstrap loader
     * @param loaded the class being retransformed, or null on the definition path
     */
    void classLoaded(String className, ClassLoader classLoader, Class<?> loaded);
  }

  /** Receives every class this transformer sees; set once by the embedder. */
  private volatile ClassLoadListener classLoadListener;

  /**
   * Install the listener told about every class the transformer sees.
   *
   * @param listener the listener, or null to stop notifying
   */
  public void setClassLoadListener(ClassLoadListener listener) {
    this.classLoadListener = listener;
  }

  /**
   * Register the native proxy prefix on this transformer, once, and only when the JVM supports it.
   *
   * <p>A prefix registered on this transformer lets the VM retry a failed native resolution with
   * the prefix stripped. That is what makes the {@code wg$native$} proxy bind to the library's
   * original implementation; a VM that reports no support gets no prefix, and the wrapped native
   * method then fails to bind — the planner is expected to consult
   * {@link #nativePrefixSupported()} before selecting one.
   */
  private void registerNativePrefixIfNeeded() {
    if (nativePrefixRegistered || nativePlanner == null) {
      return;
    }
    if (!instrumentation.isNativeMethodPrefixSupported()) {
      return;
    }
    try {
      instrumentation.setNativeMethodPrefix(this, NativeMethodWeaver.PROXY_PREFIX);
      nativePrefixRegistered = true;
    } catch (Throwable unsupported) {
      // A VM that reports support but rejects the call leaves the native methods unwrapped rather
      // than half-wrapped: the planner's own check is the guard, this is the last line.
      org.slf4j.LoggerFactory.getLogger(SelfTransformer.class)
          .warn("Native method prefix registration failed: {}", unsupported.toString());
    }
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
      reportFailure(className, forced);
      return null;
    }
    try {
      // Tell the embedder (the native hook layer) about this class before it is woven: a native
      // method's rule must exist before its bind, and this is the earliest the engine sees it.
      ClassLoadListener loadListener = classLoadListener;
      if (loadListener != null) {
        try {
          loadListener.classLoaded(className, loader, classBeingRedefined);
        } catch (Throwable ignored) {
          // A listener must never affect the transform.
        }
      }
      // A class that is being retransformed passes itself here. That is the one moment a matcher
      // can be decided against the real method list; on the definition path `classBeingRedefined`
      // is null and the plan is derived from names alone.
      List<MethodWeaver.Plan> plans;
      if (classBeingRedefined != null) {
        plans = planner.plansForLoaded(classBeingRedefined);
      } else {
        // Read the header once: the definition path may need the superclass and interface names,
        // and a planner that can decide a non-name matcher from them must not re-read the bytes.
        String headerSuper;
        String[] headerInterfaces;
        try {
          org.objectweb.asm.ClassReader header = new org.objectweb.asm.ClassReader(classfileBuffer);
          headerSuper = header.getSuperName();
          headerInterfaces = header.getInterfaces();
        } catch (Throwable unreadable) {
          headerSuper = null;
          headerInterfaces = null;
        }
        plans = planner.plansForBeingDefined(
            className, loader, headerSuper, headerInterfaces, classfileBuffer);
      }
      // Native methods are rewritten BEFORE the method advice: the wrapper the rewrite emits is an
      // ordinary Java method, so the method plans below find it and weave it with the normal
      // protocol. That is why a native method gets the same hooks as any other method.
      byte[] woven = classfileBuffer;
      // Keep the definition-time bytes so a later "all definitions removed" retransform can put
      // them back: a retransform hands transform the current (woven) bytes, not the original ones.
      if (classBeingRedefined == null
          && ORIGINAL_BYTES.size() < MAX_ORIGINAL_SNAPSHOTS) {
        ORIGINAL_BYTES.putIfAbsent(
            ClassIdentity.of(loader, className), classfileBuffer.clone());
      }
      boolean restorePass =
          classBeingRedefined != null && Boolean.TRUE.equals(RESTORE_THIS_CALL.get());
      if (restorePass && (plans == null || plans.isEmpty())) {
        byte[] original = ORIGINAL_BYTES.remove(ClassIdentity.of(loader, className));
        if (original != null) {
          // This class is on its way back to its original definition, so it is no longer a woven
          // class: dropping the record keeps the next scan from offering it again (every such
          // offer is a retransform, and a retransform invalidates the whole class).
          forgetWovenClass(loader, className);
          java.util.Set<String> restored = RESTORED_THIS_PASS.get();
          if (restored == null) {
            restored = new java.util.HashSet<String>();
            RESTORED_THIS_PASS.set(restored);
          }
          restored.add(className);
          // No plan selects this class any more and the caller asked for a restore: hand the JVM
          // its original definition. Everything below then sees "no plans" again and emits nothing
          // on top of it.
          woven = original.clone();
        }
      }
      if (classBeingRedefined == null) {
        NativePlanner nativeDecider = nativePlanner;
        if (nativeDecider != null) {
          List<NativeMethodWeaver.Plan> nativePlans =
              nativeDecider.nativePlansFor(className, loader);
          if (nativePlans != null && !nativePlans.isEmpty()) {
            registerNativePrefixIfNeeded();
            if (nativePrefixRegistered) {
              woven = NativeMethodWeaver.weave(woven, nativePlans);
            }
          }
        }
      }
      List<MethodWeaver.Plan> methodPlans = plans;
      if (methodPlans == null) {
        methodPlans = java.util.Collections.emptyList();
      }
      // The skip-if-unchanged decision belongs to the caller (WeaverTransformer): it knows whether
      // this retransform was requested because a plan might have changed (reload) or because the
      // attach pass wants every matching class offered at least once. Filtering here would make
      // the retransform counter report zero for a class the caller explicitly submitted.
      if (!methodPlans.isEmpty()) {
        woven = MethodWeaver.weave(woven, methodPlans);
      }
      // Record what this class now carries, so the next retransform can compare against it. Only a
      // class that actually got plan bytes gets an entry: a definition-path visit with no plans
      // left the class untouched, and recording an empty fingerprint for it would make the first
      // later retransform skip a class whose plan set had since grown.
      if (!methodPlans.isEmpty() || classBeingRedefined != null) {
        methodPlanSignatures.put(
            ClassIdentity.of(loader, className),
            signatureOf(methodPlans, !extraWeavers.isEmpty()));
      }
      // Instruction-level events run on both paths: a call site or throw site in an already-loaded
      // class is reachable by retransform (it only inserts code, it does not change the class's
      // shape), unlike the definition-only rewrites below.
      CallSitePlanner calls = callSitePlanner;
      if (calls != null) {
        List<CallWeaver.Target> targets = calls.targetsFor(className, loader, classBeingRedefined);
        List<CallWeaver.Plan> callPlans = calls.plansFor(className, loader, classBeingRedefined);
        if (targets != null
            && !targets.isEmpty()
            && callPlans != null
            && !callPlans.isEmpty()) {
          woven = CallWeaver.weave(woven, targets, callPlans);
        }
      }
      ThrowSitePlanner throws_ = throwSitePlanner;
      if (throws_ != null) {
        List<ThrowWeaver.Plan> throwPlans =
            throws_.plansFor(className, loader, classBeingRedefined);
        if (throwPlans != null && !throwPlans.isEmpty()) {
          woven = ThrowWeaver.weave(woven, throwPlans);
        }
      }
      // Instruction-level data-flow weavers (string constants, allocations, invokedynamic,
      // monitors) run through one generic extension point: they all insert a hook next to an
      // instruction and are retransform-safe (they change no shape). A planner decides per class
      // and per path whether to apply; a rewriter produces the bytes. Keeping them generic avoids
      // a bespoke planner interface per weaver.
      for (ExtraWeaver extra : extraWeavers) {
        try {
          woven = extra.apply(className, loader, classBeingRedefined, woven);
        } catch (Throwable failedExtra) {
          reportFailure(className, failedExtra);
        }
      }
      boolean changedHere = woven != classfileBuffer;
      // A restore pass is the one case where new bytes mean "back to the original definition",
      // not "woven": recording it would make the next scan offer the class again (and that offer
      // is another whole-class invalidation).
      if (changedHere && classBeingRedefined != null && !restorePass) {
        // Remember the real class so a catch or field hook can answer a reflective pointcut
        // matcher later; a name alone cannot be resolved back to this class. Recorded only when
        // this class actually got new bytes, which is what {@link #retransform} counts and what
        // makes the JVM invalidate the old definition.
        recordWoven(classBeingRedefined);
      }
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
            reportFailure(className, failedRewrite);
          }
        }
      }
      // "Changed" is decided by identity, not content: every weaver returns the array it was given
      // when it matched nothing, so an unchanged class is reported as null and costs the JVM no
      // retransform bookkeeping.
      return woven == classfileBuffer ? null : woven;
    } catch (Throwable failure) {
      // A transformer must never throw: the JVM treats it as fatal for this class. Returning null
      // leaves the class exactly as it was, which is the only acceptable outcome here. The failure
      // is reported through the listener too: a planner that throws is exactly the case a product's
      // diagnostics needs to see, and swallowing it silently made a broken pointcut invisible.
      reportFailure(className, failure);
      return null;
    }
  }

  /**
   * Whether re-weaving {@code loaded} would emit the same method plans as its last weave.
   *
   * <p>The caller filters with this before submitting a class to {@code retransformClasses}: the
   * transformer would answer {@code null} for an unchanged class anyway, but the JVM call itself is
   * not free (tens of microseconds per class, plus the retransform bookkeeping) and is pure loss
   * when the answer is already known. A class this engine never wove has no entry and is reported
   * as changed, which is the safe answer on the definition path.
   *
   * @param loaded the loaded class a retransform would revisit
   * @return true when the emitted bytes would be identical to the last weave
   */
  public boolean plansUnchangedFor(Class<?> loaded) {
    if (loaded == null) {
      return false;
    }
    String internalName = internalNameOf(loaded);
    List<MethodWeaver.Plan> plans = planner.plansForLoaded(loaded);
    List<MethodWeaver.Plan> safe =
        plans == null ? java.util.Collections.<MethodWeaver.Plan>emptyList() : plans;
    // The extra-weaver count is part of the fingerprint: a weaver registered since the last weave
    // rewrites call sites, throw sites or constants independently of the plans, so the class has to
    // be revisited even when the plans are equal.
    // An instruction-level weaver's output is not represented in the plan fingerprint: the weave
    // function is opaque. The fingerprint records only whether any such weaver was active at the
    // last weave. When one is active now the class is always revisited (its output can change
    // independently of the plans); when one was active last time and is gone now, the class must
    // also be revisited, because its bytes still carry that weaver's output.
    boolean extraActive = !extraWeavers.isEmpty();
    if (extraActive) {
      return false;
    }
    return signatureOf(safe, false)
        .equals(methodPlanSignatures.get(
            ClassIdentity.of(loaded.getClassLoader(), internalName)));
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
    return retransform(classes, false);
  }

  /**
   * Retransforms the given classes, optionally restoring those whose plans are gone.
   *
   * <p>With {@code restoreUnplanned}, a class for which no plan selects any method is rendered from
   * its original definition-time bytes instead of its current woven bytes. A retransform normally
   * hands {@code transform} the current bytes, so "change nothing" leaves the woven shell in place;
   * passing the snapshot is the only way to put the original class file back, which is what a
   * removed definition needs (see {@link #ORIGINAL_BYTES}).
   *
   * @param classes the classes to retransform
   * @param restoreUnplanned true to render unplanned classes from their original bytes
   * @return how many were accepted by the JVM
   */
  /**
   * Restores the given classes to the bytecode they had when they were defined.
   *
   * <p>Only classes this transformer wove and for which {@link #ORIGINAL_BYTES} still holds a
   * snapshot can be restored; the rest stay as they are. Callers use this after removing every
   * definition that selected a class: the hooks no longer fire, but the woven shell would otherwise
   * keep costing on every call for the life of the process.
   *
   * @param classes the classes to restore
   * @return how many the JVM accepted
   */
  public int restore(Class<?>[] classes) {
    return retransform(classes, true);
  }

  public int retransform(Class<?>[] classes, boolean restoreUnplanned) {
    if (classes == null || classes.length == 0) {
      return 0;
    }
    RESTORE_THIS_CALL.set(restoreUnplanned);
    RESTORED_THIS_PASS.set(null);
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
          if (isWoven(one) || restoredNow(internalNameOf(one))) {
            accepted++;
          }
        }
      } catch (Throwable rejectedBatch) {
        // One class in the batch is not retransformable; retry individually so the rest still
        // benefit. The rejected one stays as it was and is simply not counted.
        for (Class<?> one : batch) {
          try {
            instrumentation.retransformClasses(one);
            if (isWoven(one) || restoredNow(internalNameOf(one))) {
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
    RESTORE_THIS_CALL.remove();
    RESTORED_THIS_PASS.remove();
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
