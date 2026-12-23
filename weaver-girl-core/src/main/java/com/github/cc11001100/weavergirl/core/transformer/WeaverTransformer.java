package com.github.cc11001100.weavergirl.core.transformer;

import static net.bytebuddy.matcher.ElementMatchers.hasParameters;
import static net.bytebuddy.matcher.ElementMatchers.hasSuperType;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static net.bytebuddy.matcher.ElementMatchers.isAnnotatedWith;
import static net.bytebuddy.matcher.ElementMatchers.isBridge;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isInterface;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.isNative;
import static net.bytebuddy.matcher.ElementMatchers.isSynthetic;
import static net.bytebuddy.matcher.ElementMatchers.isTypeInitializer;
import static net.bytebuddy.matcher.ElementMatchers.nameMatches;
import static net.bytebuddy.matcher.ElementMatchers.nameStartsWith;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import static net.bytebuddy.matcher.ElementMatchers.whereAny;

import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.introduction.IntroductionRegistry;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.core.AsyncArgumentAdvice;
import com.github.cc11001100.weavergirl.core.CatchAdvice;
import com.github.cc11001100.weavergirl.core.ConstructorAdvice;
import com.github.cc11001100.weavergirl.core.FieldAdvice;
import com.github.cc11001100.weavergirl.core.InterceptAdvice;
import com.github.cc11001100.weavergirl.core.StaticInitAdvice;
import com.github.cc11001100.weavergirl.core.config.WeaverConfig;
import com.github.cc11001100.weavergirl.core.management.AgentDiagnostics;
import com.github.cc11001100.weavergirl.core.status.AgentStatus;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.description.method.ParameterDescription;
import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.utility.JavaModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Core transformer that registers ByteBuddy type transformers based on registered interceptor
 * definitions.
 */
public class WeaverTransformer {

  /** The framework's own namespace. Application classes may share it; see {@link #isNeverRewritten}. */
  static final String AGENT_PACKAGE_PREFIX = TransformIgnorePolicy.AGENT_PACKAGE_PREFIX;

  /** Test hook: transform of this class name throws instead of rewriting bytecode. */
  private static final ConcurrentHashMap<String, Throwable> FORCED_FAILURES =
      new ConcurrentHashMap<String, Throwable>();

  /**
   * The agent's own packages (dotted), the ones that must never be woven. Not the whole
   * {@code com.github.cc11001100.weavergirl.} namespace: application-style classes — the bundled
   * sample's {@code …weavergirl.sample.app.} tree, a product's own types — live in that namespace
   * and have to stay weavable, which is why {@link TransformIgnorePolicy} already frames its rule
   * by package. Kept in one place so the engine's never-rewrite set and this {@code excluded} list
   * cannot drift (a broader prefix here silently made the sample's three hook modes fire nothing).
   */
  static final String[] PROTECTED_AGENT_PACKAGES = {
    "com.github.cc11001100.weavergirl.core.",
    "com.github.cc11001100.weavergirl.agent.",
    "com.github.cc11001100.weavergirl.plugins.",
    "com.github.cc11001100.weavergirl.runtime.",
    "com.github.cc11001100.weavergirl.api.",
    "com.github.cc11001100.weavergirl.annotation.",
    "com.github.cc11001100.weavergirl.weave."
  };

  static void failTransform(String className, Throwable failure) {
    if (className != null && failure != null) {
      FORCED_FAILURES.put(className, failure);
    }
  }

  static void clearForcedFailures() {
    FORCED_FAILURES.clear();
  }

  // The screening policy lives in TransformIgnorePolicy; these keep the names callers and tests use.

  static String byteBuddyPrefix() {
    return TransformIgnorePolicy.byteBuddyPrefix();
  }

  static String shadedByteBuddyPrefix() {
    return TransformIgnorePolicy.shadedByteBuddyPrefix();
  }

  static String asmPrefix() {
    return TransformIgnorePolicy.asmPrefix();
  }

  static boolean isNeverRewritten(String className) {
    return TransformIgnorePolicy.isNeverRewritten(className);
  }

  /** Matcher installed by {@link #install(Instrumentation, boolean)}. */
  static net.bytebuddy.matcher.ElementMatcher.Junction<TypeDescription> ignoredTypes(
      boolean ignoreAgentClasses, List<String> excludedClassPatterns) {
    return TransformIgnorePolicy.ignoredTypes(ignoreAgentClasses, excludedClassPatterns);
  }

  private static final Logger log = LoggerFactory.getLogger(WeaverTransformer.class);

  private final InterceptorRegistry registry;
  private com.github.cc11001100.weavergirl.api.introduction.IntroductionRegistry introductionRegistry;
  private Instrumentation instrumentation;
  private List<String> excludedClassPatterns = Collections.emptyList();
  private boolean ignoreAgentClasses = true;
  private WeaverConfig weaverConfig;
  private final AtomicInteger transformationCount = new AtomicInteger(0);
  private int maxTransformations = 10000; // default
  /**
   * The {@link net.bytebuddy.agent.builder.ResettableClassFileTransformer} returned by {@code
   * installOn}. Holds the installed transformer chain so {@link #unweave()} can reset it and
   * restore already-woven classes to their original bytecode.
   */
  private volatile net.bytebuddy.agent.builder.ResettableClassFileTransformer resettable;

  /**
   * The introduction chain installed by the last {@link #install}, removed before the next one, so a
   * reinstall cannot give a type the same interface twice.
   */
  private volatile net.bytebuddy.agent.builder.ResettableClassFileTransformer introductionTransformers;
  /**
   * Class names this transformer actually wove, recorded by the transformation listener. Scoped to
   * this transformer (unlike the global {@code AgentStatus} transformed list) so {@link #unweave()}
   * can report exactly how many classes the reset restores.
   */
  private final java.util.Set<String> wovenClasses =
      java.util.concurrent.ConcurrentHashMap.newKeySet();
  /**
   * The set of matching definition names a class was last woven with, keyed by class name. A reload
   * only needs to retransform a class whose current matching set differs from this: the inlined
   * advice reads the registry at call time, so an unchanged matching set means the class already
   * sees every interceptor it should. Kept alongside {@link #wovenClasses} because unweave reports
   * from the plain set, while reload decisions need the difference.
   */
  private final java.util.Map<String, String> wovenSignature =
      new java.util.concurrent.ConcurrentHashMap<>();
  /**
   * The set of {@code adviceClass#method} pairs that were actually inlined into each class, keyed by
   * class name. It is the bytecode's plan, not the registry's: once a class carries a given advice on
   * a given method, no later pointcut change needs to change its bytes — the advice dispatches through
   * the registry at call time. A reload therefore retransforms a class only when its plan would GROW,
   * which is what keeps an unchanged class's compiled code intact.
   */
  private final java.util.Map<String, java.util.Set<String>> wovenPlan =
      new java.util.concurrent.ConcurrentHashMap<>();

  public WeaverTransformer(InterceptorRegistry registry) {
    this.registry = registry;
  }

  public void setExcludedClassPatterns(List<String> patterns) {
    this.excludedClassPatterns = patterns != null ? patterns : Collections.emptyList();
  }

  /**
   * Set whether to ignore the agent's own classes, shaded dependencies, and JDK internals. Defaults
   * to true; set to false in test environments where test target classes live inside the weavergirl
   * package tree.
   */
  public void setIgnoreAgentClasses(boolean ignoreAgentClasses) {
    this.ignoreAgentClasses = ignoreAgentClasses;
  }

  /** Set the WeaverConfig for scope control (onlyInterceptPackages, maxTransformations). */
  public void setWeaverConfig(WeaverConfig weaverConfig) {
    this.weaverConfig = weaverConfig;
    if (weaverConfig != null) {
      if (weaverConfig.getMaxTransformations() != null) {
        this.maxTransformations = weaverConfig.getMaxTransformations();
      }
    }
  }

  /** Set the maximum number of classes that may be transformed. */
  public void setMaxTransformations(int max) {
    this.maxTransformations = max;
  }

  private boolean isDebugMode() {
    return Boolean.getBoolean("weavergirl.debug");
  }

  /**
   * Install this transformer onto the given Instrumentation instance. Equivalent to {@code
   * install(instrumentation, true)}: already-loaded classes matching any interceptor are
   * retransformed during install.
   */
  public void install(Instrumentation instrumentation) {
    install(instrumentation, true);
  }

  /**
   * Install this transformer onto the given Instrumentation instance.
   *
   * @param eagerRetransform if true, request ByteBuddy to retransform all already-loaded classes
   *     matching any interceptor during install (the {@link
   *     AgentBuilder.RedefinitionStrategy#RETRANSFORMATION} scan). This is required when a target
   *     class may already be loaded before install — e.g. a unit test instrumenting a class it has
   *     already referenced. Pass false in the production agent: at premain nothing the plugins
   *     target is loaded yet (the scan is pure waste against ~thousands of JDK classes), and at
   *     agentmain already-loaded classes are retransformed explicitly via {@link
   *     #retransformLoadedClasses()}. Skipping the eager scan is the dominant startup-time win (the
   *     scan dominated bootstrap).
   */
  /**
   * Whether the self-designed engine should drive weaving instead of the agent builder.
   *
   * <p>Read once per install. The default is the engine: it emits a 56-byte woven body instead of a
   * 1495-byte inlined one, which is what lets HotSpot keep optimising the target method. The
   * property exists so an operator hitting an engine-specific limitation can fall back without
   * redeploying a different jar.
   *
   * @return true when the self-designed engine should weave
   */
  private static boolean useSelfDesignedEngine() {
    // The engine is the default: every join-point shape the pointcut language expresses is woven
    // by it, and it emits a 56-byte woven body instead of a 1495-byte inlined one, which is what
    // lets HotSpot keep optimising the target method. "agent" is kept as an escape hatch for an
    // operator who hits an engine-specific limitation.
    String engine = System.getProperty("weavergirl.weave.engine", "self");
    return !"agent".equalsIgnoreCase(engine);
  }

  public void install(Instrumentation instrumentation, boolean eagerRetransform) {
    this.instrumentation = instrumentation;

    if (useSelfDesignedEngine()) {
      installSelfDesignedEngine(eagerRetransform);
      return;
    }

    // Advice helper classes are injected through ByteBuddy's InjectionStrategy rather than
    // appending the whole agent jar to the bootstrap loader: appending the jar (which bundles
    // ByteBuddy) while the same jar is on the application class path splits the ByteBuddy classes
    // across loaders and raises a loader-constraint violation. The strategy below extracts only the
    // needed helpers into a temp jar, keeping ByteBuddy off the bootstrap path.

    // Build the ignore matcher: exclude JDK internals that must never be
    // instrumented (risk of destabilizing the JVM + ClassCircularityError).
    // NOTE: java.*/javax.* are intentionally NOT excluded here — built-in
    // plugins match via bySuperClass/byInterface, whose hasSuperType matcher
    // DOES transform the base javax/java types themselves (e.g.
    // javax.servlet.http.HttpServlet, java.sql.Statement), and servlet/jdbc
    // interception depends on that. Excluding them silently breaks interception.
    net.bytebuddy.matcher.ElementMatcher.Junction<TypeDescription> excludeMatcher =
        ignoredTypes(ignoreAgentClasses, excludedClassPatterns);

    AgentBuilder agentBuilder =
        new AgentBuilder.Default()
            .ignore(excludeMatcher)
            .disableClassFormatChanges()
            .with(
                new AgentBuilder.InjectionStrategy.UsingInstrumentation(
                    instrumentation, new java.io.File(System.getProperty("java.io.tmpdir"))))
            .with(
                buildListener());

    // The transformer must be retransform-capable so agentmain can revisit classes loaded
    // before attach. The eager scan of every loaded class stays opt-in; otherwise discovery
    // is empty and retransformLoadedClasses() drives the batch one class at a time.
    AgentBuilder.RedefinitionListenable.WithImplicitDiscoveryStrategy redefinable =
        agentBuilder
            .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
            .with(AgentBuilder.RedefinitionStrategy.BatchAllocator.ForFixedSize.ofSize(1));
    if (eagerRetransform) {
      agentBuilder = redefinable;
    } else {
      agentBuilder =
          redefinable.with(
              new AgentBuilder.RedefinitionStrategy.DiscoveryStrategy.Explicit(
                  java.util.Collections.<Class<?>>emptySet()));
    }

    // If onlyInterceptPackages is specified, only match classes in those packages
    net.bytebuddy.matcher.ElementMatcher.Junction<TypeDescription> packageAllowMatcher =
        buildPackageAllowMatcher();

    TypeExistenceChecker checker = new TypeExistenceChecker(instrumentation);

    // Group definitions that select the same classes and weave with the same advice. The advice
    // dispatches to every matching interceptor itself, so weaving it once per method is enough and
    // weaving it again runs the method body and every callback once per copy. Grouping here instead
    // of per-class keeps the per-class transform cost flat when thousands of groups exist.
    java.util.Map<String, java.util.List<InterceptorDefinition>> weaveGroups = buildWeaveGroups();

    // Advice.to() parses and validates the advice class. Doing that once per advice class instead of
    // once per woven class keeps the per-class transform cost flat when thousands of groups exist.
    final java.util.Map<Class<?>, net.bytebuddy.asm.Advice> adviceByClass = new java.util.HashMap<>();
    agentBuilder =
        registerGroupTransformers(agentBuilder, weaveGroups, packageAllowMatcher, checker, adviceByClass);

    // Introductions go on their own chain, installed un-resettably and applied when a type is first
    // defined. The interceptor chain above is retransform-only and calls disableClassFormatChanges(),
    // which forbids shaping a class's interface list; an introduction needs exactly that, and the
    // JVM refuses to add interfaces to a type it has already loaded or frozen. A type that is
    // already loaded therefore gets no introduction — that is a JVM limit, not a bug here, and the
    // class has to be reached before it loads for the mixin to take.
    installIntroductionChain(instrumentation, excludeMatcher);

    resettable = agentBuilder.installOn(instrumentation);
    installedGeneration = registryGeneration();
    log.info(
        "WeaverTransformer installed with {} interceptor definitions and {} introductions",
        registry.getAllDefinitions().size(),
        introductionRegistry == null ? 0 : introductionRegistry.getAllDefinitions().size());
  }

  /**
   * Installs the self-designed engine as the weaver for interceptor definitions.
   *
   * <p>This is the production path: the engine rewrites each selected method with a single
   * {@code invokestatic} per protocol step, leaving the target method small enough for HotSpot to
   * keep optimising it. Class discovery, the ignore rules and retransform batching are the
   * engine's own ({@link com.github.cc11001100.weavergirl.weave.SelfTransformer}).
   *
   * <p>Introductions stay on the agent builder chain: a mixin adds interfaces and methods to a
   * type, which the engine does not do, and the JVM refuses to add an interface to a frozen type,
   * so that path is unchanged.
   *
   * @param eagerRetransform whether already-loaded classes should be revisited now
   */
  /**
   * Hand the engine an instruction-level rewriter that also routes direct field reads and writes.
   *
   * <p>An accessor rewrite only sees {@code getX}/{@code setX}; a field a plugin needs may be
   * touched inside any method body. A field definition (a {@code FieldInterceptor} with a {@code
   * FieldPointcut}) turns into {@code FieldAccessWeaver} plans, and the class is rewritten on both
   * the definition and retransform paths.
   *
   * <p>This is opt-in: set {@code -Dweavergirl.weave.fieldAccess=true}. A deployment that only
   * uses accessors should not pay for rewriting every {@code getfield}/{@code putfield}.
   *
   * <p>Only matchers that can be decided from the class name and the constant pool are planned on
   * the definition path. {@code ANNOTATION}, {@code SUPER_CLASS} and {@code INTERFACE} class
   * matchers need the loaded type; such a definition is picked up when the class is retransformed,
   * because this runs on every install/registry change and the project's retransform scan revisits
   * loaded classes whenever the pointcut cannot be decided eagerly.
   */
  /**
   * Wires the registered {@link com.github.cc11001100.weavergirl.api.probe.InstructionProbe} into
   * the engine.
   *
   * <p>Only the event families a probe asked for are woven, and only into the classes it accepts.
   * Each family maps to the matching weaver; the shared landing point is
   * {@link InstructionProbeHooks#onEvent}, which boxes nothing further and dispatches by ordinal.
   * A reload replaces the previous probe's weavers, so a plugin that re-registers or unloads does
   * not stack a second copy.
   */
  private void installInstructionProbes() {
    final com.github.cc11001100.weavergirl.weave.SelfTransformer engine = selfTransformer;
    final com.github.cc11001100.weavergirl.api.probe.InstructionProbe[] probes =
        InstructionProbeHooks.probes();
    final long revision = InstructionProbeHooks.revision();
    final boolean listenersPresent =
        ClassDependencyHooks.listeners().length > 0
            || SinkSensorHooks.sensors().length > 0
            || SinkSensorHooks.callSiteSensors().length > 0;
    if (engine != null && revision == installedProbeRevision && !listenersPresent) {
      return;
    }
    installedProbeRevision = revision;
    if (engine == null) {
      return;
    }
    final String hookOwner = InstructionProbeHooks.class.getName().replace('.', '/');
    // The union of every registered probe's families. Only the last probe used to be read, so a
    // product that registered two probes — one for branches, one for lines — silently got only the
    // second probe's weavers. A weaver shared by any probe is woven once and the hook dispatches to
    // each probe that asked for that family.
    final java.util.Set<com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event> wanted =
        new java.util.HashSet<>();
    // The families come from the registration snapshot, so a probe whose events() throws is
    // already contained at registration rather than taking this install down with it.
    for (com.github.cc11001100.weavergirl.api.probe.InstructionProbe registered : probes) {
      com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event[] declared =
          InstructionProbeHooks.eventsOf(registered);
      if (declared != null) {
        java.util.Collections.addAll(wanted, declared);
      }
    }
    // The per-class acceptance still asks each probe individually; a class is woven when any
    // registered probe accepts it — see `acceptsAny` below.
    final java.util.function.Predicate<String> acceptsAny =
        (internalName) -> acceptsAnyProbe(probes, internalName);

    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.ARITHMETIC)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.ArithmeticWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.ArithmeticWeaver.Plan(
                              null, null, hookOwner, "arithmetic")))
                  : classFile);
    }
    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.CONVERSION)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.ConversionWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.ConversionWeaver.Plan(
                              null, null, hookOwner, "conversion")))
                  : classFile);
    }
    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.BRANCH)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.BranchWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.BranchWeaver.Plan(
                              null, null, hookOwner, "branch")))
                  : classFile);
    }
    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.SWITCH)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.SwitchWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.SwitchWeaver.Plan(
                              null, null, hookOwner, "switchKey", "switchArm")))
                  : classFile);
    }
    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.ALLOCATION)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.AllocationWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.AllocationWeaver.Plan(
                              null, null, hookOwner, "allocation", "constructed")))
                  : classFile);
    }
    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.ARRAY_ACCESS)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.ArrayAccessWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.ArrayAccessWeaver.Plan(
                              null, null, hookOwner, "arrayLoad", "arrayStore", "arrayLength")))
                  : classFile);
    }
    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.MONITOR)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.MonitorWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.MonitorWeaver.Plan(
                              null, null, hookOwner, "monitorEnter", "monitorExit", false)))
                  : classFile);
    }
    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.CONSTANT)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.ConstantWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.ConstantWeaver.Plan(
                              null, null, hookOwner, "constant")))
                  : classFile);
    }
    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.LOCAL)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.LocalWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.LocalWeaver.Plan(
                              null, null, hookOwner, "local")))
                  : classFile);
    }
    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.CATCH)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.CatchWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.CatchWeaver.Plan(
                              null, null, hookOwner, "caught")))
                  : classFile);
    }
    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.THROW)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.ThrowWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.ThrowWeaver.Plan(
                              null, null, hookOwner, "thrown")))
                  : classFile);
    }
    // 1.1.0: the eight weavers that were engine-only. Each already existed and was tested; none
    // had a plugin-facing path, so a probe could see a branch but not the line it ran on, a
    // method's calls but not their arguments. They share the same extra-weaver extension point.
    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.LINE)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.LineWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.LineWeaver.Plan(
                              null, null, hookOwner, "line", true)))
                  : classFile);
    }
    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.LOOP)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.LoopWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.LoopWeaver.Plan(
                              null, null, hookOwner, "loop")))
                  : classFile);
    }
    if (wanted.contains(
        com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.TYPE_CHECK)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.TypeCheckWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.TypeCheckWeaver.Plan(
                              null, null, hookOwner, "instanceOf", "cast")))
                  : classFile);
    }
    if (wanted.contains(
        com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.CLASS_CONSTANT)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.ClassConstantWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.ClassConstantWeaver.Plan(
                              null, null, hookOwner, "classConstant")))
                  : classFile);
    }
    if (wanted.contains(
        com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.NUMERIC_CONSTANT)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.NumericConstantWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.NumericConstantWeaver.Plan(
                              null, null, hookOwner, "numericConstant")))
                  : classFile);
    }
    if (wanted.contains(
        com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.DYNAMIC_CONSTANT)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.DynamicConstantWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.DynamicConstantWeaver.Plan(
                              null, null, hookOwner, "methodHandle", "dynamicConstant")))
                  : classFile);
    }
    // A call site is reported per callee, so the probe's matcher cannot narrow it: the target is
    // every method the probe accepts and the plan matches any callee. A probe that wants this
    // should say so through its `wants` matcher, which is the only lever it has.
    if (wanted.contains(
        com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.CALL_ARGS)) {
      final java.util.List<com.github.cc11001100.weavergirl.weave.CallArgsWeaver.Plan> callArgsPlans =
          callArgsPlans(probes, hookOwner, com.github.cc11001100.weavergirl.api.probe
              .InstructionProbe.Event.CALL_ARGS);
      if (!callArgsPlans.isEmpty()) {
        engine.addExtraWeaver(
            (internalName, loader, loaded, classFile) ->
                acceptsAny.test(internalName)
                    ? com.github.cc11001100.weavergirl.weave.CallArgsWeaver.weave(
                        classFile,
                        java.util.Collections.singletonList(
                            new com.github.cc11001100.weavergirl.weave.CallArgsWeaver.Target(
                                null, null)),
                        callArgsPlans)
                    : classFile);
      }
    }
    if (wanted.contains(
        com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.CALL_RETURN)) {
      final java.util.List<com.github.cc11001100.weavergirl.weave.CallReturnWeaver.Plan>
          returnPlans =
              callReturnPlans(
                  probes,
                  hookOwner,
                  // The throw report rides on the same weaver: the wrapper that parks the return
                  // value is the wrapper that observes the throw.
                  wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe
                      .Event.CALL_THROW));
      if (!returnPlans.isEmpty()) {
        engine.addExtraWeaver(
            (internalName, loader, loaded, classFile) ->
                acceptsAny.test(internalName)
                    ? com.github.cc11001100.weavergirl.weave.CallReturnWeaver.weave(
                        classFile,
                        java.util.Collections.singletonList(
                            new com.github.cc11001100.weavergirl.weave.CallReturnWeaver.Target(
                                null, null)),
                        returnPlans)
                    : classFile);
      }
    } else if (wanted.contains(
        com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.CALL_THROW)) {
      // A probe that wants only the throw path still needs the same wrapper; it is narrowed the
      // same way, but its return hook is a no-op landing point, so no CALL_RETURN event fires.
      final java.util.List<com.github.cc11001100.weavergirl.weave.CallReturnWeaver.Plan>
          throwOnlyPlans = callReturnPlans(probes, hookOwner, false);
      final java.util.List<com.github.cc11001100.weavergirl.weave.CallReturnWeaver.Plan>
          throwPlans = new java.util.ArrayList<>(throwOnlyPlans.size());
      for (com.github.cc11001100.weavergirl.weave.CallReturnWeaver.Plan plan : throwOnlyPlans) {
        throwPlans.add(
            new com.github.cc11001100.weavergirl.weave.CallReturnWeaver.Plan(
                plan.calleeOwner(), plan.calleeName(), plan.calleeDescriptor(),
                hookOwner, "callReturnIgnored", "callThrow"));
      }
      if (!throwPlans.isEmpty()) {
        engine.addExtraWeaver(
            (internalName, loader, loaded, classFile) ->
                acceptsAny.test(internalName)
                    ? com.github.cc11001100.weavergirl.weave.CallReturnWeaver.weave(
                        classFile,
                        java.util.Collections.singletonList(
                            new com.github.cc11001100.weavergirl.weave.CallReturnWeaver.Target(
                                null, null)),
                        throwPlans)
                    : classFile);
      }
    }
    // The trace-grade call family: CallWeaver FULL gives callee identity + elapsed nanoseconds +
    // the throwable, which the argument-capture families do not (they report values, not timing).
    // Narrowed by calleeNarrowing like the other call-site families.
    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.CALL)) {
      final java.util.List<com.github.cc11001100.weavergirl.weave.CallWeaver.Plan> callPlans =
          callPlans(probes, hookOwner);
      if (!callPlans.isEmpty()) {
        engine.addExtraWeaver(
            (internalName, loader, loaded, classFile) ->
                acceptsAny.test(internalName)
                    ? com.github.cc11001100.weavergirl.weave.CallWeaver.weave(
                        classFile,
                        java.util.Collections.singletonList(
                            new com.github.cc11001100.weavergirl.weave.CallWeaver.Target(
                                null, null)),
                        callPlans)
                    : classFile);
      }
    }
    final com.github.cc11001100.weavergirl.api.probe.ClassDependencyListener[] listeners =
        ClassDependencyHooks.listeners();
    if (listeners.length > 0) {
      final java.util.Set<String> scanned = java.util.concurrent.ConcurrentHashMap.newKeySet();
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) -> {
            String dotted = internalName.replace('/', '.');
            if (scanned.contains(dotted)) {
              return classFile;
            }
            // Scan once per class: definition and retransform both reach this weaver.
            for (int i = 0; i < listeners.length; i++) {
              final com.github.cc11001100.weavergirl.api.probe.ClassDependencyListener listener =
                  listeners[i];
              final java.util.Set<String> seen = new java.util.LinkedHashSet<>();
              final boolean[] first = {true};
              com.github.cc11001100.weavergirl.weave.ClassDependencyWeaver.weave(
                  classFile,
                  new com.github.cc11001100.weavergirl.weave.ClassDependencyWeaver.Plan(
                      (self, kind, owner) -> seen.add(kind + ":" + owner.replace('/', '.')), null));
              if (!seen.isEmpty()) {
                try {
                  listener.onDependencies(dotted, new java.util.ArrayList<>(seen));
                } catch (Throwable ignored) {
                  // A listener must never abort a transform.
                }
              }
            }
            scanned.add(dotted);
            return classFile;
          });
    }
    // Taint sink checks declared by a plugin (SinkSensor): the weaver emits Taint.sink into the
    // body, so a value reaches the finding pipeline before the method runs. Registered here, before
    // the retransform scan, for the same reason as the other instruction weavers.
    final com.github.cc11001100.weavergirl.api.probe.SinkSensor[] sinkSensors =
        SinkSensorHooks.sensors();
    if (sinkSensors.length > 0) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) -> {
            java.util.List<com.github.cc11001100.weavergirl.weave.SinkSensorWeaver.Plan> plans =
                sinkPlansFor(internalName, loaded, classFile, sinkSensors);
            if (plans.isEmpty()) {
              return classFile;
            }
            return com.github.cc11001100.weavergirl.weave.SinkSensorWeaver.weave(classFile, plans);
          });
    }
    // Call-site sink checks (CallSiteSensor): the arguments of a callee the product does not own.
    final com.github.cc11001100.weavergirl.api.probe.CallSiteSensor[] callSiteSensors =
        SinkSensorHooks.callSiteSensors();
    if (callSiteSensors.length > 0) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) -> {
            java.util.List<com.github.cc11001100.weavergirl.weave.CallSiteSinkWeaver.Plan> plans =
                callSitePlansFor(callSiteSensors);
            if (plans.isEmpty()) {
              return classFile;
            }
            return com.github.cc11001100.weavergirl.weave.CallSiteSinkWeaver.weave(
                classFile,
                java.util.Collections.singletonList(
                    new com.github.cc11001100.weavergirl.weave.CallSiteSinkWeaver.Target(
                        null, null)),
                plans);
          });
    }
    if (wanted.contains(com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.INVOKEDYNAMIC)) {
      engine.addExtraWeaver(
          (internalName, loader, loaded, classFile) ->
              acceptsAny.test(internalName)
                  ? com.github.cc11001100.weavergirl.weave.IndifiedCallWeaver.weave(
                      classFile,
                      java.util.Collections.singletonList(
                          new com.github.cc11001100.weavergirl.weave.IndifiedCallWeaver.Plan(
                              null, null, hookOwner, "indy")))
                  : classFile);
    }
    if (wanted.contains(
        com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.FIELD_ACCESS)) {
      // A probe may narrow to specific fields (fieldNarrowing); the default (null) observes every
      // field access in an accepted class, as before.
      final java.util.List<com.github.cc11001100.weavergirl.weave.FieldAccessWeaver.Plan>
          fieldPlans = fieldAccessPlans(probes, hookOwner);
      if (!fieldPlans.isEmpty()) {
        engine.addExtraWeaver(
            (internalName, loader, loaded, classFile) ->
                acceptsAny.test(internalName)
                    ? com.github.cc11001100.weavergirl.weave.FieldAccessWeaver.weave(
                        classFile, fieldPlans)
                    : classFile);
      }
    }
  }

  /** Builds the call-site plans from every registered sensor. */
  private static java.util.List<com.github.cc11001100.weavergirl.weave.CallSiteSinkWeaver.Plan>
      callSitePlansFor(
          com.github.cc11001100.weavergirl.api.probe.CallSiteSensor[] sensors) {
    java.util.List<com.github.cc11001100.weavergirl.weave.CallSiteSinkWeaver.Plan> plans =
        new java.util.ArrayList<>(sensors.length);
    for (int i = 0; i < sensors.length; i++) {
      java.util.List<com.github.cc11001100.weavergirl.api.probe.CallSiteSensor.CallSite> sites;
      try {
        sites = sensors[i].sites();
      } catch (Throwable unavailable) {
        continue;
      }
      if (sites == null) {
        continue;
      }
      for (int s = 0; s < sites.size(); s++) {
        com.github.cc11001100.weavergirl.api.probe.CallSiteSensor.CallSite site = sites.get(s);
        if (site == null || site.calleeOwner() == null || site.calleeName() == null) {
          continue;
        }
        plans.add(
            new com.github.cc11001100.weavergirl.weave.CallSiteSinkWeaver.Plan(
                site.calleeOwner().replace('.', '/'),
                site.calleeName(),
                site.calleeDescriptor(),
                site.sinkKind(),
                site.argumentIndexes(),
                site.checksReturnValue(),
                site.blocksOnHit()));
      }
    }
    return plans;
  }

  /** Builds one weaver plan per declared sink site in a class. */
  private static java.util.List<com.github.cc11001100.weavergirl.weave.SinkSensorWeaver.Plan>
      sinkPlansFor(
          String internalName,
          Class<?> loaded,
          byte[] classFile,
          com.github.cc11001100.weavergirl.api.probe.SinkSensor[] sensors) {
    String dotted = internalName.replace('/', '.');
    java.util.List<com.github.cc11001100.weavergirl.weave.SinkSensorWeaver.Plan> plans =
        new java.util.ArrayList<>(sensors.length);
    for (int i = 0; i < sensors.length; i++) {
      com.github.cc11001100.weavergirl.api.probe.SinkSensor sensor = sensors[i];
      try {
        if (!sensor.wants(dotted)) {
          continue;
        }
      } catch (Throwable undecidable) {
        continue;
      }
      java.util.List<com.github.cc11001100.weavergirl.api.probe.SinkSensor.SinkSite> sites;
      try {
        sites = sensor.sites();
      } catch (Throwable unavailable) {
        continue;
      }
      if (sites == null) {
        continue;
      }
      java.util.Set<String> seen = new java.util.HashSet<>();
      for (int s = 0; s < sites.size(); s++) {
        com.github.cc11001100.weavergirl.api.probe.SinkSensor.SinkSite site = sites.get(s);
        if (site == null || !siteSelects(site, dotted, loaded, classFile)) {
          continue;
        }
        // One plan per (method, kind, target set): a site registered twice must not double-report.
        java.util.List<Integer> arguments = new java.util.ArrayList<>();
        boolean returnValue = false;
        boolean receiver = false;
        boolean rejectOnHit = false;
        for (com.github.cc11001100.weavergirl.api.probe.SinkSensor.SinkSite.Target target
            : site.targets()) {
          if (target == null) {
            continue;
          }
          if (target.rejectsOnHit()) {
            rejectOnHit = true;
          }
          if (target.isReturnValue()) {
            returnValue = true;
          } else if (target.isReceiver()) {
            receiver = true;
          } else {
            arguments.add(target.argumentIndex());
          }
        }
        int[] indexes = new int[arguments.size()];
        for (int a = 0; a < indexes.length; a++) {
          indexes[a] = arguments.get(a);
        }
        // The argument list is flattened into the key explicitly. Concatenating the array directly
        // would append its identity hash, so two sites with the same arguments would key differently
        // and the de-duplication below would never fire.
        String key =
            site.methodName() + '|' + site.sinkKind() + '|' + java.util.Arrays.toString(indexes)
                + '|' + returnValue + '|' + receiver + '|' + rejectOnHit;
        if (!seen.add(key)) {
          continue;
        }
        plans.add(
            new com.github.cc11001100.weavergirl.weave.SinkSensorWeaver.Plan(
                internalName, site.methodName(), null, site.sinkKind(), indexes, returnValue,
                receiver, rejectOnHit));
      }
    }
    return plans;
  }

  /**
   * Whether a sink site selects the class being woven.
   *
   * <p>An exact name is compared directly. A matcher that needs the type (a superclass, an
   * interface, a package pattern) is answered reflectively when the class is already loaded (the
   * retransform path). On the definition path the class is mid-definition and cannot be loaded,
   * so such a site is picked up by the retransform pass — the same rule the interceptor registry
   * follows.
   */
  private static boolean siteSelects(
      com.github.cc11001100.weavergirl.api.probe.SinkSensor.SinkSite site,
      String dotted,
      Class<?> loaded,
      byte[] classFile) {
    com.github.cc11001100.weavergirl.api.matcher.ClassMatcher matcher = site.classMatcher();
    if (matcher == null) {
      return dotted.equals(site.className());
    }
    if (matcher.matches(dotted)) {
      return true;
    }
    // The definition path has no loaded type, but the class file names its superclass and
    // interfaces. Walking those names over the class path answers bySuperClass/byInterface
    // without defining the class - the same rule the interceptor registry follows, so a sink
    // declared on a framework base reaches the container's subclass on its first load.
    if (classFile != null) {
      String superName = null;
      String[] interfaces = null;
      try {
        org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(classFile);
        superName = reader.getSuperName();
        interfaces = reader.getInterfaces();
      } catch (Throwable unreadable) {
        // keep the null header: the matcher answers false
      }
      if (superName != null || (interfaces != null && interfaces.length > 0)) {
        if (com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry
            .matchesHierarchyNames(matcher, superName, interfaces)) {
          return true;
        }
      }
    }
    if (loaded != null) {
      try {
        return matcher.matches(loaded);
      } catch (Throwable undecidable) {
        return false;
      }
    }
    return false;
  }


  /**
   * Whether any registered probe accepts a class, resolved through each probe's own matcher.
   *
   * <p>The family weave is the union across probes, so acceptance has to be the union too: a class
   * accepted only by the probe that asked for {@code LINE} must still be woven for that family,
   * even when another probe registered later would decline it.
   */
  private static boolean acceptsAnyProbe(
      com.github.cc11001100.weavergirl.api.probe.InstructionProbe[] probes, String internalName) {
    String dotted = internalName.replace('/', '.');
    for (int i = 0; i < probes.length; i++) {
      try {
        if (probes[i].wants(dotted)) {
          return true;
        }
      } catch (Throwable ignored) {
        // A probe that cannot decide must not stop the transform; skip it.
      }
    }
    return false;
  }

  /**
   * Whether any probe asks for a family by name.
   *
   * <p>Used when a family is only woven if some probe declared it; the narrowing helpers read the
   * family and then collect the selectors, so an unrequested family stays unrequested even when
   * other probes registered.
   */
  private static boolean anyProbeWantsFamily(
      com.github.cc11001100.weavergirl.api.probe.InstructionProbe[] probes,
      com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event family) {
    for (int i = 0; i < probes.length; i++) {
      try {
        com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event[] declared =
            probes[i].events();
        if (declared == null) {
          continue;
        }
        for (int e = 0; e < declared.length; e++) {
          if (declared[e] == family) {
            return true;
          }
        }
      } catch (Throwable ignored) {
        // A probe that cannot decide must not stop the transform; skip it.
      }
    }
    return false;
  }

  /**
   * Builds the call-site plans from the probes that declared one of {@code families}, narrowed by
   * each probe's {@link com.github.cc11001100.weavergirl.api.probe.InstructionProbe#calleeNarrowing}.
   *
   * <p>A probe that returns {@code null} keeps the historical "any callee" behaviour: one
   * wildcard plan is emitted. A probe that names callees contributes one plan per named callee, so
   * a hot application is woven only where the probe actually cares. When no plan results (every
   * probe narrowed to nothing), the call-site family is not woven at all.
   */
  private static java.util.List<com.github.cc11001100.weavergirl.weave.CallArgsWeaver.Plan>
      callArgsPlans(
          com.github.cc11001100.weavergirl.api.probe.InstructionProbe[] probes,
          final String hookOwner,
          com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event... families) {
    java.util.List<com.github.cc11001100.weavergirl.weave.CallArgsWeaver.Plan> plans =
        new java.util.ArrayList<>();
    for (int i = 0; i < probes.length; i++) {
      if (!declaresAny(probes[i], families)) {
        continue;
      }
      com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Callee[] narrowed;
      try {
        narrowed = probes[i].calleeNarrowing();
      } catch (Throwable ignored) {
        narrowed = null;
      }
      if (narrowed == null || narrowed.length == 0) {
        plans.add(
            new com.github.cc11001100.weavergirl.weave.CallArgsWeaver.Plan(
                null, null, null, hookOwner, "callArgs"));
        continue;
      }
      for (int c = 0; c < narrowed.length; c++) {
        com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Callee callee = narrowed[c];
        if (callee == null) {
          continue;
        }
        plans.add(
            new com.github.cc11001100.weavergirl.weave.CallArgsWeaver.Plan(
                callee.owner() == null ? null : callee.owner().replace('.', '/'),
                callee.name(),
                callee.descriptor(),
                hookOwner,
                "callArgs"));
      }
    }
    return plans;
  }

  /**
   * Builds the call-return plans from the probes that declared {@link
   * com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event#CALL_RETURN} (or
   * {@code CALL_THROW}), narrowed by {@code calleeNarrowing}.
   */
  private static java.util.List<com.github.cc11001100.weavergirl.weave.CallReturnWeaver.Plan>
      callReturnPlans(
          com.github.cc11001100.weavergirl.api.probe.InstructionProbe[] probes,
          final String hookOwner,
          final boolean alsoThrow) {
    java.util.List<com.github.cc11001100.weavergirl.weave.CallReturnWeaver.Plan> plans =
        new java.util.ArrayList<>();
    for (int i = 0; i < probes.length; i++) {
      if (!declaresAny(
          probes[i],
          com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.CALL_RETURN,
          com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.CALL_THROW)) {
        continue;
      }
      com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Callee[] narrowed;
      try {
        narrowed = probes[i].calleeNarrowing();
      } catch (Throwable ignored) {
        narrowed = null;
      }
      if (narrowed == null || narrowed.length == 0) {
        plans.add(
            new com.github.cc11001100.weavergirl.weave.CallReturnWeaver.Plan(
                null, null, null, hookOwner, "callReturn", alsoThrow ? "callThrow" : null));
        continue;
      }
      for (int c = 0; c < narrowed.length; c++) {
        com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Callee callee = narrowed[c];
        if (callee == null) {
          continue;
        }
        plans.add(
            new com.github.cc11001100.weavergirl.weave.CallReturnWeaver.Plan(
                callee.owner() == null ? null : callee.owner().replace('.', '/'),
                callee.name(),
                callee.descriptor(),
                hookOwner,
                "callReturn",
                alsoThrow ? "callThrow" : null));
      }
    }
    return plans;
  }

  /**
   * Builds the field-access plans from the probes that declared {@link
   * com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event#FIELD_ACCESS}, narrowed by
   * {@code fieldNarrowing}.
   */
  private static java.util.List<com.github.cc11001100.weavergirl.weave.FieldAccessWeaver.Plan>
      fieldAccessPlans(
          com.github.cc11001100.weavergirl.api.probe.InstructionProbe[] probes,
          final String hookOwner) {
    java.util.List<com.github.cc11001100.weavergirl.weave.FieldAccessWeaver.Plan> plans =
        new java.util.ArrayList<>();
    for (int i = 0; i < probes.length; i++) {
      if (!declaresAny(
          probes[i], com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.FIELD_ACCESS)) {
        continue;
      }
      com.github.cc11001100.weavergirl.api.probe.InstructionProbe.FieldSelector[] narrowed;
      try {
        narrowed = probes[i].fieldNarrowing();
      } catch (Throwable ignored) {
        narrowed = null;
      }
      if (narrowed == null) {
        plans.add(
            new com.github.cc11001100.weavergirl.weave.FieldAccessWeaver.Plan(
                (String) null, (String) null, hookOwner, null, null, "fieldAccess"));
        continue;
      }
      for (int f = 0; f < narrowed.length; f++) {
        com.github.cc11001100.weavergirl.api.probe.InstructionProbe.FieldSelector field =
            narrowed[f];
        if (field == null) {
          continue;
        }
        plans.add(
            new com.github.cc11001100.weavergirl.weave.FieldAccessWeaver.Plan(
                field.owner() == null ? null : field.owner().replace('.', '/'),
                field.name(),
                hookOwner,
                null,
                null,
                "fieldAccess"));
      }
    }
    return plans;
  }

  /**
   * Builds the trace-grade call plans ({@code CallWeaver} FULL) from the probes that declared
   * {@code Event.CALL}, narrowed by each probe's {@code calleeNarrowing}. A probe that narrows to
   * nothing contributes no plan; a probe that returns {@code null} keeps "any callee".
   */
  private static java.util.List<com.github.cc11001100.weavergirl.weave.CallWeaver.Plan> callPlans(
      com.github.cc11001100.weavergirl.api.probe.InstructionProbe[] probes,
      final String hookOwner) {
    java.util.List<com.github.cc11001100.weavergirl.weave.CallWeaver.Plan> plans =
        new java.util.ArrayList<>();
    for (int i = 0; i < probes.length; i++) {
      if (!declaresAny(
          probes[i], com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event.CALL)) {
        continue;
      }
      com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Callee[] narrowed;
      try {
        narrowed = probes[i].calleeNarrowing();
      } catch (Throwable ignored) {
        narrowed = null;
      }
      if (narrowed == null || narrowed.length == 0) {
        plans.add(fullCallPlan(null, null, null, hookOwner));
        continue;
      }
      for (int c = 0; c < narrowed.length; c++) {
        com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Callee callee = narrowed[c];
        if (callee != null) {
          plans.add(
              fullCallPlan(
                  callee.owner() == null ? null : callee.owner().replace('.', '/'),
                  callee.name(),
                  callee.descriptor(),
                  hookOwner));
        }
      }
    }
    return plans;
  }

  /** One {@code CallWeaver} FULL plan routing before/after/throw to the probe landing points. */
  private static com.github.cc11001100.weavergirl.weave.CallWeaver.Plan fullCallPlan(
      String calleeOwner, String calleeName, String calleeDescriptor, String hookOwner) {
    return new com.github.cc11001100.weavergirl.weave.CallWeaver.Plan(
        calleeOwner,
        calleeName,
        calleeDescriptor,
        hookOwner,
        "callBefore",
        "callAfter",
        "callThrew",
        com.github.cc11001100.weavergirl.weave.CallWeaver.Style.FULL);
  }

  /** Whether a probe declared any of the given families. */
  private static boolean declaresAny(
      com.github.cc11001100.weavergirl.api.probe.InstructionProbe probe,
      com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event... families) {
    com.github.cc11001100.weavergirl.api.probe.InstructionProbe.Event[] declared;
    try {
      declared = probe.events();
    } catch (Throwable ignored) {
      return false;
    }
    if (declared == null) {
      return false;
    }
    for (int e = 0; e < declared.length; e++) {
      for (int f = 0; f < families.length; f++) {
        if (declared[e] == families[f]) {
          return true;
        }
      }
    }
    return false;
  }

  private void installFieldAccessRewriter(
      java.util.List<InterceptorDefinition> interceptorDefinitions) {
    if (selfTransformer == null
        || interceptorDefinitions == null
        || interceptorDefinitions.isEmpty()
        || !Boolean.getBoolean("weavergirl.weave.fieldAccess")) {
      return;
    }
    final java.util.List<InterceptorDefinition> fieldDefinitions =
        new java.util.ArrayList<>(interceptorDefinitions.size());
    for (int i = 0; i < interceptorDefinitions.size(); i++) {
      InterceptorDefinition definition = interceptorDefinitions.get(i);
      if (definition.getAdviceMode() != InterceptorDefinition.AdviceMode.FIELD
          || !(definition.getInterceptor()
              instanceof com.github.cc11001100.weavergirl.api.interceptor.FieldInterceptor)) {
        continue;
      }
      fieldDefinitions.add(definition);
    }
    if (fieldDefinitions.isEmpty()) {
      return;
    }
    selfTransformer.addExtraWeaver(
        (className, classLoader, loaded, classFile) -> {
          java.util.List<com.github.cc11001100.weavergirl.weave.FieldAccessWeaver.Plan> plans =
              fieldPlansFor(className, loaded, fieldDefinitions);
          if (plans.isEmpty()) {
            return classFile;
          }
          return com.github.cc11001100.weavergirl.weave.FieldAccessWeaver.weave(classFile, plans);
        });
  }

  /** Builds the FieldAccessWeaver plans whose class criterion matches {@code className}. */
  private java.util.List<com.github.cc11001100.weavergirl.weave.FieldAccessWeaver.Plan>
      fieldPlansFor(
          String className,
          Class<?> loaded,
          java.util.List<InterceptorDefinition> fieldDefinitions) {
    String dottedName = className.replace('/', '.');
    java.util.List<com.github.cc11001100.weavergirl.weave.FieldAccessWeaver.Plan> plans =
        new java.util.ArrayList<>(fieldDefinitions.size());
    for (int i = 0; i < fieldDefinitions.size(); i++) {
      InterceptorDefinition definition = fieldDefinitions.get(i);
      com.github.cc11001100.weavergirl.api.matcher.ClassMatcher classMatcher =
          definition.getPointcut().getClassMatcher();
      // A matcher that needs the loaded type is decided against it; the definition path only sees
      // a name. Loading the class here is safe — this runs during a real transform.
      if (!classMatcher.matches(dottedName)
          && (loaded == null || !classMatcher.matches(loaded))) {
        continue;
      }
      com.github.cc11001100.weavergirl.api.interceptor.FieldInterceptor interceptor =
          (com.github.cc11001100.weavergirl.api.interceptor.FieldInterceptor)
              definition.getInterceptor();
      com.github.cc11001100.weavergirl.api.pointcut.FieldPointcut[] pointcuts =
          interceptor.fieldPointcuts();
      if (pointcuts == null) {
        continue;
      }
      for (int p = 0; p < pointcuts.length; p++) {
        com.github.cc11001100.weavergirl.api.matcher.FieldMatcher fieldMatcher =
            pointcuts[p].getFieldMatcher();
        com.github.cc11001100.weavergirl.api.matcher.FieldMatcher.MatchType type =
            fieldMatcher.getMatchType();
        // FieldAccessWeaver plans name one exact field. Annotation and access-kind matchers need
        // the field list or the instruction opcode, which a plan cannot express; those stay on
        // the accessor path so a plugin is never silently half-rewritten.
        if (type != com.github.cc11001100.weavergirl.api.matcher.FieldMatcher.MatchType.EXACT_NAME
            && type
                != com.github.cc11001100.weavergirl.api.matcher.FieldMatcher.MatchType.TYPE) {
          continue;
        }
        if (type == com.github.cc11001100.weavergirl.api.matcher.FieldMatcher.MatchType.TYPE) {
          // A type matcher selects any field of that type: plan each declared field that matches.
          if (loaded == null) {
            continue;
          }
          for (java.lang.reflect.Field field : loaded.getDeclaredFields()) {
            if (fieldMatcher.matches(field.getName(), field.getType().getName())) {
              plans.add(fieldPlan(className, field.getName()));
            }
          }
          continue;
        }
        plans.add(fieldPlan(className, fieldMatcher.getPattern()));
      }
    }
    return plans;
  }

  private com.github.cc11001100.weavergirl.weave.FieldAccessWeaver.Plan fieldPlan(
      String ownerInternalName, String fieldName) {
    return new com.github.cc11001100.weavergirl.weave.FieldAccessWeaver.Plan(
        ownerInternalName,
        fieldName,
        FieldAccessHooks.class.getName().replace('.', '/'),
        "read",
        "write");
  }

  private void installSelfDesignedEngine(boolean eagerRetransform) {
    // Always a fresh mutable list: the configured list may be unmodifiable (Collections.emptyList()
    // is a common default), and appending the agent's own namespace must not depend on that.
    java.util.List<String> excluded =
        new java.util.ArrayList<>(
            excludedClassPatterns == null ? java.util.Collections.<String>emptyList()
                : excludedClassPatterns);
    if (ignoreAgentClasses) {
      // The agent's own packages, not the whole weavergirl. namespace: application-style classes
      // (the bundled sample's …weavergirl.sample.app.TargetService, a product's own tree) live in
      // that namespace and must stay weavable. Mirrors TransformIgnorePolicy and
      // SelfWeavePlanner.protectedAgentPackages() (which the engine applies to its own set).
      for (String agentPackage : PROTECTED_AGENT_PACKAGES) {
        excluded.add(agentPackage);
      }
    }
    // Class names are stored dotted for the failure hook and internal for the engine.
    java.util.Map<String, Throwable> forcedByInternalName = new java.util.HashMap<>();
    for (java.util.Map.Entry<String, Throwable> entry : FORCED_FAILURES.entrySet()) {
      forcedByInternalName.put(entry.getKey().replace('.', '/'), entry.getValue());
    }
    selfTransformer =
        SelfWeavePlanner.install(
            registry,
            instrumentation,
            excluded,
            ignoreAgentClasses,
            forcedByInternalName,
            (failedClassName, failure) ->
                noteTransformFailure(failedClassName.replace('/', '.'), failure),
            introductionRegistry);
    installedGeneration = registryGeneration();
    // The revision installed before the retransform scan below: a sensor registered while the
    // engine is up is exactly what must make a later isStale() answer true (R4), and the scan
    // already sees the sensors present at install time.
    installedSensorRevision = SinkSensorHooks.revision();
    // Native methods cannot be woven (no bytecode), so a definition that selects one is served by
    // the native bridge instead: it replaces the method's bound entry and dispatches into the same
    // interceptor protocol. The bridge reports itself unsupported on a platform/JVM where that is
    // not possible, in which case native targets stay invisible and everything else works.
    installNativeHookLayer(instrumentation);
    // The listener needs both the engine and the native layer, which now both exist.
    wireNativeClassLoadListener(instrumentation);
    // Optional instruction-level field routing (opt-in via -Dweavergirl.weave.fieldAccess=true).
    // It only adds an invokestatic next to each getfield/putfield, so it is retransform-safe and
    // registered as an extra weaver rather than a definition-only shape rewrite. Registered
    // BEFORE the retransform scan: the scan visits already-loaded classes once, and an extra weaver
    // added afterwards would miss that pass entirely.
    installFieldAccessRewriter(registry.getAllDefinitions());
    // Instruction probes: the engine's instruction weavers emit one invokestatic per event into
    // InstructionProbeHooks, which fans out to the registered probes. Registered before the
    // retransform scan for the same reason as the field rewrite above.
    installInstructionProbes();
    // The engine always revisits already-loaded classes: a pointcut whose method matcher is not an
    // exact name (a pattern, a return type, parameter types, an annotation) can only be decided
    // against a class's real method list, and that exists only once the class is loaded. Without
    // this scan such a pointcut would silently never fire until the class happened to reload.
    retransformNewlyMatching();
    // Introductions are the engine's own now (IntroductionWeaver): it adds the interface and the
    // delegating methods to a type as it is defined. No agent-builder chain is installed, so the
    // only transformer on this JVM is the engine's.
    if (introductionTransformers != null) {
      introductionTransformers.reset(
          instrumentation, AgentBuilder.RedefinitionStrategy.RETRANSFORMATION);
      introductionTransformers = null;
    }
    log.info(
        "Self-designed weave engine installed with {} interceptor definitions",
        registry.getAllDefinitions().size());
  }

  /**
   * True while a restore pass runs. {@code install()} also calls
   * {@link #retransformNewlyMatching()}, so one reload reaches this method twice; the inner call
   * must not offer the classes the outer one is already restoring (one retransform each is the
   * cost).
   */
  private boolean restoring;

  /** The engine instance when the self-designed path is active, otherwise null. */
  private volatile com.github.cc11001100.weavergirl.weave.SelfTransformer selfTransformer;

  /** The probe-set revision the current chain was installed against. */
  private volatile long installedProbeRevision = -1;

  /**
   * The sensor-set revision this engine last installed its weavers for.
   *
   * <p>A SinkSensor/CallSiteSensor registered after install changes no interceptor definition, so
   * the registry generation does not move and {@link #isStale()} would answer "nothing changed" —
   * leaving the sensor with no weaver and an already-loaded target with no check. Tracking the
   * revision makes a late registration look like what it is: a stale installed chain.
   */
  private volatile long installedSensorRevision = -1;

  /** The native hook layer, when this platform supports it. */
  private volatile com.github.cc11001100.weavergirl.weave.nativehook.NativeHookActivator
      nativeHookLayer;

  /**
   * Installs the native hook layer: definitions that select a {@code native} method are registered
   * with the JVMTI bridge, which replaces the method's bound entry with a libffi dispatcher.
   *
   * <p>Native methods cannot be woven — they have no bytecode — so a plugin targeting one would
   * otherwise silently never fire. This is the one capability a bytecode weaver cannot provide
   * (Byte Buddy included), and the one jvm-sandbox reaches only for its own renamed proxies.
   */
  private void installNativeHookLayer(Instrumentation instrumentation) {
    try {
      com.github.cc11001100.weavergirl.weave.nativehook.NativeHookActivator layer =
          new com.github.cc11001100.weavergirl.weave.nativehook.NativeHookActivator();
      if (layer.install(registry, instrumentation)) {
        nativeHookLayer = layer;
        // A class loaded after install has its native methods registered as it loads, so a
        // library native that binds on its first call still gets its rule in place first.
      }
    } catch (Throwable unavailable) {
      // The native layer is optional: a JVM without JVMTI, or a platform with no built library,
      // leaves it off and every other capability still works.
      log.debug("Native hook layer unavailable: {}", unavailable.toString());
    }
  }

  /**
   * Wire the native layer into the engine's class-load path.
   *
   * <p>Called after both the engine and the native layer exist. The listener registers a native
   * method's rule from the class bytes the JVM is defining — the only moment before that method can
   * bind. A loaded class (the retransform path) is registered from its reflective methods.
   */
  private void wireNativeClassLoadListener(Instrumentation instrumentation) {
    final com.github.cc11001100.weavergirl.weave.nativehook.NativeHookActivator layer =
        nativeHookLayer;
    final com.github.cc11001100.weavergirl.weave.SelfTransformer engine = selfTransformer;
    if (layer == null || engine == null) {
      return;
    }
    engine.setClassLoadListener(
        (className, classLoader, loaded) -> {
          if (loaded != null) {
            layer.registerLoadedClass(loaded);
          } else {
            // The bytes are not passed to the listener; the class file is re-read from the loader
            // here, which is the only way to see the native declarations before the class binds.
            byte[] bytes = null;
            try {
              java.io.InputStream in =
                  (classLoader != null ? classLoader.getResourceAsStream(className + ".class")
                      : ClassLoader.getSystemResourceAsStream(className + ".class"));
              if (in != null) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int read;
                while ((read = in.read(buffer)) != -1) {
                  out.write(buffer, 0, read);
                }
                in.close();
                bytes = out.toByteArray();
              }
            } catch (Throwable unreadable) {
              // A class whose bytes cannot be re-read simply gets no native rule on this path.
            }
            if (bytes != null) {
              int n = layer.registerClassBytes(className, bytes);
              if (n > 0) {
                log.info("Registered {} native hook(s) for {}", n, className);
              }
            }
          }
        });
  }

  /**
   * Install the introduction chain: for each registered introduction, a type transformer that makes
   * the target implement the interface and routes its methods to the delegate.
   *
   * <p>Kept separate from the interceptor chain for two reasons. It must not call
   * {@code disableClassFormatChanges()} (the mixin adds an interface and methods), and it must not
   * be retransform-driven (an interface cannot be added to a frozen type). It is re-installed on
   * every {@link #install} so an introduction registered later reaches types defined after that.
   *
   * @param instrumentation the JVM handle
   * @param ignoreMatcher the same ignore rule the interceptor chain uses, so a framework class is
   *     never mixin'd
   */
  private void installIntroductionChain(
      Instrumentation instrumentation,
      net.bytebuddy.matcher.ElementMatcher.Junction<TypeDescription> ignoreMatcher) {
    if (introductionRegistry == null || introductionRegistry.getAllDefinitions().isEmpty()) {
      return;
    }
    // Drop the chain installed by an earlier call, or every install would stack another one and
    // a type would gain the interface twice.
    if (introductionTransformers != null) {
      introductionTransformers.reset(instrumentation, AgentBuilder.RedefinitionStrategy.RETRANSFORMATION);
      introductionTransformers = null;
    }
    AgentBuilder introBuilder =
        new AgentBuilder.Default()
            .ignore(ignoreMatcher)
            .with(
                new AgentBuilder.InjectionStrategy.UsingInstrumentation(
                    instrumentation, new java.io.File(System.getProperty("java.io.tmpdir"))));
    introBuilder = buildIntroductionTransformers(introBuilder);
    // A plain transformer (no redefinition strategy): it acts when the JVM defines a type and is
    // never asked to retransform one.
    introductionTransformers = introBuilder.installOn(instrumentation);
  }

  /**
   * Append one type transformer per registered introduction to {@code agentBuilder}.
   *
   * @param agentBuilder the chain to extend
   * @return the chain with the introductions appended
   */
  private AgentBuilder buildIntroductionTransformers(AgentBuilder agentBuilder) {
    TypeExistenceChecker checker = new TypeExistenceChecker(instrumentation);
    for (com.github.cc11001100.weavergirl.api.introduction.IntroductionDefinition definition :
        introductionRegistry.getAllDefinitions()) {
      com.github.cc11001100.weavergirl.api.matcher.ClassMatcher classMatcher =
          definition.getClassMatcher();
      if (classMatcher.getMatchType() == com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.MatchType.EXACT_NAME
          && !checker.exists(classMatcher.getPattern())) {
        log.info(
            "Skipping introduction '{}': target class '{}' not found on classpath",
            definition.getName(),
            classMatcher.getPattern());
        continue;
      }
      final Class<?> introductionType = definition.getIntroductionType();
      // Only the methods the delegate actually answers; a missing one would throw at call time.
      final java.util.Set<String> names =
          com.github.cc11001100.weavergirl.core.introduction.IntroductionAdvice
              .delegatableMethodNames(definition);
      if (names.isEmpty()) {
        log.warn(
            "Introduction '{}' contributes no method: delegate {} answers none of {}",
            definition.getName(),
            definition.getDelegate().getClass().getName(),
            introductionType.getName());
        continue;
      }
      agentBuilder =
          agentBuilder
              .type(buildTypeMatcher(classMatcher))
              .transform(
                  (builder, typeDescription, classLoader, module, protectionDomain) -> {
                    if (classLoader == null) {
                      // A bootstrap type cannot see the helper classes; leave it alone rather than
                      // produce a class that fails to link.
                      return builder;
                    }
                    // Bound by NAME, never by Class: looking the target up here — while it is being
                    // defined — loads a second copy and freezes the type, so the interface can no
                    // longer be added. The name is resolved when an introduced method is called.
                    com.github.cc11001100.weavergirl.core.introduction.IntroductionStore
                        .bindClassName(typeDescription.getName(), definition.getDelegate());
                    // Every method of the added interface routes to the one delegate entry point.
                    return builder
                        .implement(introductionType)
                        .intercept(
                            net.bytebuddy.implementation.MethodDelegation.to(
                                com.github.cc11001100.weavergirl.core.introduction
                                    .IntroductionDelegate.class));
                  });
      log.info(
          "Introduction '{}' installed: {} -> {} ({})",
          definition.getName(),
          classMatcher.getPattern(),
          introductionType.getName(),
          names);
    }
    return agentBuilder;
  }

  /**
   * Generation of the registry this transformer last installed its matchers for.
   *
   * <p>ByteBuddy fixes the set of type/method matchers when {@code installOn} runs, so a definition
   * registered afterwards reaches no class the transformer had not already considered — the advice
   * would find it, but only in classes that were being woven anyway. Rebuilding the chain is the
   * only way a runtime registration can take effect on a class that was already loaded.
   */
  private volatile long installedGeneration = -1;

  /** The generation of the registry, or a constant for implementations that do not expose one. */
  private long registryGeneration() {
    if (registry instanceof com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry) {
      return ((com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry) registry)
          .getGeneration();
    }
    return -1;
  }

  /**
   * Whether the registry has gained (or lost) definitions since the transformer last installed its
   * matchers.
   *
   * @return true when the installed matcher set is stale
   */
  public boolean isStale() {
    return registryGeneration() != installedGeneration
        || SinkSensorHooks.revision() != installedSensorRevision
        || InstructionProbeHooks.revision() != installedProbeRevision;
  }

  /**
   * Rebuild the matcher chain from the current registry, then retransform the already-loaded classes
   * that now match.
   *
   * <p>Called by the reload paths (config watch, plugin directory, a plugin registering after
   * startup). The previous chain is removed first so a class is not visited twice by two copies of
   * the advice; the new chain is installed with the same options as the original.
   *
   * @return the number of classes retransformed after the rebuild
   */
  /**
   * Reinstall the transformer chain and retransform loaded classes. Synchronized: the method resets
   * {@code resettable}, nulls it, installs a new chain and swaps the field back — a non-atomic
   * sequence. A config reload and a dynamic refresh (or two reload hooks) can fire on different
   * threads at once, and interleaving those steps would either double-install a chain or leave an
   * installed transformer unreferenced and never reset. Reinstalling is not a hot path, so a monitor
   * is the right cost.
   */
  /**
   * Coalescing window for rapid changes.
   *
   * <p>A burst of small pointcut edits is far worse than one large edit: each retransform throws away
   * the compiled code of a class, recompiles it, and the next retransform throws the recompiled code
   * away again before C2 can take over. Measured on one hot method: one retransform recompiled it and
   * it reached C2; ten back-to-back retransforms produced 28 invalidations and the method never got
   * back to C2. The window turns "N edits" into "one retransform" without changing what the caller
   * does.
   *
   * <p>While a window is open a change only marks work pending; the retransform happens once when the
   * window closes (or on the next explicit {@link #flushPendingRetransform}).
   */
  private volatile boolean coalescing;
  private volatile boolean pendingRetransform;

  /**
   * Open a coalescing window: changes until {@link #flushPendingRetransform} only mark work pending.
   *
   * <p>Used by a caller that knows it is about to apply several edits (a config reload that replaces
   * N definitions, a plugin directory scan that loads M jars). It is not required for correctness:
   * a change outside a window applies immediately, exactly as before.
   */
  private int coalesceDepth;

  public synchronized void beginCoalescing() {
    coalesceDepth++;
    coalescing = true;
  }

  /**
   * Close the window and apply the accumulated change once.
   *
   * @return the number of classes retransformed, or 0 when nothing was pending
   */
  public synchronized int flushPendingRetransform() {
    if (coalesceDepth > 0) {
      coalesceDepth--;
    }
    // Only the outermost flush applies the change; an inner caller's return is its own count and
    // the outer one reports the real one.
    if (coalesceDepth > 0) {
      return 0;
    }
    coalescing = false;
    if (!pendingRetransform) {
      return 0;
    }
    pendingRetransform = false;
    return reinstallAndRetransform();
  }

  public synchronized int reinstallAndRetransform() {
    if (instrumentation == null) {
      return 0;
    }
    if (coalescing) {
      // A window is open: remember that a change arrived and apply it once, at flush. Retransforming
      // now would only add an invalidation the flush is about to repeat.
      pendingRetransform = true;
      return 0;
    }
    // The cap is per install, not per transformer lifetime. Without this, every runtime reload
    // (a new pointcut, a config-watch refresh) retransforms the same loaded classes, adds to the
    // already-counted total, and eventually trips the cap so genuinely new classes are skipped.
    transformationCount.set(0);
    if (!isStale()) {
      // The interceptor set is unchanged, so a full retransform of every matching class would
      // re-weave byte-for-byte what is already woven: the JVM compares the new bytes with the
      // running version, finds no change, and does nothing — except that each visited class is
      // deoptimized on the way (JIT regression in the middle of a timed refresh). Skip it.
      //
      // This is the hot "nothing changed" case: the dynamic-refresh plugin ticks on a timer and
      // the config watcher fires on a file event, neither of which has to touch bytecode unless
      // the definition set actually changed. Report zero, not "retransformed the same classes".
      if (hasIntroductions()) {
        if (resettable != null) {
          resettable.reset(instrumentation, AgentBuilder.RedefinitionStrategy.RETRANSFORMATION);
          resettable = null;
        }
        install(instrumentation, false);
      }
      log.debug("Refresh skipped: definitions unchanged since the last install");
      return 0;
    }
    com.github.cc11001100.weavergirl.weave.SelfTransformer engine = selfTransformer;
    if (engine != null) {
      // Remove the engine's transformer before installing the next one. Leaving it registered
      // would stack a second transformer on the same classes, and every woven method would then
      // run its hooks once per instance.
      engine.uninstall();
      selfTransformer = null;
    }
    if (resettable != null) {
      // Drop the old chain WITHOUT pushing any class back to its original bytecode. A plain
      // reset() with the default discovery retransforms every class this chain had woven, and
      // each of those deoptimizes compiled code — including classes the new chain will re-weave
      // identically. An empty DiscoveryStrategy removes the transformer only; the classes we do
      // need to revisit are retransformed below, under our own batching.
      resettable.reset(
          instrumentation,
          AgentBuilder.RedefinitionStrategy.RETRANSFORMATION,
          new AgentBuilder.RedefinitionStrategy.DiscoveryStrategy.Explicit(
              new Class<?>[0]));
      resettable = null;
    }
    install(instrumentation, false);
    // The definition set changed, but most already-loaded classes are usually still woven with
    // the same advice: the advice dispatches through the registry at call time, so a class whose
    // matching definitions all already existed needs no new bytes. Retransforming only the classes
    // that gained a definition keeps a config edit from deoptimizing the whole application.
    //
    // A class that LOST every matching definition is also left alone: its woven advice already
    // reads the registry, which no longer returns the removed interceptor, so it fires nothing —
    // and keeping the bytes avoids a deopt for purely cosmetic bytecode.
    return retransformNewlyMatching();
  }

  /**
   * A stable signature of a class's matching definition set: the sorted names. Definition identity
   * plus matcher shape is what decides which advice the woven bytes carry, so names are enough —
   * a renamed definition is a different definition everywhere else too.
   */
  /**
   * The definitions matching a class being defined, decided from the {@link TypeDescription} the
   * transform listener already holds.
   *
   * <p>This listener runs while the JVM is defining the type: a {@code Class.forName} on its name
   * starts a second definition and the JVM fails with "attempted duplicate class definition". The
   * type's superclass and interface hierarchy is already present on the TypeDescription, so the
   * non-name matchers are answered from it instead of from a loaded class.
   */
  private List<InterceptorDefinition> matchingForType(TypeDescription typeDescription) {
    String name = typeDescription.getName();
    List<InterceptorDefinition> result = new ArrayList<>();
    for (InterceptorDefinition def : registry.getAllDefinitions()) {
      ClassMatcher matcher = def.getPointcut().getClassMatcher();
      switch (matcher.getMatchType()) {
        case EXACT_NAME:
          if (matcher.getPattern().equals(name)) {
            result.add(def);
          }
          break;
        case NAME_PATTERN:
        case ANY:
          if (matcher.matches(name)) {
            result.add(def);
          }
          break;
        case SUPER_CLASS:
          if (typeDescription.getSuperClass() != null
              && hierarchyContains(typeDescription, matcher.getPattern(), false)) {
            result.add(def);
          }
          break;
        case INTERFACE:
          if (hierarchyContains(typeDescription, matcher.getPattern(), true)) {
            result.add(def);
          }
          break;
        case ANNOTATION:
          // Declared annotations are on the TypeDescription; reading them loads the annotation type
          // only, never this class.
          for (AnnotationDescription annotation : typeDescription.getDeclaredAnnotations()) {
            if (annotation.getAnnotationType().getName().equals(matcher.getPattern())) {
              result.add(def);
              break;
            }
          }
          break;
        default:
          break;
      }
    }
    result.sort(
        (a, b) -> {
          int cmp = Integer.compare(a.getPriority(), b.getPriority());
          return cmp != 0 ? cmp : a.getName().compareTo(b.getName());
        });
    return result;
  }

  /**
   * Whether this type's superclass chain ({@code interfaceOnly = false}) or interface chain
   * ({@code interfaceOnly = true}) contains {@code wanted}. Walks the TypeDescription hierarchy, so
   * it never loads a class.
   */
  private static boolean hierarchyContains(
      TypeDescription type, String wanted, boolean interfaceOnly) {
    if (!interfaceOnly) {
      TypeDescription.Generic sup = type.getSuperClass();
      while (sup != null) {
        TypeDescription erasure = sup.asErasure();
        if (wanted.equals(erasure.getName())) {
          return true;
        }
        sup = erasure.getSuperClass();
      }
      return false;
    }
    return interfaceChainContains(type, wanted);
  }

  private static boolean interfaceChainContains(TypeDescription type, String wanted) {
    TypeDescription current = type;
    while (current != null) {
      for (TypeDescription.Generic iface : current.getInterfaces()) {
        TypeDescription erasure = iface.asErasure();
        if (wanted.equals(erasure.getName())) {
          return true;
        }
        if (interfaceChainContains(erasure, wanted)) {
          return true;
        }
      }
      TypeDescription.Generic sup = current.getSuperClass();
      current = sup == null ? null : sup.asErasure();
    }
    return false;
  }

  private String signature(String className) {
    return signature(className, registry.getInterceptorsForClass(className));
  }

  /**
   * The class object the JVM is defining, from the loaded set, or {@code null}.
   *
   * <p>{@code Instrumentation#getAllLoadedClasses()} never defines anything; a {@code Class.forName}
   * called from the transform listener would. Only the name is compared, so the lookup is cheap
   * enough for the one class being transformed.
   */
  /**
   * The definitions matching a class being defined, decided with its loaded object when there is
   * one so no reflective load runs mid-definition.
   */
  private static String signature(
      String className, java.util.List<InterceptorDefinition> matching) {
    java.util.TreeSet<String> names = new java.util.TreeSet<>();
    for (InterceptorDefinition definition : matching) {
      names.add(definition.getName());
    }
    return names.toString();
  }

  /**
   * Whether the current registry would inline a {@code (adviceClass, method)} pair this class does
   * not already carry. It walks the class's declared methods through the same type+method matchers
   * the install chain uses, so the answer matches what a retransform would actually change.
   *
   * <p>This is what makes a hot class survivable across pointcut edits: a new interceptor on an
   * already-woven method, a new definition whose advice class is already inlined, or a pointcut
   * narrowed to a method already woven all leave the plan unchanged, and therefore cost no
   * redefinition and no deoptimization. Only a genuinely new method or advice shape forces one.
   */
  private boolean planWouldGrow(Class<?> clazz) {
    TypeDescription type = TypeDescription.ForLoadedType.of(clazz);
    java.util.Set<String> existing = wovenPlan.get(clazz.getName());
    for (InterceptorDefinition definition : registry.getInterceptorsForClass(clazz.getName())) {
      net.bytebuddy.matcher.ElementMatcher.Junction<TypeDescription> typeMatcher =
          buildTypeMatcher(definition.getPointcut().getClassMatcher());
      if (typeMatcher == null || !typeMatcher.matches(type)) {
        continue;
      }
      net.bytebuddy.matcher.ElementMatcher.Junction<
              net.bytebuddy.description.method.MethodDescription>
          methodMatcher =
              withReturnTypeConstraint(
                  buildMethodMatcher(definition.getPointcut().getMethodMatcher()), definition);
      String adviceName = selectAdviceClass(definition).getName();
      try {
        for (net.bytebuddy.description.method.MethodDescription method : type.getDeclaredMethods()) {
          if (!methodMatcher.matches(method)) {
            continue;
          }
          String key = adviceName + "#" + method.getName();
          if (existing == null || !existing.contains(key)) {
            return true;
          }
        }
      } catch (Throwable unlistable) {
        return true;
      }
    }
    return false;
  }

  /**
   * Retransform the loaded classes whose woven plan would actually grow.
   *
   * <p>A class whose matching set grew but whose plan did not needs no new bytes: the inlined
   * advice reads the registry at call time, so it already sees the new definitions. Only a class
   * that would gain an advice on a method it does not carry yet is retransformed, which is what
   * keeps a pointcut edit from deoptimizing classes it does not change.
   *
   * @return the number of classes retransformed
   */
  private int retransformNewlyMatching() {
    if (instrumentation == null || !instrumentation.isRetransformClassesSupported()) {
      return 0;
    }
    Class<?>[] allLoaded = instrumentation.getAllLoadedClasses();
    List<Class<?>> toRetransform = new ArrayList<>();
    List<Class<?>> toRestore = new ArrayList<>();
    for (Class<?> clazz : allLoaded) {
      String className = clazz.getName();
      if (isNeverRewritten(className)
          || (ignoreAgentClasses
              && ignoredTypes(true, Collections.<String>emptyList())
                  .matches(TypeDescription.ForLoadedType.of(clazz)))
          || clazz.isArray()
          || clazz.isPrimitive()
          || !instrumentation.isModifiableClass(clazz)) {
        continue;
      }
      java.util.List<InterceptorDefinition> matching =
          registry instanceof com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry
              ? ((com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry) registry)
                  .matchForClass(className, clazz)
              : registry.getInterceptorsForClass(className);
      if (matching.isEmpty()) {
        // Nothing selects this class any more — but if it was woven earlier, its bytes still carry
        // the entry/exit shell (the advice no longer fires, yet every call pays for the dispatch).
        // A definition that was unregistered (a plugin disabled, a dynamic rule removed) must hand
        // the class back its original bytecode, and the only way to do that is to submit it once
        // with no plans: `transform` then returns the class file the JVM handed it, which restores
        // the original definition (measured: an unhooked class stayed at 279 vs 230 ns/call
        // baseline for the rest of the process lifetime — docs/jit-regression.md round 24).
        //
        // This deliberately differs from "the plan shrank but still has a plan" (a second of two
        // hooks was removed): there the surviving hook needs the shell, so the class must keep it.
        // Here no hook is left, and nothing needs the shell.
        if (selfTransformer != null
            && com.github.cc11001100.weavergirl.weave.SelfTransformer.wovenClass(
                    className.replace('.', '/')) != null) {
          toRestore.add(clazz);
        }
        continue;
      }
      if (selfTransformer != null) {
        // The engine decides which methods a pointcut selects against the class's own method list,
        // so there is no inlined-plan bookkeeping to consult: a class either selects or it does
        // not, and re-weaving it is the only way to find out. Ask the engine instead whether the
        // new plans differ from what this class already carries; a pure pointcut edit on an
        // already-woven method answers "same", and submitting it would deoptimize for nothing.
        if (!selfTransformer.plansUnchangedFor(clazz)) {
          toRetransform.add(clazz);
        }
        continue;
      }
      String signature = signature(className, matching);
      if (signature.equals(wovenSignature.get(className))) {
        // Already woven with exactly this matching set: the advice reads the registry at call time,
        // so it already sees every definition. No new bytes are needed, and retransforming would
        // only deoptimize the class.
        continue;
      }
      // The matching set grew, but the woven plan may not have. Every definition of the same advice
      // class on methods the class already created with that advice is served by the inlined
      // dispatch — a new interceptor, even a newly matching pointcut shape, adds no bytecode. Only
      // a plan that would actually grow needs new bytes; anything else is a pure deopt.
      if (!planWouldGrow(clazz)) {
        // Let the generation catch up so the next reload does not revisit this class again.
        wovenSignature.put(className, signature);
        continue;
      }
      toRetransform.add(clazz);
    }
    int retransformed = retransformInBatches(toRetransform);
    if (retransformed > 0) {
      log.info("Retransformed {} newly-matching classes", retransformed);
    }
    // Only the outermost flush may restore: a coalesced window can hold an unregister followed by
    // a re-register, and restoring on the intermediate state would un-weave a class the same window
    // is about to weave again -- two whole-class invalidations where one (or none) was needed.
    // A restore is also pointless while the app is mid-change: the caller asked for the final
    // state, not each step of it.
    if (!toRestore.isEmpty() && !restoring && !coalescing) {
      // A class no definition selects any more keeps its woven shell unless it is un-woven here.
      // The engine renders these from their definition-time bytes (a retransform otherwise hands it
      // the already-woven bytes), so the JVM gets the original class file back. One call, then the
      // class's compiled code is invalidated once and recompiles against the original bytecode.
      restoring = true;
      int restored;
      try {
        restored = selfTransformer.restore(toRestore.toArray(new Class<?>[0]));
      } finally {
        restoring = false;
      }
      if (restored > 0) {
        log.info("Un-weaved {} classes no definition selects any more", restored);
      }
      retransformed += restored;
    }
    return retransformed;
  }

  /**
   * Retransform a set of classes in as few JVM calls as possible.
   *
   * <p>Each {@code retransformClasses} call costs the JVM a fixed amount of work independent of its
   * argument list — measured at ~3.4 ms per call vs ~0.2 ms per class when 32 classes go through
   * one call — so one call per class makes a large batch quadratic. The batch is kept small enough
   * that a class whose transformer throws (a {@code ByteBuddy} failure for one shape) cannot take
   * the rest of the batch down with it: the JVM rejects a batch whose transformer throws for any
   * member, so it is retried one class at a time only when the batch call itself fails.
   *
   * @param classes the classes to retransform; skipped types must already be filtered out
   * @return the number of classes whose transformation listener recorded new bytes
   */
  private int retransformInBatches(List<Class<?>> classes) {
    if (classes.isEmpty()) {
      return 0;
    }
    com.github.cc11001100.weavergirl.weave.SelfTransformer engine = selfTransformer;
    if (engine != null) {
      // The engine has its own batched retransform with the same per-class fallback, and it does
      // not need a "was it recorded?" counter: a class it weaves produces different bytes,
      // which is what makes the JVM invalidate it. Counting is only needed to tell "the
      // transformer ran but returned the original bytes" from "the transformer declined".
      int accepted = engine.retransform(classes.toArray(new Class<?>[0]));

      if (accepted > 0) {
        wovenSignature.clear();
      }
      return accepted;
    }
    int retransformed = 0;
    int batchSize = 64;
    for (int start = 0; start < classes.size(); start += batchSize) {
      int end = Math.min(start + batchSize, classes.size());
      List<Class<?>> batch = classes.subList(start, end);
      java.util.Map<String, Integer> recorded =
          new java.util.HashMap<>();
      for (Class<?> clazz : batch) {
        recorded.put(clazz.getName(), timesRecorded(clazz.getName()));
      }
      try {
        instrumentation.retransformClasses(batch.toArray(new Class<?>[0]));
        for (Class<?> clazz : batch) {
          if (timesRecorded(clazz.getName()) > recorded.get(clazz.getName())) {
            retransformed++;
          }
        }
      } catch (Throwable batchFailure) {
        // One bad class rejected the batch; retry each member so the rest still get woven. The
        // per-class attempt is the fallback path, not the normal one.
        log.debug("Retransform batch failed ({}), retrying one class at a time", batchFailure.getMessage());
        for (Class<?> clazz : batch) {
          try {
            int recordedBefore = timesRecorded(clazz.getName());
            instrumentation.retransformClasses(clazz);
            if (timesRecorded(clazz.getName()) > recordedBefore) {
              retransformed++;
            }
          } catch (Throwable failure) {
            log.warn("Retransform left {} unchanged: {}", clazz.getName(), failure.getMessage());
          }
        }
      }
    }
    return retransformed;
  }

  /**
   * The registry the introductions are registered in, or {@code null} when this transformer was
   * built without one (unit tests that only weave interceptors).
   *
   * <p>Set by the engine after construction. Reading it here, rather than passing definitions at
   * install time, lets an introduction registered later — the usual case, a plugin doing it in
   * {@code init} — reach a reinstall via {@link #reinstallAndRetransform}.
   *
   * @param registry the introduction registry to install from
   */
  public void setIntroductionRegistry(IntroductionRegistry registry) {
    this.introductionRegistry = registry;
  }

  /**
   * Whether any introduction is registered, so a reinstall is worth its cost.
   *
   * @return true when at least one introduction would be installed
   */
  public boolean hasIntroductions() {
    return introductionRegistry != null && !introductionRegistry.getAllDefinitions().isEmpty();
  }

  /**
   * Unweave: remove every interceptor and reset the transformer so already-woven classes are
   * retransformed back to their original bytecode.
   *
   * <p>Three effects, in order:
   *
   * <ol>
   *   <li>The registry is cleared (each interceptor's {@code destroy()} is invoked), so the advice
   *       inlined into still-woven classes finds nothing to dispatch while the reset happens.
   *   <li>Any {@link IntroductionRegistry} is cleared too, so mixins stop resolving.
   *   <li>{@link net.bytebuddy.agent.builder.ResettableClassFileTransformer#reset(Instrumentation,
   *       AgentBuilder.RedefinitionStrategy)} removes the installed transformer chain and asks the
   *       JVM to retransform every class it transformed, restoring the last non-agent definition
   *       (the original bytecode).
   * </ol>
   *
   * <p>The {@link InterceptorHolder} snapshot is invalidated so the next lookup rebuilds from the
   * now-empty registry instead of serving stale interceptors.
   *
   * @return the number of classes this transformer had woven (and that the JVM therefore
   *     retransforms back to their original bytecode); 0 when the transformer was never installed
   *     or had woven nothing
   */
  public int unweave() {
    if (instrumentation == null) {
      return 0;
    }
    com.github.cc11001100.weavergirl.weave.SelfTransformer engine = selfTransformer;
    com.github.cc11001100.weavergirl.weave.nativehook.NativeHookActivator nativeLayer =
        nativeHookLayer;
    if (nativeLayer != null) {
      // The native dispatchers are removed from the registry too: a method already wrapped keeps
      // its closure (the JVM cannot unbind a native entry), but the closure then finds no rule and
      // calls the implementation straight through.
      nativeLayer.uninstall();
      nativeHookLayer = null;
    }
    if (engine != null) {
      engine.uninstall();
      selfTransformer = null;
      registry.clear();
      if (introductionRegistry != null) {
        introductionRegistry.clear();
      }
      com.github.cc11001100.weavergirl.core.InterceptorHolder.invalidateSnapshot();
      // Report the classes the engine wove: a caller uses this to decide whether anything was
      // undone, and zero would say "nothing was installed" even though interception was live.
      return engine.wovenClassCount();
    }
    if (resettable == null) {
      return 0;
    }
    registry.clear();
    if (introductionRegistry != null) {
      introductionRegistry.clear();
    }
    if (introductionTransformers != null) {
      introductionTransformers.reset(instrumentation, AgentBuilder.RedefinitionStrategy.RETRANSFORMATION);
      introductionTransformers = null;
    }
    com.github.cc11001100.weavergirl.core.InterceptorHolder.invalidateSnapshot();
    int woven = wovenClasses.size();
    boolean resetApplied =
        resettable.reset(instrumentation, AgentBuilder.RedefinitionStrategy.RETRANSFORMATION);
    // The reset removes the transformer, so the captured handle is no longer valid.
    resettable = null;
    wovenClasses.clear();
    wovenSignature.clear();
    transformationCount.set(0);
    if (resetApplied) {
      log.info(
          "Unwove: removed all interceptors and retransformed {} classes to original bytecode",
          woven);
    } else {
      log.info("Unwove: removed all interceptors (no classes to retransform)");
    }
    return woven;
  }

  /**
   * The classes this transformer has woven since it was installed.
   *
   * <p>Scoped to this transformer: a second transformer's classes are not reported here. A test can
   * use it to tell "the class was visited but no interceptor matched it" apart from "it was woven",
   * which a call to {@code retransformClasses} does not report by itself.
   *
   * @return an immutable snapshot of the woven class names, never null
   */
  public java.util.Set<String> getWovenClasses() {
    java.util.Set<String> result = new java.util.HashSet<>(wovenClasses);
    // The self-designed engine keeps its own record (a class is defined by exactly one engine);
    // the listener that fills the field above only runs on the agent-builder path, so without this
    // the engine's classes would read as "visited but not woven" and SinkEndToEndTest-shaped
    // harnesses would see an empty set (R6).
    com.github.cc11001100.weavergirl.weave.SelfTransformer engine = selfTransformer;
    if (engine != null) {
      java.util.Set<String> engineWoven = engine.wovenClasses();
      for (String internalName : engineWoven) {
        result.add(internalName.replace('/', '.'));
      }
    }
    return java.util.Collections.unmodifiableSet(result);
  }

  /**
   * Retransform already-loaded classes that match any registered interceptor. This is needed when
   * the agent is attached dynamically via agentmain, because classes loaded before the agent
   * started would not be transformed.
   *
   * @return the number of classes that were retransformed
   */
  public int retransformLoadedClasses() {
    if (instrumentation == null) {
      return 0;
    }
    if (!instrumentation.isRetransformClassesSupported()) {
      log.warn("JVM does not support class retransformation");
      return 0;
    }

    Class<?>[] allLoaded = instrumentation.getAllLoadedClasses();
    List<Class<?>> toRetransform = new ArrayList<>();

    for (Class<?> clazz : allLoaded) {
      String className = clazz.getName();
      if (selfTransformer != null) {
        // The engine applies its own ignore rules when it weaves, and it decides selectability
        // against the class's real methods. The only question here is "could this class be
        // selected at all", which the registry answers; the rest is the engine's job.
        if (clazz.isArray() || clazz.isPrimitive() || clazz.isInterface()) {
          continue;
        }
        java.util.List<InterceptorDefinition> matching =
            registry instanceof com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry
                ? ((com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry) registry)
                    .matchForClass(className, clazz)
                : registry.getInterceptorsForClass(className);
        if (matching.isEmpty()) {
          continue;
        }
        // Deliberately no plansUnchangedFor filter here: this method is the attach-time "revisit
        // everything" pass, whose contract is that every class a definition matches is offered to
        // the JVM at least once. Skipping on an unchanged plan is for the later reload path
        // (retransformNewlyMatching), where the class was woven by this same transformer.
        if (instrumentation.isModifiableClass(clazz)) {
          toRetransform.add(clazz);
        }
        continue;
      }
      // Same exclusions the installed matcher applies, so a name the transform path would skip is
      // not retransformed either. Going through the matcher keeps the two lists from drifting: an
      // application class that happens to sit under the framework namespace is eligible on both.
      if (isNeverRewritten(className)
          || (ignoreAgentClasses
              && ignoredTypes(true, Collections.<String>emptyList())
                  .matches(TypeDescription.ForLoadedType.of(clazz)))
          || registry.getInterceptorsForClass(className).isEmpty()) {
        continue;
      }
      // Skip array types and primitive types
      if (clazz.isArray() || clazz.isPrimitive()) {
        continue;
      }
      // Only retransform if the class can be retransformed
      if (instrumentation.isModifiableClass(clazz)) {
        toRetransform.add(clazz);
      }
    }

    int retransformed = retransformInBatches(toRetransform);
    if (retransformed > 0) {
      log.info("Retransformed {} already-loaded classes", retransformed);
    }
    return retransformed;
  }

  private static int timesRecorded(String className) {
    int seen = 0;
    for (String recorded : AgentStatus.getInstance().getTransformedClasses()) {
      if (className.equals(recorded)) {
        seen++;
      }
    }
    return seen;
  }

  /** Leave the class unchanged and keep the fault on the existing diagnostics log. */
  private static void noteTransformFailure(String typeName, Throwable throwable) {
    AgentStatus.getInstance().incrementTransformationErrorCount();
    String kind = throwable == null ? "unknown" : throwable.getClass().getName();
    String detail = throwable == null || throwable.getMessage() == null ? "" : throwable.getMessage();
    AgentDiagnostics.getInstance().recordFault("TRANSFORM", typeName + " " + kind + ": " + detail);
    log.warn("Error transforming class {}: {}", typeName, detail);
  }

  /**
   * Whether {@code type} declares a method the {@code @args} matcher could select: one of its
   * parameter types at a requested index carries the annotation. Used to keep retransformation of
   * an any-class pointcut off classes that cannot match.
   */
  private static boolean declaresArgsMatch(
      TypeDescription type, com.github.cc11001100.weavergirl.api.matcher.MethodMatcher methodMatcher) {
    String annotationName = methodMatcher.getArgumentAnnotationClassName();
    int[] indexes = methodMatcher.getArgumentIndexes();
    for (net.bytebuddy.description.method.MethodDescription.InDefinedShape method :
        type.getDeclaredMethods()) {
      for (int index : indexes) {
        if (index < 0 || index >= method.getParameters().size()) {
          continue;
        }
        for (net.bytebuddy.description.annotation.AnnotationDescription annotation :
            method.getParameters().get(index).getType().asErasure().getDeclaredAnnotations()) {
          if (annotation.getAnnotationType().getName().equals(annotationName)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  /**
   * A matcher that accepts only the configured {@code onlyInterceptPackages}, or {@code null} when
   * no allowlist is set (meaning "all packages"). Split out of {@code install()}.
   */
  private net.bytebuddy.matcher.ElementMatcher.Junction<TypeDescription>
      buildPackageAllowMatcher() {
    List<String> allowedPackages =
        weaverConfig != null ? weaverConfig.getOnlyInterceptPackages() : null;
    if (allowedPackages == null || allowedPackages.isEmpty()) {
      return null;
    }
    net.bytebuddy.matcher.ElementMatcher.Junction<TypeDescription> packageAllowMatcher = null;
    for (String pkg : allowedPackages) {
      String prefix = pkg.endsWith(".") ? pkg : pkg + ".";
      net.bytebuddy.matcher.ElementMatcher.Junction<TypeDescription> pkgMatcher =
          nameStartsWith(prefix);
      packageAllowMatcher =
          (packageAllowMatcher == null) ? pkgMatcher : packageAllowMatcher.or(pkgMatcher);
    }
    if (packageAllowMatcher != null) {
      log.info("Instrumentation scope limited to packages: {}", allowedPackages);
    }
    return packageAllowMatcher;
  }

  /**
   * Register one type transformer per weave group, narrowing the type matcher (package allowlist,
   * @args) and unifying the group's method matchers into one woven matcher. Split out of
   * {@code install()}; the {@code adviceByClass} map is built lazily so a repeated advice class is
   * parsed once.
   */
  private AgentBuilder registerGroupTransformers(
      AgentBuilder agentBuilder,
      java.util.Map<String, java.util.List<InterceptorDefinition>> weaveGroups,
      net.bytebuddy.matcher.ElementMatcher.Junction<TypeDescription> packageAllowMatcher,
      TypeExistenceChecker checker,
      final java.util.Map<Class<?>, net.bytebuddy.asm.Advice> adviceByClass) {
    for (java.util.List<InterceptorDefinition> group : weaveGroups.values()) {
      InterceptorDefinition definition = group.get(0);
      ClassMatcher classMatcher = definition.getPointcut().getClassMatcher();

      // Before registering the type transformer, check if the target class exists.
      // Only skip EXACT_NAME matches because pattern/annotation/superclass
      // matches may apply to classes we can't predict.
      if (classMatcher.getMatchType() == ClassMatcher.MatchType.EXACT_NAME) {
        if (!checker.exists(classMatcher.getPattern())) {
          log.info(
              "Skipping interceptor '{}': target class '{}' not found on classpath",
              definition.getName(),
              classMatcher.getPattern());
          continue;
        }
      }

      net.bytebuddy.matcher.ElementMatcher.Junction<TypeDescription> typeMatcher =
          buildTypeMatcher(classMatcher);
      // A class matcher that accepts every class (@args, handler, cflow, if) would otherwise
      // retransform every class already loaded in the JVM. For @args only classes that declare a
      // matching method can ever be advised, so skip the rest while revisiting loaded classes.
      if (typeMatcher != null
          && classMatcher.getMatchType() == ClassMatcher.MatchType.ANY
          && definition.getPointcut().getMethodMatcher().getMatchType()
              == com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.MatchType.ARGS) {
        com.github.cc11001100.weavergirl.api.matcher.MethodMatcher argsMatcher =
            definition.getPointcut().getMethodMatcher();
        typeMatcher =
            typeMatcher.and(
                new net.bytebuddy.matcher.ElementMatcher.Junction.AbstractBase<TypeDescription>() {
                  @Override
                  public boolean matches(TypeDescription target) {
                    return declaresArgsMatch(target, argsMatcher);
                  }
                });
      }
      // If package allowlist is specified, narrow the type matcher to only allowed packages
      if (typeMatcher != null && packageAllowMatcher != null) {
        typeMatcher = typeMatcher.and(packageAllowMatcher);
      }
      if (typeMatcher != null) {
        final Class<?> adviceClass = selectAdviceClass(definition);
        // The union of the group's method matchers is the same for every class the group matches,
        // so it is built once here instead of once per transformed class.
        net.bytebuddy.matcher.ElementMatcher.Junction<
                net.bytebuddy.description.method.MethodDescription>
            woven = null;
        for (InterceptorDefinition member : group) {
          net.bytebuddy.matcher.ElementMatcher.Junction<
                  net.bytebuddy.description.method.MethodDescription>
              memberMatcher =
                  withReturnTypeConstraint(
                      buildMethodMatcher(member.getPointcut().getMethodMatcher()), member);
          woven = woven == null ? memberMatcher : woven.or(memberMatcher);
        }
        final net.bytebuddy.matcher.ElementMatcher.Junction<
                net.bytebuddy.description.method.MethodDescription>
            wovenMatcher = woven == null ? isMethod() : woven;
        final net.bytebuddy.asm.Advice advice =
            adviceByClass.computeIfAbsent(adviceClass, net.bytebuddy.asm.Advice::to);

        agentBuilder =
            agentBuilder
                .type(typeMatcher)
                .transform(
                    (builder, typeDescription, classLoader, module, protectionDomain) -> {
                      // Let the failure leave this callback. Byte Buddy then calls onError and does
                      // not make() or install a new class file for this type.
                      Throwable forced = FORCED_FAILURES.get(typeDescription.getName());
                      if (forced instanceof Error) {
                        throw (Error) forced;
                      }
                      if (forced instanceof RuntimeException) {
                        throw (RuntimeException) forced;
                      }
                      if (forced != null) {
                        throw new RuntimeException(forced);
                      }
                      if (adviceClass == AsyncArgumentAdvice.class && classLoader == null) {
                        if (isDebugMode()) {
                          log.debug(
                              "Skipping ARGUMENT_REWRITE advice for bootstrap class: {}",
                              typeDescription.getName());
                        }
                        return builder;
                      }
                      if (transformationCount.incrementAndGet() > maxTransformations) {
                        log.warn(
                            "Max transformations ({}) reached, not transforming: {}",
                            maxTransformations,
                            typeDescription.getName());
                        return builder; // return unmodified builder
                      }
                      recordPlan(typeDescription, adviceClass, wovenMatcher);
                      return builder.visit(advice.on(wovenMatcher));
                    });
      }
    }
    return agentBuilder;
  }

  /**
   * Remember which {@code adviceClass#method} pairs this visit inlined, so a later reload can tell
   * whether the class's plan would actually grow.
   *
   * <p>The enumeration walks the type's declared methods through the same matcher ByteBuddy used,
   * so it records exactly what the visitor applied. A type whose declared methods cannot be listed
   * is recorded as {@code adviceClass#*}: coarse, but it only widens the "may need a retransform"
   * set, never narrows it.
   *
   * @param type the class being transformed
   * @param adviceClass the advice whose visitor is being applied
   * @param wovenMatcher the matcher selecting the methods it applies to
   */
  private void recordPlan(
      TypeDescription type,
      Class<?> adviceClass,
      net.bytebuddy.matcher.ElementMatcher.Junction<
              net.bytebuddy.description.method.MethodDescription>
          wovenMatcher) {
    String className = type.getName();
    java.util.Set<String> applied = new java.util.HashSet<>();
    try {
      for (net.bytebuddy.description.method.MethodDescription method :
          type.getDeclaredMethods()) {
        if (wovenMatcher.matches(method)) {
          applied.add(adviceClass.getName() + "#" + method.getName());
        }
      }
    } catch (Throwable unlistable) {
      applied.add(adviceClass.getName() + "#*");
    }
    wovenPlan
        .computeIfAbsent(className, name -> java.util.concurrent.ConcurrentHashMap.newKeySet())
        .addAll(applied);
  }

  /**
   * The AgentBuilder listener that records each transformed class (status counters, the woven-class
   * set, a log line), and logs ignored classes and transform errors. Split out of {@code install()}.
   */
  private AgentBuilder.Listener.Adapter buildListener() {
    return new AgentBuilder.Listener.Adapter() {
      @Override
      public void onTransformation(
          TypeDescription typeDescription,
          ClassLoader classLoader,
          JavaModule module,
          boolean loaded,
          DynamicType dynamicType) {
        AgentStatus.getInstance().incrementTransformationCount();
        AgentStatus.getInstance().addTransformedClass(typeDescription.getName());
        wovenClasses.add(typeDescription.getName());
        // This listener runs while the JVM is defining the class. Resolving the name here would
        // start a second definition and fail with "attempted duplicate class definition" whenever
        // an INTERFACE/SUPER_CLASS/ANNOTATION matcher is in play; the loaded object never does.
        List<InterceptorDefinition> matching = matchingForType(typeDescription);
        log.info("Transformed class: {}", typeDescription.getName());
        if (isDebugMode()) {
          List<String> matchedNames =
              matching.stream()
                  .map(InterceptorDefinition::getName)
                  .collect(Collectors.toList());
          log.debug(
              "  Interceptors matching {}: {}", typeDescription.getName(), matchedNames);
        }
      }

      @Override
      public void onIgnored(
          TypeDescription typeDescription,
          ClassLoader classLoader,
          JavaModule module,
          boolean loaded) {
        if (isDebugMode()) {
          log.debug("Ignored class (no matching interceptor): {}", typeDescription.getName());
        }
      }

      @Override
      public void onError(
          String typeName,
          ClassLoader classLoader,
          JavaModule module,
          boolean loaded,
          Throwable throwable) {
        noteTransformFailure(typeName, throwable);
      }
    };
  }

  /**
   * Group the registry's definitions so one visit weaves many: definitions that share a class matcher
   * and advice class collapse into a single transformer whose method matcher is their union.
   *
   * <p>The key includes the advice class, not just the advice mode: a constructor pointcut and a
   * method pointcut can share a class matcher and mode, yet need different advice classes (ByteBuddy
   * cannot bind both {@code @Advice.Origin Method} and {@code Constructor} in one class).
   *
   * @return the grouped definitions, keyed by {@code matchType:pattern:adviceClass}
   */
  private java.util.Map<String, java.util.List<InterceptorDefinition>> buildWeaveGroups() {
    java.util.Map<String, java.util.List<InterceptorDefinition>> weaveGroups =
        new java.util.LinkedHashMap<>();
    for (InterceptorDefinition definition : registry.getAllDefinitions()) {
      ClassMatcher classMatcher = definition.getPointcut().getClassMatcher();
      String groupKey =
          classMatcher.getMatchType()
              + ":"
              + classMatcher.getPattern()
              + ":"
              + selectAdviceClass(definition).getName();
      weaveGroups.computeIfAbsent(groupKey, k -> new java.util.ArrayList<>()).add(definition);
    }
    return weaveGroups;
  }

  /**
   * The advice class that handles one definition's join points.
   *
   * <p>ByteBuddy cannot bind both {@code @Advice.Origin Method} and {@code Constructor} in one
   * class, and {@code AllArguments} (even {@code readOnly = false}) does not write element mutations
   * back to parameter slots — hence one advice class per concern.
   *
   * @param definition the definition whose join points are being woven
   * @return the advice class to install
   */
  private static Class<?> selectAdviceClass(InterceptorDefinition definition) {
    com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition.AdviceMode mode =
        definition.getAdviceMode();
    if (mode
        == com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition.AdviceMode
            .FIELD) {
      return FieldAdvice.class;
    }
    if (mode
        == com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition.AdviceMode
            .CATCH) {
      return CatchAdvice.class;
    }
    if (mode
        == com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition.AdviceMode
            .STATIC_INIT) {
      // Static initializers have no reflective Method, so InterceptAdvice's @Advice.Origin Method
      // binding cannot be inlined into <clinit> (ByteBuddy throws "Cannot represent static
      // <clinit>() as the specified constant" at make() time). StaticInitAdvice binds only
      // @Advice.Origin Class<?>, which resolves on <clinit>.
      return StaticInitAdvice.class;
    }
    if (definition.getPointcut().getMethodMatcher().getMatchType()
        == com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.MatchType.CONSTRUCTOR) {
      return ConstructorAdvice.class;
    }
    if (mode
        == com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition.AdviceMode
            .ARGUMENT_REWRITE) {
      return AsyncArgumentAdvice.class;
    }
    return InterceptAdvice.class;
  }

  private net.bytebuddy.matcher.ElementMatcher.Junction<TypeDescription> buildTypeMatcher(
      ClassMatcher classMatcher) {
    switch (classMatcher.getMatchType()) {
      case EXACT_NAME:
        return named(classMatcher.getPattern());
      case NAME_PATTERN:
        return nameMatches(classMatcher.getPattern());
      case ANNOTATION:
        return isAnnotatedWith(named(classMatcher.getPattern()));
      case SUPER_CLASS:
        return hasSuperType(named(classMatcher.getPattern()));
      case INTERFACE:
        return hasSuperType(isInterface().and(named(classMatcher.getPattern())));
      case ANY:
        // @args, handler(), cflow() and if() produce a ClassMatcher.any(). Without this branch
        // the type matcher is null and the definition is silently never woven. The method matcher
        // still decides which methods are advised, so matching every concrete class is correct —
        // but retransforming every class already loaded in the JVM is not affordable, so when the
        // method matcher can only ever hit types that reference something specific, only revisit
        // those.
        return not(isInterface());
      default:
        log.warn("Unsupported class match type: {}", classMatcher.getMatchType());
        return null;
    }
  }

  /**
   * Adds the declared return-type constraint of an {@code execution(retType ...)} expression.
   *
   * <p>The method matcher built from the execution expression selects by class, method name and
   * parameter signature only; AspectJ also filters on the declared return type. The return type is
   * carried on the expression ({@code execution(String Foo.bar(..))} must not weave a {@code
   * Foo.bar()} that returns {@code int}); this narrows the ByteBuddy matcher to match it. A {@code
   * *} (or blank) return type and any non-execution expression add nothing.
   */
  private static net.bytebuddy.matcher.ElementMatcher.Junction<
          net.bytebuddy.description.method.MethodDescription>
      withReturnTypeConstraint(
          net.bytebuddy.matcher.ElementMatcher.Junction<
                  net.bytebuddy.description.method.MethodDescription> matcher,
          com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition definition) {
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut pointcut = definition.getPointcut();
    com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression expression = pointcut.getExpression();
    if (expression == null
        || expression.getType()
            != com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression.Type.EXECUTION) {
      return matcher;
    }
    String returnType = expression.getReturnType();
    if (returnType == null || returnType.isEmpty() || returnType.equals("*")) {
      return matcher;
    }
    return matcher.and(returns(named(returnType)));
  }

  private net.bytebuddy.matcher.ElementMatcher.Junction<
          net.bytebuddy.description.method.MethodDescription>
      buildMethodMatcher(com.github.cc11001100.weavergirl.api.matcher.MethodMatcher methodMatcher) {
    net.bytebuddy.matcher.ElementMatcher.Junction<
            net.bytebuddy.description.method.MethodDescription>
        userMatcher;
    switch (methodMatcher.getMatchType()) {
      case EXACT_NAME:
        if ("<clinit>".equals(methodMatcher.getPattern())) {
          // <clinit> must be selected via isTypeInitializer(); ByteBuddy's named("<clinit>")
          // does NOT match a type initializer, so EXACT_NAME would silently select zero methods
          // and the @OnStaticInit weave would be dropped without a trace.
          userMatcher = isTypeInitializer();
        } else {
          userMatcher = named(methodMatcher.getPattern());
        }
        break;
      case NAME_PATTERN:
        userMatcher = nameMatches(methodMatcher.getPattern());
        break;
      case ANNOTATION:
        userMatcher = isAnnotatedWith(named(methodMatcher.getPattern()));
        break;
      case SIGNATURE:
        // Pattern is "methodName(param1,param2)" — match name AND parameter types.
        // Previously only matched parameter COUNT; now matches each parameter's
        // type by fully-qualified name, so doGet(HttpServletRequest,HttpServletResponse)
        // does NOT match doGet() even though both have the same method name.
        String sigPattern = methodMatcher.getPattern();
        int parenIdx = sigPattern.indexOf('(');
        if (parenIdx < 0) {
          userMatcher = named(sigPattern);
        } else {
          String methodName = sigPattern.substring(0, parenIdx);
          String paramPart = sigPattern.substring(parenIdx + 1, sigPattern.length() - 1);
          userMatcher = named(methodName);
          if (paramPart.isEmpty()) {
            userMatcher = userMatcher.and(takesArguments(0));
          } else {
            String[] paramTypes = paramPart.split(",");
            userMatcher = userMatcher.and(takesArguments(paramTypes.length));
            for (int i = 0; i < paramTypes.length; i++) {
              String typeName = paramTypes[i].trim();
              if (!typeName.isEmpty()) {
                userMatcher = userMatcher.and(takesArgument(i, named(typeName)));
              }
            }
          }
        }
        if (isDebugMode()) {
          log.debug("SIGNATURE matcher pattern={} -> {}", sigPattern, userMatcher);
        }
        break;
      case ANY:
        userMatcher = isMethod();
        break;
      case ARGS:
        // @args: match methods whose parameter type at one of the given indexes carries the
        // annotation. Without this branch the switch fell through to the default and matched
        // every method, so an @args pointcut instrumented far more than it selected.
        userMatcher = isMethod();
        for (int index : methodMatcher.getArgumentIndexes()) {
          userMatcher = userMatcher.and(hasParameterTypeAnnotatedAt(index, methodMatcher.getPattern()));
        }
        break;
      case CONSTRUCTOR:
        // Match constructors. Pattern is "<init>" for any constructor,
        // or "<init>(param1,param2)" for constructors with specific parameter types.
        userMatcher = isConstructor();
        String ctorPattern = methodMatcher.getPattern();
        int ctorParenIdx = ctorPattern.indexOf('(');
        if (ctorParenIdx >= 0) {
          String paramPart = ctorPattern.substring(ctorParenIdx + 1, ctorPattern.length() - 1);
          if (paramPart.isEmpty()) {
            userMatcher = userMatcher.and(takesArguments(0));
          } else {
            String[] paramTypes = paramPart.split(",");
            userMatcher = userMatcher.and(takesArguments(paramTypes.length));
            for (int i = 0; i < paramTypes.length; i++) {
              String typeName = paramTypes[i].trim();
              if (!typeName.isEmpty()) {
                // named() matches the dot-separated binary name (same as the SIGNATURE
                // branch below); toInternalName's slash form never matches here.
                userMatcher = userMatcher.and(takesArgument(i, named(typeName)));
              }
            }
          }
        }
        if (isDebugMode()) {
          log.debug("CONSTRUCTOR matcher pattern={} -> {}", ctorPattern, userMatcher);
        }
        break;
      case CFIELD_GET:
      case CFIELD_SET:
        // Field accessors are synthetic ByteBuddy-generated methods.
        // Match by field-name substring so synthetic accessor names resolve correctly.
        userMatcher = nameMatches(".*" + Pattern.quote(methodMatcher.getPattern()) + ".*");
        break;
      default:
        userMatcher = isMethod();
    }

    // Always exclude bridge, native, and abstract methods.
    // For CFIELD_GET / CFIELD_SET we must NOT exclude synthetic methods,
    // because ByteBuddy generates synthetic field-accessor stubs.
    if (methodMatcher.getMatchType() != com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.MatchType.CFIELD_GET
        && methodMatcher.getMatchType() != com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.MatchType.CFIELD_SET) {
      userMatcher = userMatcher.and(not(isSynthetic()));
    }
    return userMatcher
        .and(not(isBridge()))
        .and(not(isNative()))
        .and(not(isAbstract()));
  }

  /**
   * Matches methods whose parameter at {@code index} has a declared type annotated with {@code
   * annotationName}. The annotation is read from the parameter type itself (AspectJ {@code @args}
   * semantics), not from the parameter declaration.
   */
  private static net.bytebuddy.matcher.ElementMatcher.Junction<
          net.bytebuddy.description.method.MethodDescription>
      hasParameterTypeAnnotatedAt(int index, String annotationName) {
    return hasParameters(
        whereAny(
            new net.bytebuddy.matcher.ElementMatcher<ParameterDescription>() {
              @Override
              public boolean matches(ParameterDescription target) {
                if (target.getIndex() != index) {
                  return false;
                }
                for (AnnotationDescription annotation :
                    target.getType().asErasure().getDeclaredAnnotations()) {
                  if (annotation.getAnnotationType().getName().equals(annotationName)) {
                    return true;
                  }
                }
                return false;
              }
            }));
  }

}
