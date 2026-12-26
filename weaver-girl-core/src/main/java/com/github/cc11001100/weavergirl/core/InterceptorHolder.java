package com.github.cc11001100.weavergirl.core;

import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.util.ThreadStacks;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.core.circuit.InterceptorCircuitBreaker;
import com.github.cc11001100.weavergirl.core.management.AgentMonitor;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.status.AgentStatus;
import com.github.cc11001100.weavergirl.core.switches.GlobalInterceptionSwitch;
import com.github.cc11001100.weavergirl.weave.ClassIdentity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Global holder for the InterceptorRegistry instance. Needed because ByteBuddy Advice classes are
 * static and cannot access instance fields — they need a global reference.
 *
 * <p>Also provides static delegate methods for AgentStatus counters, so that InterceptAdvice (which
 * is inlined by ByteBuddy and cannot reference classes not on the bootstrap classloader) can
 * increment status counters indirectly.
 */
public class InterceptorHolder {

  private static final Logger LOG = LoggerFactory.getLogger(InterceptorHolder.class);

  private static volatile InterceptorRegistry registry;
  private static final InterceptorCircuitBreaker circuitBreaker = new InterceptorCircuitBreaker();

  // --- Dynamic dispatch cache ---
  // Building the class -> interceptor mapping per call used to cost O(definitions): every
  // non-exact-name definition was re-scanned — and, for ANNOTATION/SUPER_CLASS/INTERFACE, resolved
  // reflectively — on every intercepted method enter and exit, three times per call. With a
  // registry holding thousands of pointcuts that made each intercepted call cost thousands of
  // checks. This cache is rebuilt once per registry generation, then answered per class and per
  // method name, so an invocation pays one hash lookup on the class name and one on the method name
  // and iterates only the definitions that can actually apply. See InterceptAdvice.
  private static volatile DispatchCache dispatchCache;
  private static final Object dispatchCacheLock = new Object();
  private static final InterceptorDefinition[] NO_DEFINITIONS = new InterceptorDefinition[0];

  /**
   * The definitions selected for one intercepted method in one class, pre-computed for the inlined
   * advice. Immutable and shared by every invocation of that method until the registry changes.
   *
   * <p>Public (and with public fields) because the inlined {@code InterceptAdvice} code lives in the
   * application's package, not in this one: a package-private type or field would fail to resolve
   * from the woven class.
   */
  public static final class DispatchView {
    /** Matching definitions in dispatch order. Never null and never mutated. */
    public final InterceptorDefinition[] definitions;

    /** Whether any matching definition asked for call-site capture. */
    public final boolean tracksCallSite;

    /** Whether any matching definition implements around advice. */
    public final boolean anyAround;

    /** Whether any matching definition is instance-bound (pertarget/perthis). */
    public final boolean anyInstanceBound;

    /**
     * Whether at least one definition is dispatched by the standard enter/exit advice. When every
     * definition is {@code ARGUMENT_REWRITE} (handled by {@code AsyncArgumentAdvice}), the
     * standard advice has nothing to do and can bail out without a pooled invocation.
     */
    public final boolean hasStandardDefs;

    /**
     * Whether at least one matching definition has an exit-phase callback (see {@link
     * InterceptorDefinition#implementsExitCallbacks()}). When false, the exit advice can drop the
     * whole callback loop: the hooks only wanted {@code before}, so there is nothing to deliver on
     * the way out.
     */
    public final boolean anyExitCallbacks;

    /** {@code className + "." + methodName}, cached so the exit path does not concatenate. */
    public final String methodKey;

    /**
     * The return-value version counter for {@link #methodKey}, resolved once. The exit path
     * increments it on every successful return; looking it up in a map each time was pure
     * overhead.
     */
    public final java.util.concurrent.atomic.AtomicLong versionCounter;

    DispatchView(
        InterceptorDefinition[] definitions,
        boolean tracksCallSite,
        boolean anyAround,
        boolean anyInstanceBound,
        boolean hasStandardDefs,
        String methodKey,
        java.util.concurrent.atomic.AtomicLong versionCounter) {
      this.definitions = definitions;
      this.tracksCallSite = tracksCallSite;
      this.anyAround = anyAround;
      this.anyInstanceBound = anyInstanceBound;
      this.hasStandardDefs = hasStandardDefs;
      this.anyExitCallbacks = anyExitCallbacks(definitions);
      this.methodKey = methodKey;
      this.versionCounter = versionCounter;
    }

    static final DispatchView EMPTY =
        new DispatchView(
            NO_DEFINITIONS,
            false,
            false,
            false,
            false,
            "",
            new java.util.concurrent.atomic.AtomicLong(0));
  }

  /** Per-class selection, built on first use in a registry generation. */
  private static final class ClassPlan {
    final String className;
    /** The class this plan was built for; its loader decides the reflective matchers. */
    final Class<?> targetClass;
    final InterceptorDefinition[] all;
    final java.util.List<InterceptorDefinition> allView;
    final boolean tracksCallSite;
    /** True when at least one definition can be filtered by the method name alone. */
    final boolean hasNameFilters;
    final java.util.concurrent.ConcurrentHashMap<String, DispatchView> views =
        new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * @param registry the registry the selection is taken from
     * @param targetClass the loaded class, or null when only the name is known (then the
     *     superclass/interface/annotation clauses answer false, because deciding them from a bare
     *     name would define the class)
     * @param exactName the class's dotted name
     */
    ClassPlan(
        DefaultInterceptorRegistry registry,
        Class<?> targetClass,
        String exactName,
        java.util.Map<String, java.util.List<InterceptorDefinition>> exactIndex,
        InterceptorDefinition[] nonExact,
        java.util.Map<String, Integer> precedence) {
      this.className = exactName;
      this.targetClass = targetClass;
      java.util.List<InterceptorDefinition> matched = new java.util.ArrayList<>();
      java.util.List<InterceptorDefinition> exactMatches = exactIndex.get(className);
      if (exactMatches != null) {
        matched.addAll(exactMatches);
      }
      for (int i = 0; i < nonExact.length; i++) {
        InterceptorDefinition def = nonExact[i];
        ClassMatcher classMatcher = def.getPointcut().getClassMatcher();
        // Keep the two checks the registry has always used: the name-based one decides patterns
        // and ANY, the reflective one decides interface/superclass/annotation. The reflective one
        // gets the real class: resolving its own name from a thread's context loader would either
        // define it a second time or, for a class an isolated loader defined from an array, fail
        // outright — and a class whose pointcut was decided from its class file header would then
        // carry the weave with no interceptor to dispatch to.
        if (classMatcher.matches(className)
            || (targetClass != null && registry.matchesLoadedClass(classMatcher, targetClass))) {
          matched.add(def);
        }
      }
      // Same order as DefaultInterceptorRegistry#getInterceptorsForClass: priority, then
      // @DeclarePrecedence. The advice runs the interceptors in this order, so it must not differ
      // from what the registry would have answered.
      matched.sort(orderComparator(precedence));
      this.all = matched.toArray(NO_DEFINITIONS);
      this.allView = java.util.Collections.unmodifiableList(java.util.Arrays.asList(this.all));
      boolean callSite = false;
      boolean nameFilters = false;
      for (int i = 0; i < all.length; i++) {
        if (all[i].isCallSiteTracking()) {
          callSite = true;
        }
        if (isNameDecidable(all[i])) {
          nameFilters = true;
        }
      }
      this.tracksCallSite = callSite;
      this.hasNameFilters = nameFilters;
    }

    DispatchView dispatchFor(String methodName) {
      DispatchView cached = views.get(methodName);
      if (cached != null) {
        return cached;
      }
      DispatchView created = build(methodName);
      DispatchView prior = views.putIfAbsent(methodName, created);
      return prior != null ? prior : created;
    }

    private DispatchView build(String methodName) {
      InterceptorDefinition[] selected;
      if (!hasNameFilters) {
        // Every definition uses an ANY/annotation/args matcher: they all stay candidates for
        // every method, so the class-level selection is already the answer.
        selected = all;
      } else {
        java.util.List<InterceptorDefinition> kept = new java.util.ArrayList<>(all.length);
        for (int i = 0; i < all.length; i++) {
          if (canMatchMethod(all[i], methodName)) {
            kept.add(all[i]);
          }
        }
        selected = kept.isEmpty() ? NO_DEFINITIONS : kept.toArray(NO_DEFINITIONS);
      }
      String methodKey = className + "." + methodName;
      return new DispatchView(
          selected,
          tracksCallSite,
          anyAround(selected),
          anyInstanceBound(selected),
          hasStandardDefs(selected),
          methodKey,
          com.github.cc11001100.weavergirl.api.interceptor.ReturnVersion.counterFor(methodKey));
    }
  }

  /** One registry generation's definitions, split into exact-name and scanned halves. */
  private static final class DispatchCache {
    final DefaultInterceptorRegistry registry;
    final long generation;
    final java.util.Map<String, java.util.List<InterceptorDefinition>> exactByClass;
    volatile InterceptorDefinition[] nonExact;
    final java.util.Map<String, Integer> precedence;
    /**
     * Registrations already folded into this cache. A registration that lands while this cache is
     * current is appended here instead of invalidating the whole generation, which turns a bulk
     * load of N pointcuts from N full rebuilds into one rebuild plus N appends.
     */
    final java.util.concurrent.atomic.AtomicLong appliedGeneration;
    final java.util.concurrent.ConcurrentHashMap<ClassIdentity, ClassPlan> plans =
        new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * Plans for names no class was found for, kept apart from {@link #plans}: a bare name carries no
     * loader, so keying it in the identity map could answer (or be answered by) a bootstrap-defined
     * class of the same name.
     */
    final java.util.concurrent.ConcurrentHashMap<String, ClassPlan> nameOnlyPlans =
        new java.util.concurrent.ConcurrentHashMap<>();
    final java.util.concurrent.ConcurrentHashMap<Class<?>, InterceptorDefinition[]> byInterceptorType =
        new java.util.concurrent.ConcurrentHashMap<>();

    DispatchCache(DefaultInterceptorRegistry registry, long generation) {
      this.registry = registry;
      this.generation = generation;
      this.appliedGeneration = new java.util.concurrent.atomic.AtomicLong(generation);
      java.util.Map<String, java.util.List<InterceptorDefinition>> exact = new java.util.HashMap<>();
      java.util.List<InterceptorDefinition> other = new java.util.ArrayList<>();
      java.util.List<InterceptorDefinition> definitions = registry.getAllDefinitions();
      for (int i = 0; i < definitions.size(); i++) {
        InterceptorDefinition def = definitions.get(i);
        ClassMatcher classMatcher = def.getPointcut().getClassMatcher();
        if (classMatcher.getMatchType() == ClassMatcher.MatchType.EXACT_NAME) {
          exact
              .computeIfAbsent(classMatcher.getPattern(), k -> new java.util.ArrayList<>())
              .add(def);
        } else {
          other.add(def);
        }
      }
      for (java.util.List<InterceptorDefinition> list : exact.values()) {
        list.sort(java.util.Comparator.comparingInt(InterceptorDefinition::getPriority));
      }
      this.exactByClass = exact;
      this.nonExact = other.toArray(NO_DEFINITIONS);
      // Resolved once per generation, not per class: it triggers a lazy precedence rebuild at
      // most once, and only when some aspect actually declares one.
      this.precedence = registry.getPrecedenceMap();
    }

    /**
     * Fold a definition registered after this cache was built into it, so the generation does not
     * have to be rebuilt for every registration.
     *
     * <p>Only definitions whose class matcher is decidable the same way the initial build split them
     * can be absorbed: an EXACT_NAME goes into the exact index, anything else into the scan list.
     * Both are re-sorted for the one key that changed, not for the whole registry, so the cost is
     * O(matching definitions for that key + log) rather than O(all definitions).
     *
     * @param definition the newly registered definition
     * @param generation the registry generation right after that registration
     * @return true when the definition was folded in; false when the caller must rebuild instead
     */
    boolean absorb(InterceptorDefinition definition, long generation) {
      ClassMatcher classMatcher = definition.getPointcut().getClassMatcher();
      if (classMatcher.getMatchType() == ClassMatcher.MatchType.EXACT_NAME) {
        String key = classMatcher.getPattern();
        java.util.List<InterceptorDefinition> list = new java.util.ArrayList<>(
            exactByClass.getOrDefault(key, java.util.Collections.emptyList()));
        list.remove(definition); // same-name replacement
        list.add(definition);
        list.sort(orderComparator(precedence));
        exactByClass.put(key, java.util.Collections.unmodifiableList(list));
        // The cached plan for that class is stale; drop every copy of it (one per loader that
        // defined a class of that name) so the next lookup rebuilds one class.
        dropPlansNamed(key);
      } else {
        InterceptorDefinition[] current = nonExact;
        boolean present = false;
        for (InterceptorDefinition d : current) {
          if (d == definition || d.getName().equals(definition.getName())) {
            present = true;
            break;
          }
        }
        if (!present) {
          InterceptorDefinition[] grown = java.util.Arrays.copyOf(current, current.length + 1);
          grown[current.length] = definition;
          nonExact = grown;
          // A loose matcher can match any class, so every cached plan might change.
          plans.clear();
        }
      }
      appliedGeneration.set(generation);
      return true;
    }

    /**
     * Fold every definition registered since the view was built in, in generation order. Uses the
     * registry's change ledger; a hole (an unregister, or a cleared ledger) means a full rebuild.
     *
     * @param registry the registry this cache belongs to
     * @param applied the generation the cache currently reflects
     * @return true when every change was folded in
     */
    boolean absorbSince(DefaultInterceptorRegistry registry, long applied) {
      java.util.List<InterceptorDefinition> changes =
          registry.changesSince(applied, registry.getGeneration());
      if (changes == null) {
        return false;
      }
      for (InterceptorDefinition definition : changes) {
        absorb(definition, registry.getGeneration());
      }
      appliedGeneration.set(registry.getGeneration());
      return true;
    }

    /**
     * The selection for one class, keyed by (defining loader, name).
     *
     * <p>The loader is part of the key because a reflective decision depends on it: an isolated
     * loader may define two classes with one name from different bytes, with different supertypes
     * and annotations. A view cached by the name alone would then answer the second class with the
     * first one's definitions, and the class whose matcher selected it would dispatch against
     * another class's hook set.
     */
    ClassPlan plan(Class<?> targetClass, String internalName) {
      ClassIdentity key = ClassIdentity.of(targetClass.getClassLoader(), internalName);
      ClassPlan plan = plans.get(key);
      if (plan != null) {
        return plan;
      }
      ClassPlan created =
          new ClassPlan(registry, targetClass, targetClass.getName(), exactByClass, nonExact,
              precedence);
      ClassPlan prior = plans.putIfAbsent(key, created);
      return prior != null ? prior : created;
    }

    /**
     * The selection for a class the caller has only a name for.
     *
     * <p>Only name-decidable matchers are kept: a superclass/interface/annotation clause is answered
     * by the loaded-class form of {@link #plan}, and a bare name cannot decide it without defining
     * the class. Every class-targeted dispatch path resolves the class first and falls back here
     * only when no class of that name exists, so this is a cold path (a diagnostic query, or a hook
     * running for a name that was never loaded).
     */
    ClassPlan planWithoutClass(String internalName) {
      ClassPlan plan = nameOnlyPlans.get(internalName);
      if (plan != null) {
        return plan;
      }
      ClassPlan created =
          new ClassPlan(registry, null, internalName.replace('/', '.'), exactByClass, nonExact,
              precedence);
      ClassPlan prior = nameOnlyPlans.putIfAbsent(internalName, created);
      return prior != null ? prior : created;
    }

    /** Drops every plan whose class has this name, whichever loader defined it. */
    void dropPlansNamed(String className) {
      String internalName = className.replace('.', '/');
      for (ClassIdentity key : plans.keySet()) {
        if (key.internalName().equals(internalName)) {
          plans.remove(key);
        }
      }
      nameOnlyPlans.remove(internalName);
    }

    /**
     * The definitions whose interceptor is an instance of {@code type}, in registration order.
     *
     * <p>Field and catch advice filter the whole registry by interceptor type on every event;
     * with thousands of pointcuts that is a per-access scan of everything. The type of a
     * registered interceptor cannot change, so the selection is stable for a generation.
     */
    InterceptorDefinition[] withInterceptorType(Class<?> type) {
      InterceptorDefinition[] cached = byInterceptorType.get(type);
      if (cached != null) {
        return cached;
      }
      java.util.List<InterceptorDefinition> allDefs = registry.getAllDefinitions();
      java.util.List<InterceptorDefinition> kept = new java.util.ArrayList<>();
      for (int i = 0; i < allDefs.size(); i++) {
        InterceptorDefinition def = allDefs.get(i);
        if (type.isInstance(def.getInterceptor())) {
          kept.add(def);
        }
      }
      InterceptorDefinition[] created =
          kept.isEmpty() ? NO_DEFINITIONS : kept.toArray(NO_DEFINITIONS);
      InterceptorDefinition[] prior = byInterceptorType.putIfAbsent(type, created);
      return prior != null ? prior : created;
    }
  }

  /** Priority order, refined by {@code @DeclarePrecedence} when any aspect declares one. */
  private static java.util.Comparator<InterceptorDefinition> orderComparator(
      java.util.Map<String, Integer> precedence) {
    if (precedence == null || precedence.isEmpty()) {
      return java.util.Comparator.comparingInt(InterceptorDefinition::getPriority);
    }
    return (a, b) -> {
      Integer pA = precedence.get(a.getAspectClassName());
      Integer pB = precedence.get(b.getAspectClassName());
      int cmp =
          Integer.compare(
              pA != null ? pA : Integer.MAX_VALUE, pB != null ? pB : Integer.MAX_VALUE);
      if (cmp != 0) {
        return cmp;
      }
      return Integer.compare(a.getPriority(), b.getPriority());
    };
  }

  /**
   * Whether a definition's method matcher can be decided from the method name alone.
   *
   * <p>Only a plain {@link Pointcut} qualifies. A composed pointcut ({@code and/or/not}) exposes a
   * combined method matcher that is merely an approximation of the whole expression — for example
   * the OR of two exact names reports only the first — so filtering by it would silently drop join
   * points the expression really matches.
   *
   * <p>ANY, ANNOTATION and ARGS matchers depend on more than the name (or must stay candidates
   * because the annotation decision was already made at weave time), so those are never filtered.
   */
  private static boolean isNameDecidable(InterceptorDefinition def) {
    Pointcut pointcut = def.getPointcut();
    if (pointcut.getClass() != Pointcut.class) {
      return false;
    }
    switch (pointcut.getMethodMatcher().getMatchType()) {
      case EXACT_NAME:
      case NAME_PATTERN:
      case SIGNATURE:
      case CONSTRUCTOR:
      case CFIELD_GET:
      case CFIELD_SET:
        return true;
      default:
        return false;
    }
  }

  /**
   * Whether {@code def} can still match {@code methodName}.
   *
   * <p>For name-decidable matchers this is the same check {@code matchRuntime} would run, so
   * dropping the definition here changes nothing but the work done per invocation. Everything else
   * is kept and left to {@code matchRuntime}.
   */
  private static boolean canMatchMethod(InterceptorDefinition def, String methodName) {
    if (!isNameDecidable(def)) {
      return true;
    }
    return def.getPointcut().getMethodMatcher().matches(methodName);
  }

  private static boolean anyAround(InterceptorDefinition[] definitions) {
    for (int i = 0; i < definitions.length; i++) {
      if (definitions[i].getInterceptor().hasAround()) {
        return true;
      }
    }
    return false;
  }

  private static boolean anyInstanceBound(InterceptorDefinition[] definitions) {
    for (int i = 0; i < definitions.length; i++) {
      if (definitions[i].getPointcut().isInstanceBound()) {
        return true;
      }
    }
    return false;
  }

  /** Whether any definition is dispatched by the standard enter/exit advice. */
  private static boolean hasStandardDefs(InterceptorDefinition[] definitions) {
    for (int i = 0; i < definitions.length; i++) {
      if (definitions[i].getAdviceMode() != InterceptorDefinition.AdviceMode.ARGUMENT_REWRITE) {
        return true;
      }
    }
    return false;
  }

  /** Whether any matching definition has an exit-phase callback; see {@link
   * InterceptorDefinition#implementsExitCallbacks()}. */
  private static boolean anyExitCallbacks(InterceptorDefinition[] definitions) {
    for (int i = 0; i < definitions.length; i++) {
      if (definitions[i].implementsExitCallbacks()) {
        return true;
      }
    }
    return false;
  }

  public static void logInterceptorError(String interceptorName, String phase, Throwable e) {
    LOG.warn("Interceptor '{}' failed in {}: {}", interceptorName, phase, e.getMessage());
  }

  public static void setRegistry(InterceptorRegistry registry) {
    dispatchCache = null; // invalidate cache on registry swap
    InterceptorHolder.registry = registry;
    // A new registry may share a generation number with the old one; bump the site serial so a
    // warm call site resolves against the registry that is actually installed.
    SITE_SERIAL.incrementAndGet();
  }

  /**
   * Callback run after a config reload so already-loaded classes pick up the new interceptors.
   *
   * <p>This lives here, and not on {@code ConfigWatcher}, because the watcher is loaded inside the
   * agent's isolated ClassLoader while the code that installs the callback may be loaded outside it.
   * This class is resolved parent-first, so both sides share the one field.
   */
  private static volatile Runnable retransformHook;

  /** Install the callback a config reload runs to retransform loaded classes. {@code null} clears it. */
  public static void setRetransformHook(Runnable hook) {
    retransformHook = hook;
  }

  /** The installed retransform callback, or {@code null} when none is installed. */
  public static Runnable getRetransformHook() {
    return retransformHook;
  }

  /**
   * Callback that opens a coalescing window on the agent's transformer, or {@code null}.
   *
   * <p>A reload path that makes several edits (a config reload replacing N definitions) should
   * batch them: a retransform per edit invalidates the code the previous one just recompiled, so
   * N small edits cost far more than one. Lives here for the same reason as the retransform hook —
   * a plugin-side watcher has no agent instance of its own.
   */
  public static void setCoalesceBeginHook(Runnable hook) {
    coalesceBeginHook = hook;
  }

  /** The installed coalesce-begin callback, or {@code null} when none is installed. */
  public static Runnable getCoalesceBeginHook() {
    return coalesceBeginHook;
  }

  /**
   * Callback that closes the coalescing window and applies the batched change once, or
   * {@code null}.
   */
  public static void setCoalesceFlushHook(Runnable hook) {
    coalesceFlushHook = hook;
  }

  /** The installed coalesce-flush callback, or {@code null} when none is installed. */
  public static Runnable getCoalesceFlushHook() {
    return coalesceFlushHook;
  }

  private static volatile Runnable coalesceBeginHook;
  private static volatile Runnable coalesceFlushHook;

  /**
   * Callback that unweaves and tears down the agent — removes every interceptor, releases the
   * transformer and restores already-woven classes to their original bytecode.
   *
   * <p>Lives here for the same reason as {@link #setRetransformHook}: the agent installs it from
   * outside the isolated ClassLoader, while the diagnostics plugin that calls it is loaded inside
   * it, and this class is resolved parent-first so both sides share the one field. Lets an operator
   * "detach" a dynamically attached agent without restarting the JVM.
   */
  private static volatile Runnable unweaveHook;

  /** Install the callback that fully unweaves the agent. {@code null} clears it. */
  public static void setUnweaveHook(Runnable hook) {
    unweaveHook = hook;
  }

  /** The installed unweave callback, or {@code null} when none is installed. */
  public static Runnable getUnweaveHook() {
    return unweaveHook;
  }

  /**
   * Whether one agent instance is live in this JVM. The flag lives here, not on the agent class,
   * because {@code premain}/{@code agentmain} run on the system-loaded agent while the teardown
   * path runs on the isolated copy inside {@code AgentClassLoader} — a static on the agent class
   * would be two separate fields and the detach would clear the wrong one. Parent-first resolution
   * keeps this a single value across both loaders.
   */
  private static volatile boolean agentInstanceLive;

  /**
   * Claim the single agent slot for this JVM.
   *
   * @return true when the caller may start; false when an agent is already live (a repeated attach)
   */
  public static synchronized boolean claimAgentInstance() {
    if (agentInstanceLive) {
      return false;
    }
    agentInstanceLive = true;
    return true;
  }

  /** Release the agent slot after a full uninstall, allowing a later re-attach. */
  public static synchronized void releaseAgentInstance() {
    agentInstanceLive = false;
  }

  public static InterceptorRegistry getRegistry() {
    return registry;
  }

  // --- Two-entry dispatch cache --------------------------------------------------------------
  //
  // The inlined advice resolves its dispatch view by (class, method) with two concurrent-map
  // lookups, measured at ~13 ns of a matched hook's cost. A genuinely hot call site repeats the
  // same (class, method) pair, so an entry cache is hit nearly always and is much cheaper than a
  // map: the check is a serial read plus two string comparisons. Two entries cover the usual
  // request-entry + data-access pair without letting them evict each other.
  //
  // Correctness under concurrency comes from two properties:
  //  - every registry structural change and every registry swap bumps the serial, so an entry made
  //    against an older hook set never matches; and
  //  - each entry's fields are volatile and the serial is stored last, so a reader either sees a
  //    complete entry or misses and resolves — a torn write can only cost one lookup.
  //
  // A call site that loses a race simply misses once and re-fills. Nothing is ever served from a
  // partially written entry, which is what keeps the fast path from turning a race into a wrong
  // hook set.

  private static final java.util.concurrent.atomic.AtomicLong SITE_SERIAL =
      new java.util.concurrent.atomic.AtomicLong();

  /** The serial of the installed registry; bumping it invalidates the single-entry cache. */
  public static long siteSerial() {
    return SITE_SERIAL.get();
  }

  /** Called by the registry when its structure changes, and by {@link #setRegistry} on a swap. */
  public static void noteRegistryChanged() {
    SITE_SERIAL.incrementAndGet();
  }

  /**
   * Two independent entries rather than one: an application usually has two or three genuinely hot
   * intercepted methods (a request entry point and a data access), and a single entry would make
   * them evict each other on every call. Two covers those without ever falling back to the map for
   * the common case; a third hot method simply misses both and resolves, which is exactly the cost
   * that existed before this cache.
   */
  private static volatile Object siteCacheView0;
  private static volatile Class<?> siteCacheClass0;
  private static volatile String siteCacheName0;
  private static volatile String siteCacheMethod0;
  private static volatile long siteCacheSerial0;

  private static volatile Object siteCacheView1;
  private static volatile Class<?> siteCacheClass1;
  private static volatile String siteCacheName1;
  private static volatile String siteCacheMethod1;
  private static volatile long siteCacheSerial1;

  /**
   * The cached dispatch view for {@code (className, methodName)}, or null on a miss.
   *
   * <p>Both arguments arrive as compile-time constants from the woven code, so the {@code ==}
   * comparisons are identity checks against the cached constants: a hit. A caller that happened to
   * pass an equal-but-distinct string only misses and resolves, which is the same answer for a
   * bounded amount more work — never a wrong one.
   */
  @SuppressWarnings("ReferenceEquality")
  public static DispatchView siteCache(String className, String methodName) {
    return siteCache(null, className, methodName);
  }

  /**
   * The cached dispatch view for one call site, keyed by the class, its name and the method.
   *
   * <p>The class is part of the key, not only its name: an isolated loader may define two classes
   * with the same name, and one site's view would then answer the other's call with a hook set
   * decided against the wrong supertypes. Passing null keeps the name-only behaviour.
   *
   * @param targetClass the class the woven call declares, or null for a name-only entry
   * @param className the class's dotted name (a compile-time constant in the woven code)
   * @param methodName the method name (also a compile-time constant)
   * @return the cached view, or null on a miss
   */
  @SuppressWarnings("ReferenceEquality")
  public static DispatchView siteCache(Class<?> targetClass, String className, String methodName) {
    long serial = SITE_SERIAL.get();
    Object view0 = siteCacheView0;
    if (serial == siteCacheSerial0
        && siteCacheClass0 == targetClass
        && siteCacheName0 == className
        && siteCacheMethod0 == methodName
        && view0 instanceof DispatchView) {
      return (DispatchView) view0;
    }
    Object view1 = siteCacheView1;
    if (serial == siteCacheSerial1
        && siteCacheClass1 == targetClass
        && siteCacheName1 == className
        && siteCacheMethod1 == methodName
        && view1 instanceof DispatchView) {
      return (DispatchView) view1;
    }
    return null;
  }

  /**
   * Publish a resolved view into a cache entry.
   *
   * <p>Alternates between the two entries so that one call site cannot keep evicting another's: a
   * site that misses slot 0 fills slot 1, and only its third miss takes slot 0 again. Each entry is
   * written field by field with the serial last, so a reader either sees a consistent entry or
   * misses and resolves.
   */
  public static void publishSiteCache(String className, String methodName, DispatchView view) {
    publishSiteCache(null, className, methodName, view);
  }

  /**
   * Publish a resolved view for one call site (see {@link #siteCache(Class, String, String)}).
   *
   * @param targetClass the class the woven call declares, or null for a name-only entry
   * @param className the class's dotted name
   * @param methodName the method name
   * @param view the view to publish
   */
  @SuppressWarnings("ReferenceEquality")
  public static void publishSiteCache(
      Class<?> targetClass, String className, String methodName, DispatchView view) {
    long serial = SITE_SERIAL.get();
    if (siteCacheSerial0 == serial
        && siteCacheClass0 == targetClass
        && siteCacheName0 == className
        && siteCacheMethod0 == methodName) {
      return; // already cached; another thread won the race
    }
    if (siteCacheSerial1 == serial
        && siteCacheClass1 == targetClass
        && siteCacheName1 == className
        && siteCacheMethod1 == methodName) {
      return;
    }
    // Alternation: the first fill goes to slot 0, the next miss elsewhere to slot 1, and only a
    // subsequent miss evicts slot 0. A reader cannot observe a half-written entry as a hit because
    // the serial is stored last.
    boolean slotZeroIsStale = siteCacheSerial0 != serial;
    if (slotZeroIsStale) {
      siteCacheClass0 = targetClass;
      siteCacheName0 = className;
      siteCacheMethod0 = methodName;
      siteCacheView0 = view;
      siteCacheSerial0 = serial;
    } else {
      siteCacheClass1 = targetClass;
      siteCacheName1 = className;
      siteCacheMethod1 = methodName;
      siteCacheView1 = view;
      siteCacheSerial1 = serial;
    }
  }

  /** The cache for {@code registry} at its current generation, rebuilding it when necessary. */
  private static DispatchCache cacheFor(DefaultInterceptorRegistry registry) {
    long generation = registry.getGeneration();
    DispatchCache cache = dispatchCache;
    if (cache != null && cache.registry == registry && cache.generation == generation) {
      return cache;
    }
    synchronized (dispatchCacheLock) {
      cache = dispatchCache;
      if (cache != null && cache.registry == registry) {
        // The same registry advanced its generation: try to absorb the definitions registered
        // since this cache was built, one append per registration, instead of rebuilding the whole
        // classification. A bulk load of N pointcuts would otherwise rebuild N times.
        long applied = cache.appliedGeneration.get();
        if (applied >= generation || cache.absorbSince(registry, applied)) {
          return cache;
        }
      }
      cache = new DispatchCache(registry, generation);
      dispatchCache = cache;
      return cache;
    }
  }

  /**
   * The interceptors matching {@code className}, priority-ascending.
   *
   * <p>Served from the per-generation dispatch cache: a registry holding thousands of pointcuts is
   * classified once, not scanned per call. The returned list is immutable and shared — callers must
   * not mutate it.
   */
  public static java.util.List<InterceptorDefinition> getInterceptorsForClassSnapshot(String className) {
    InterceptorRegistry reg = registry;
    if (reg == null) {
      return java.util.Collections.emptyList();
    }
    if (!(reg instanceof DefaultInterceptorRegistry)) {
      return reg.getInterceptorsForClass(className);
    }
    Class<?> loaded = loadedClass(className);
    return loaded == null
        ? reg.getInterceptorsForClass(className)
        : cacheFor((DefaultInterceptorRegistry) reg)
            .plan(loaded, className.replace('.', '/'))
            .allView;
  }

  /**
   * The definitions that can apply to one method of one class, pre-computed for the inlined advice.
   *
   * <p>This is the hot-path entry point: the result is cached per registry generation, class and
   * method name, so repeated invocations of the same method cost two hash lookups regardless of how
   * many pointcuts are registered. Definitions whose method matcher is an exact name are filtered
   * out for every other method name; pattern/annotation/ANY matchers stay candidates and are still
   * checked per invocation with {@code matchRuntime}.
   *
   * @param className the intercepted class
   * @param methodName the intercepted method name ({@code "<init>"} for constructors)
   * @return the dispatch view, never null
   */
  public static DispatchView dispatch(String className, String methodName) {
    Class<?> loaded = loadedClass(className);
    return loaded == null
        ? dispatchWithoutClass(className, methodName)
        : dispatch(loaded, methodName);
  }

  /**
   * The definitions that can apply to one method of a class the caller already holds.
   *
   * <p>Every advice has the class as a constant in the woven code, so this is the form they must
   * use: the class's own <em>loader</em> decides the pointcut's superclass/interface/annotation
   * clause. Resolving the candidate from its name through the thread's context loader answers null
   * for a type an isolated loader defined (a plugin's own jar, or a class generated at run time and
   * defined from an array), and a woven method then carries this engine's weave and dispatches to
   * nothing — the silent under-firing case, not a slower path.
   *
   * <p>Do not call this with a class the JVM is still defining: the reflective clause resolves the
   * <em>matcher's</em> pattern type, never the candidate itself, so a loaded class is safe.
   *
   * @param targetClass the intercepted class
   * @param methodName the intercepted method name ({@code "<init>"} for constructors)
   * @return the dispatch view, never null
   */
  public static DispatchView dispatch(Class<?> targetClass, String methodName) {
    InterceptorRegistry reg = registry;
    if (reg == null || targetClass == null) {
      return DispatchView.EMPTY;
    }
    if (!(reg instanceof DefaultInterceptorRegistry)) {
      return dispatchWithoutClass(targetClass.getName(), methodName);
    }
    return cacheFor((DefaultInterceptorRegistry) reg)
        .plan(targetClass, targetClass.getName().replace('.', '/'))
        .dispatchFor(methodName);
  }

  /**
   * The name-only dispatch, for a caller that cannot supply the class.
   *
   * <p>Correct only when the registry's matchers are all name-decidable (a pattern or an exact
   * name): a superclass/interface/annotation clause is answered false here, because deciding it
   * from a bare name would require defining the class.
   */
  private static DispatchView dispatchWithoutClass(String className, String methodName) {
    InterceptorRegistry reg = registry;
    if (reg == null || className == null) {
      return DispatchView.EMPTY;
    }
    if (!(reg instanceof DefaultInterceptorRegistry)) {
      java.util.List<InterceptorDefinition> defs = reg.getInterceptorsForClass(className);
      InterceptorDefinition[] array =
          defs.isEmpty() ? NO_DEFINITIONS : defs.toArray(NO_DEFINITIONS);
      boolean callSite = false;
      for (int i = 0; i < array.length; i++) {
        if (array[i].isCallSiteTracking()) {
          callSite = true;
          break;
        }
      }
      String methodKey = className + "." + methodName;
      return new DispatchView(
          array,
          callSite,
          anyAround(array),
          anyInstanceBound(array),
          hasStandardDefs(array),
          methodKey,
          com.github.cc11001100.weavergirl.api.interceptor.ReturnVersion.counterFor(methodKey));
    }
    Class<?> loaded = loadedClass(className);
    if (loaded == null) {
      // A superclass/interface/annotation clause cannot be answered from a bare name without
      // defining the class, and the class-targeted paths handed this name precisely because no
      // such class was found. Answer with those definitions absent rather than with candidates the
      // matcher never selected.
      return cacheFor((DefaultInterceptorRegistry) reg)
          .planWithoutClass(className.replace('.', '/'))
          .dispatchFor(methodName);
    }
    return cacheFor((DefaultInterceptorRegistry) reg)
        .plan(loaded, className.replace('.', '/'))
        .dispatchFor(methodName);
  }

  /**
   * The loaded class for a dotted name, or null when no loader can see it.
   *
   * <p>Resolution order: the class the engine recorded as woven (through its own loader), then the
   * defining thread's context loader, then this class's loader. The record comes first because a
   * generated or isolated class has no name an ordinary {@code Class.forName} resolves at all, while
   * the engine saw it being defined.
   *
   * <p>Only called from paths that hold a name and no class (the engine passes the class wherever it
   * has one). Every caller tolerates null, which is a cold path — a diagnostic query, or a hook
   * running for a name no class carries.
   */
  private static Class<?> loadedClass(String className) {
    if (className == null) {
      return null;
    }
    String internalName = className.replace('.', '/');
    ClassLoader context = Thread.currentThread().getContextClassLoader();
    if (context != null) {
      Class<?> woven = com.github.cc11001100.weavergirl.weave.SelfTransformer.wovenClass(
          context, internalName);
      if (woven != null) {
        return woven;
      }
    }
    Class<?> woven =
        com.github.cc11001100.weavergirl.weave.SelfTransformer.wovenClass(internalName);
    if (woven != null) {
      return woven;
    }
    try {
      if (context != null) {
        return Class.forName(className, false, context);
      }
    } catch (Throwable notThere) {
      // fall through to this class's loader
    }
    try {
      return Class.forName(className, false, InterceptorHolder.class.getClassLoader());
    } catch (Throwable unavailable) {
      return null;
    }
  }

  /**
   * The definitions whose interceptor is an instance of {@code type}, in registration order.
   *
   * <p>Served from the per-generation cache, so field and catch advice do not scan the whole
   * registry on every event when thousands of pointcuts are registered.
   *
   * @param type the interceptor type to filter by (e.g. {@code FieldInterceptor})
   * @return a shared, immutable array; never null
   */
  public static InterceptorDefinition[] definitionsWithInterceptorType(Class<?> type) {
    InterceptorRegistry reg = registry;
    if (reg == null || type == null) {
      return NO_DEFINITIONS;
    }
    if (!(reg instanceof DefaultInterceptorRegistry)) {
      java.util.List<InterceptorDefinition> allDefs = reg.getAllDefinitions();
      java.util.List<InterceptorDefinition> kept = new java.util.ArrayList<>();
      for (int i = 0; i < allDefs.size(); i++) {
        if (type.isInstance(allDefs.get(i).getInterceptor())) {
          kept.add(allDefs.get(i));
        }
      }
      return kept.isEmpty() ? NO_DEFINITIONS : kept.toArray(NO_DEFINITIONS);
    }
    return cacheFor((DefaultInterceptorRegistry) reg).withInterceptorType(type);
  }

  /**
   * Force-invalidate the cached dispatch views so the next lookup rebuilds from the underlying
   * registry. Called by {@code DefaultInterceptorRegistry}'s reload hooks and on registry swap.
   */
  public static void invalidateSnapshot() {
    dispatchCache = null;
  }

  // --- Global interception switch delegates ---

  /**
   * @return true if global interception is enabled. Consulted by {@code InterceptAdvice} on every
   *     enter/exit as a single volatile read.
   */
  /**
   * Re-entrancy guard: true while an interceptor callback (before/around/after/onException) is
   * running on this thread. A hook that calls another intercepted method (for example an interceptor
   * that logs by calling into a Map the JDBC plugin also weaves) would otherwise recurse until the
   * stack overflows. The inlined advice reads this at the top of the enter and, when set, skips
   * interception entirely so the nested call runs unobstructed.
   *
   * <p>A plain ThreadLocal&lt;Boolean&gt; rather than a depth counter: the common case is "not in a
   * callback" and a single get on a ThreadLocal that was never set returns null cheaply. Nested
   * callbacks (a callback that itself triggers another callback in the same thread) are covered
   * because the value stays true for the whole outermost call.
   */
  /**
   * Re-entrancy depth per thread. A counter, not a boolean, because {@code set()}/{@code remove()}
   * on a ThreadLocal costs ~20 ns each (the remove especially, which can force a stale-entry
   * sweep) and the guarded path runs on every intercepted call. Incrementing an int in a
   * thread-local array is ~7 ns for the pair, and nesting (a hook that calls another instrumented
   * method) increments rather than overwrites, so the outer call still sees "inside a callback"
   * when it returns.
   */
  private static final ThreadLocal<int[]> CALLBACK_DEPTH =
      ThreadLocal.withInitial(() -> new int[2]);

  /**
   * Per-thread carrier the exit shell fills with {@code [throwable, returnValue]} for the
   * out-of-line exit path, which may replace both. Reused so exit allocates nothing — the
   * allocation was what made the out-of-line shape slower than the inlined one it replaced.
   *
   * @return a two-element array owned by this thread
   */
  public static Object[] exitResultSlot() {
    return EXIT_RESULT.get();
  }

  private static final ThreadLocal<Object[]> EXIT_RESULT =
      ThreadLocal.withInitial(() -> new Object[2]);

  /**
   * The advice's per-thread hot-path state: {@code [re-entrancy depth, telemetry sample counter]}.
   *
   * <p>Three things the advice needs on every intercepted call previously cost three thread-local
   * lookups — the re-entrancy check, the callback depth, and the telemetry sampling counter. They
   * are all per-thread counters, so one lookup returns all of them. The slot is the same array the
   * depth and the sampler mutate, so no caller has to fetch it twice.
   *
   * @return {@code [depth, sampleCounter]} owned by this thread
   */
  public static int[] threadSlot() {
    return CALLBACK_DEPTH.get();
  }

  /** True when this thread is inside an interceptor callback; the advice must not re-enter. */
  /**
   * Frames currently active on this thread, for start-of-call de-duplication.
   *
   * <p>A hook fires on a woven method's entry. When one woven method's body calls another woven
   * method that was hooked by the same definition (the shapes dynamic JVM languages generate
   * everywhere: a Clojure fn's {@code invoke} delegating to {@code invokeStatic}, a Scala
   * companion's static forwarder calling its {@code MODULE$} instance), the same logical call
   * fires the hook twice. This slot records "definition X is already active on this thread" so
   * the inner one can be skipped.
   *
   * <p>Not cumulative by definition name: a hook that legitimately calls a second method of the
   * same definition (a service method calling another service method) is a different call, and
   * the depth returns to zero between them.
   */
  private static final ThreadLocal<String[]> ACTIVE_FRAMES = new ThreadLocal<String[]>() {
    @Override
    protected String[] initialValue() {
      return new String[16];
    }
  };

  /** How many frames one thread may nest before another hook would be treated as inner. */
  private static final int MAX_ACTIVE_FRAMES = 16;

  /**
   * Whether {@code definitionName} is already running on this thread's call chain. If it is not,
   * the frame is pushed and {@code true} is returned; a caller must pair a {@code true} with
   * {@link #exitCallFrame}.
   *
   * @param definitionName the definition name to test and, when absent, push
   * @return true when this is the outermost call of that definition on this thread
   */
  /**
   * Marks the definitions of one woven entry as active and reports how many were new.
   *
   * <p>Returns the number of definitions pushed; {@link #popCallFrames} releases exactly that
   * many. A count rather than a list is what the exit path needs: the engine's exit hook does not
   * receive the pushed names, and the per-thread frame table is a stack, so "pop the top n" is
   * exact as long as enter and exit are paired -- which they always are on the engine path.
   *
   * @param definitionNames the definitions this entry would dispatch to
   * @return the number pushed (0 when an outer entry already covers every one of them)
   */
  public static int pushCallFrames(String[] definitionNames) {
    if (definitionNames == null || definitionNames.length == 0) {
      return 0;
    }
    String[] frames = ACTIVE_FRAMES.get();
    int pushed = 0;
    for (int n = 0; n < definitionNames.length; n++) {
      String name = definitionNames[n];
      boolean active = false;
      for (int i = 0; i < frames.length; i++) {
        if (name.equals(frames[i])) {
          active = true;
          break;
        }
      }
      if (active) {
        continue;
      }
      for (int i = 0; i < frames.length; i++) {
        if (frames[i] == null) {
          frames[i] = name;
          pushed++;
          break;
        }
      }
    }
    return pushed;
  }

  /**
   * Releases {@code count} frames pushed by {@link #pushCallFrames}.
   *
   * @param count how many this entry pushed
   */
  public static void popCallFrames(int count) {
    if (count <= 0) {
      return;
    }
    String[] frames = ACTIVE_FRAMES.get();
    int cleared = 0;
    for (int i = frames.length - 1; i >= 0 && cleared < count; i--) {
      if (frames[i] != null) {
        frames[i] = null;
        cleared++;
      }
    }
  }

  /** Per-entry frame counts, so the exit that pairs with an enter knows how many to free. */
  private static final ThreadLocal<int[]> CALL_DEPTHS = new ThreadLocal<int[]>() {
    @Override
    protected int[] initialValue() {
      return new int[16];
    }
  };
  private static final ThreadLocal<int[]> CALL_DEPTH_COUNT = new ThreadLocal<int[]>() {
    @Override
    protected int[] initialValue() {
      return new int[1];
    }
  };

  /** Records that the current entry pushed {@code count} frames. */
  public static void enterCallDepth(int count) {
    int[] depths = CALL_DEPTHS.get();
    int[] depth = CALL_DEPTH_COUNT.get();
    if (depth[0] < depths.length) {
      depths[depth[0]++] = count;
    }
  }

  /** Frees the frames recorded by the innermost {@link #enterCallDepth}, if any. */
  public static void exitCallDepth() {
    int[] depths = CALL_DEPTHS.get();
    int[] depth = CALL_DEPTH_COUNT.get();
    if (depth[0] <= 0) {
      return;
    }
    int pushed = depths[--depth[0]];
    depths[depth[0]] = 0;
    popCallFrames(pushed);
  }

  /** Whether any frame is active on this thread; for tests and diagnostics. */
  public static int activeCallFrameCount() {
    String[] frames = ACTIVE_FRAMES.get();
    int count = 0;
    for (int i = 0; i < frames.length; i++) {
      if (frames[i] != null) {
        count++;
      }
    }
    return count;
  }

  public static boolean isInCallback() {
    return CALLBACK_DEPTH.get()[0] > 0;
  }

  /**
   * The single guard every advice shell asks before doing its work: skip when the thread is inside
   * a callback, or is one of the agent's own AI workers. Keeping the two checks here, rather than
   * repeating them in eight advice classes, means the "agent-internal thread" rule cannot be added
   * to one join point and silently missed on another.
   *
   * <p>The AI check is a thread-local read that answers {@code false} on every application thread,
   * so a woven method pays the same one lookup it already paid for the re-entrancy guard.
   */
  public static boolean shouldSkip() {
    if (isInCallback()) {
      return true;
    }
    // The AI worker mark lives in the API so the pool and this advice share one slot.
    return com.github.cc11001100.weavergirl.api.ai.AiThreads.isInternalThread();
  }

  /**
   * The depth counter for the current thread, for a caller that will increment and decrement it
   * repeatedly within one call. Fetching it once and holding it avoids a second thread-local
   * lookup per callback.
   *
   * @return the mutable depth slot for this thread
   */
  public static int[] callbackDepthSlot() {
    return CALLBACK_DEPTH.get();
  }

  /** Mark that this thread is entering an interceptor callback (call {@link #exitCallback} after). */
  public static void enterCallback() {
    CALLBACK_DEPTH.get()[0]++;
  }

  /** Mark that the interceptor callback on this thread has finished. */
  public static void exitCallback() {
    int[] depth = CALLBACK_DEPTH.get();
    if (depth[0] > 0) {
      depth[0]--;
    }
  }

  public static boolean isInterceptionEnabled() {
    return GlobalInterceptionSwitch.isEnabled();
  }

  /** Process-wide kill-switch toggle. */
  public static void setInterceptionEnabled(boolean enabledFlag, String source) {
    GlobalInterceptionSwitch.setEnabled(enabledFlag, source);
  }

  // --- AgentStatus delegates ---

  public static void incrementInterceptorInvocationCount() {
    AgentStatus.getInstance().incrementInterceptorInvocationCount();
    AgentMonitor.getInstance().incrementInterceptCount();
  }

  /**
   * The current registry generation, or {@code 0} when no registry is installed.
   *
   * <p>The inlined advice stamps the generation onto the state it carries from enter to exit; exit
   * reuses enter's dispatch view only when this value is unchanged, i.e. when no registration
   * happened during the call. One volatile read instead of a hash lookup on the hot path.
   *
   * @return the generation of the installed registry, or 0
   */
  public static long currentGeneration() {
    InterceptorRegistry reg = registry;
    if (reg instanceof DefaultInterceptorRegistry) {
      return ((DefaultInterceptorRegistry) reg).getGeneration();
    }
    return 0L;
  }

  public static void incrementInterceptorErrorCount() {
    AgentStatus.getInstance().incrementInterceptorErrorCount();
  }

  public static void recordInterceptTime(long nanos) {
    AgentMonitor.getInstance().addInterceptTime(nanos);
  }

  // --- Circuit breaker delegates ---

  /**
   * Whether a hook may run now. When the breaker is switched off
   * ({@code -Dweavergirl.circuitBreaker.enabled=false}), every hook is allowed — the breaker
   * reasons about hook health, which a deployment that never wants auto-degradation does not need.
   */
  public static boolean shouldInvoke(String interceptorName) {
    if (!com.github.cc11001100.weavergirl.api.config.PerformanceSwitches
        .isCircuitBreakerEnabled()) {
      return true;
    }
    return circuitBreaker.shouldInvoke(interceptorName);
  }

  /**
   * Retune the per-hook circuit breaker from agent configuration.
   *
   * <p>The breaker is a static singleton because the inlined advice reaches it parent-first; this
   * is the one seam that lets bootstrap and dynamic config change its thresholds.
   *
   * @param failureThreshold consecutive failures that trip a hook, {@code <= 0} keeps the current
   * @param cooldownMillis cooldown before a retry, {@code <= 0} keeps the current
   */
  public static void configureCircuitBreaker(int failureThreshold, long cooldownMillis) {
    circuitBreaker.configure(failureThreshold, cooldownMillis);
  }

  /** Clear every hook's breaker state and restore the defaults. For test cleanup only. */
  public static void resetCircuitBreakerForTest() {
    circuitBreaker.resetForTest();
  }

  /** @return the breaker's current failure threshold, for diagnostics and tests. */
  public static int getCircuitBreakerFailureThreshold() {
    return circuitBreaker.getFailureThreshold();
  }

  /** @return the breaker's current cooldown in millis, for diagnostics and tests. */
  public static long getCircuitBreakerCooldownMillis() {
    return circuitBreaker.getCooldownMillis();
  }

  public static void recordInterceptorSuccess(String interceptorName) {
    circuitBreaker.recordSuccess(interceptorName);
  }

  public static void recordInterceptorFailure(String interceptorName) {
    circuitBreaker.recordFailure(interceptorName);
  }

  /**
   * Record an interceptor outcome and its duration, driving both failure-count and slow-call
   * (auto-degradation) circuit breaking in one call. Used by the inlined {@code @Advice} so a hook
   * that is consistently slow — but never throws — is still tripped.
   *
   * Also records plugin-level performance metrics for health monitoring.
   */
  public static void recordOutcome(String interceptorName, boolean success, long durationNanos) {
    if (com.github.cc11001100.weavergirl.api.config.PerformanceSwitches
        .isCircuitBreakerEnabled()) {
      circuitBreaker.recordOutcome(interceptorName, success, durationNanos);
    }
    // Record plugin-level metrics for health monitoring. The name is parsed once per hook; the
    // parse allocates substrings and this runs on every intercepted call. Switchable separately:
    // the plugin mirror duplicates what the per-hook metrics already record.
    if (!com.github.cc11001100.weavergirl.api.config.PerformanceSwitches
        .isPluginMetricsEnabled()) {
      return;
    }
    try {
      String pluginName = pluginNameFor(interceptorName);
      if (pluginName != null) {
        com.github.cc11001100.weavergirl.api.plugin.PluginPerformanceTracker.recordInvocationByName(
            pluginName, durationNanos / 1_000_000, !success);
      }
    } catch (Throwable t) {
      // Don't let plugin performance tracking break the core interceptor pipeline
      LOG.debug("Failed to record plugin performance metrics: {}", t.getMessage());
    }
  }

  /** Parsed plugin names, with {@code ""} standing in for "no plugin" (null is not cacheable). */
  private static final java.util.concurrent.ConcurrentHashMap<String, String> PLUGIN_NAMES =
      new java.util.concurrent.ConcurrentHashMap<>();

  private static String pluginNameFor(String interceptorName) {
    if (interceptorName == null) {
      return null;
    }
    String cached = PLUGIN_NAMES.get(interceptorName);
    if (cached != null) {
      return cached.isEmpty() ? null : cached;
    }
    String parsed = extractPluginName(interceptorName);
    String stored = parsed == null ? "" : parsed;
    String prior = PLUGIN_NAMES.putIfAbsent(interceptorName, stored);
    return prior != null ? (prior.isEmpty() ? null : prior) : parsed;
  }

  /**
   * Extract plugin name from interceptor definition name.
   *
   * <p>Definition naming convention: {@code pluginName-classPattern-methodPattern} or
   * {@code pluginName-field-fieldName} or {@code pluginName-catch-exceptionType}.
   * Extract everything before the first dot (which separates class pattern from method pattern).
   */
  private static String extractPluginName(String interceptorName) {
    if (interceptorName == null) {
      return null;
    }
    int dotIndex = interceptorName.indexOf('.');
    if (dotIndex < 0) {
      // No class pattern (unusual), return the whole name
      return interceptorName;
    }
    // Find the last hyphen before the dot to separate plugin name from class pattern
    int lastHyphen = interceptorName.lastIndexOf('-', dotIndex);
    if (lastHyphen < 0) {
      // No hyphen before dot, entire name is plugin name
      return interceptorName.substring(0, dotIndex);
    }
    // Skip kind markers like "-field-" or "-catch-"
    String beforeHyphen = interceptorName.substring(0, lastHyphen);
    int kindMarker = beforeHyphen.lastIndexOf('-');
    if (kindMarker >= 0) {
      String suffix = beforeHyphen.substring(kindMarker + 1);
      if ("field".equals(suffix) || "catch".equals(suffix)) {
        return beforeHyphen.substring(0, kindMarker);
      }
    }
    return beforeHyphen;
  }

  /**
   * Read-only snapshot of every interceptor's circuit-breaker state, for the agent's /stats
   * exposition. Returns an empty list until any hook has been observed.
   */
  public static java.util.List<InterceptorCircuitBreaker.BreakerSnapshot> getBreakerSnapshots() {
    return circuitBreaker.snapshot();
  }

  // --- CallSite tracking delegate ---

  /**
   * Whether any definition matching {@code className} asked for call-site tracking.
   *
   * <p>Answered from the same per-generation class plan the dispatch loop uses, so it costs one
   * hash lookup and no registry scan. The inlined advice reads {@code DispatchView.tracksCallSite}
   * instead (it already holds the view); this method remains for callers that only have the class
   * name.
   *
   * @param className the intercepted class
   * @return true when at least one matching definition opted into call-site tracking
   */
  public static boolean tracksCallSite(String className) {
    InterceptorRegistry reg = registry;
    if (reg == null || className == null) {
      return false;
    }
    if (!(reg instanceof DefaultInterceptorRegistry)) {
      java.util.List<InterceptorDefinition> defs = reg.getInterceptorsForClass(className);
      for (int i = 0; i < defs.size(); i++) {
        if (defs.get(i).isCallSiteTracking()) {
          return true;
        }
      }
      return false;
    }
    Class<?> loaded = loadedClass(className);
    if (loaded == null) {
      return cacheFor((DefaultInterceptorRegistry) reg)
          .planWithoutClass(className.replace('.', '/'))
          .tracksCallSite;
    }
    return cacheFor((DefaultInterceptorRegistry) reg)
        .plan(loaded, className.replace('.', '/'))
        .tracksCallSite;
  }

  /**
   * Capture the caller information for the intercepted method invocation. Called by the inlined
   * advice at method/constructor entry time.
   *
   * <p>This method lives in InterceptorHolder (not in the advice class itself) because ByteBuddy
   * validates the entire advice class when inlining — any method referencing {@code
   * Throwable.getStackTrace()} or {@code Thread.getStackTrace()} in the advice class causes the
   * advice to fail silently. By delegating through InterceptorHolder, the inlined code only
   * contains a static method call, and the actual stack-walking logic stays on the agent
   * classloader.
   *
   * @param invocation the MethodInvocation to populate with caller info
   */
  /**
   * Resolves a deferred caller capture: the class, method and line of the first frame that is not
   * this invocation's target class and not agent infrastructure.
   *
   * <p>Registered as {@link MethodInvocation#setCallerResolver} at bootstrap so the deferred read
   * can find it without the API depending on the core module. It is the bounded caller search
   * ({@link ThreadStacks#firstExternal}), not a full trace: on Java 9+ that stays in the low
   * thousands of ns as the stack grows, where the full {@code Throwable} trace it replaced reaches
   * tens of thousands of ns on a framework-deep stack. It also is the reason the advice only
   * requests a capture instead of performing one.
   *
   * @param invocation the invocation whose caller is wanted
   */
  public static void resolveCaller(MethodInvocation invocation) {
    Class<?> targetClass = invocation.getTargetClass();
    String targetName = targetClass != null ? targetClass.getName() : null;
    StackTraceElement frame = ThreadStacks.firstExternal(targetName);

    Class<?> callerClass = null;
    String callerMethod = null;
    int callerLine = -1;
    if (frame != null) {
      callerMethod = frame.getMethodName();
      callerLine = frame.getLineNumber();
      callerClass = loadQuietly(frame.getClassName(), targetClass);
    }
    invocation.setCaller(callerClass, callerMethod, callerLine);
  }

  /** Loads a caller class by name without throwing; a loader that cannot see it is not an error. */
  private static Class<?> loadQuietly(String className, Class<?> near) {
    if (className == null) {
      return null;
    }
    // The calling class lives beside the target far more often than beside whatever the thread's
    // context loader happens to be: a framework worker thread has the app loader, but a pool
    // thread owned by a library may not. Try the target's loader first, then the context loader.
    ClassLoader[] loaders = {
      near != null ? near.getClassLoader() : null,
      Thread.currentThread().getContextClassLoader()
    };
    for (int i = 0; i < loaders.length; i++) {
      try {
        return Class.forName(className, false, loaders[i]);
      } catch (Throwable hidden) {
        // next loader
      }
    }
    return null;
  }

  /**
   * Finds the first frame that is neither the target class nor the agent, from a throwable trace.
   *
   * <p>Used on every JVM: {@code StackWalker} measured 882–940 ns for an early-terminated walk
   * here, the throwable trace 777 ns, and a full trace is what the caller search needs anyway
   * (the target class may appear at more than one depth when the advice was inlined). One path
   * also keeps the skip rules in one place — the same rules tests pin.
   */
  static {
    // Install the deferred caller resolver here, not in WeaverGirl.bootstrap: a test (or an
    // embedder) that installs a WeaverTransformer directly never reaches bootstrap, and the lazy
    // capture would then answer null forever. A class's own static init is the one place every
    // caller of this class goes through.
    MethodInvocation.setCallerResolver(InterceptorHolder::resolveCaller);
  }

  /** The loader of the class that declared an agent frame, read once. */
  private static final ClassLoader AGENT_LOADER = InterceptorHolder.class.getClassLoader();

  /**
   * Whether a frame was produced by agent code.
   *
   * <p>Two signals: the class named in the frame is ours by name (cheap, covers the inlined
   * advice that appears under a target class), or its class loads from the agent loader. The
   * loader test is what lets a caller in the agent's own package tree — a test fixture, a sample
   * application — still be found.
   */
  private static boolean isAgentFrame(String frameClass) {
    if (frameClass.startsWith("com.github.cc11001100.weavergirl.core.")
        || frameClass.startsWith("com.github.cc11001100.weavergirl.api.")) {
      return true;
    }
    if (frameClass.startsWith("jdk.internal.reflect.")
        || frameClass.startsWith("sun.reflect.")
        || frameClass.startsWith("java.lang.reflect.")
        || frameClass.startsWith("java.lang.invoke.")) {
      return true;
    }
    // The loader alone cannot decide it: in a test (or a flat-classpath embedder) the agent's
    // loader is the same loader the caller's classes come from, so every frame would look like
    // ours. The agent's namespace is what actually identifies its own frames; the loader check
    // only confirms the class is not from a child-first plugin loader that reuses the name.
    if (!frameClass.startsWith("com.github.cc11001100.weavergirl.")) {
      return false;
    }
    Class<?> loaded = loadQuietly(frameClass, null);
    return loaded == null || loaded.getClassLoader() == AGENT_LOADER;
  }

  /**
   * The caller frame as {@code [class, method, line]}, from the one shared reader.
   *
   * <p>The skip rules differ from {@link ThreadStacks} on purpose: this resolves the caller of a
   * <em>woven target</em>, so it must skip the agent's own frames by loader (a fixture or a
   * customer class may legitimately live under the agent's package tree). Where the two overlap
   * (reflection hops, JDK library frames, the base's machinery) both read the same prefix list, so
   * they cannot drift. The capture is one walk; the class is resolved from it by the caller.
   */
  private static String[] firstExternalFrame(String targetClassName) {
    StackTraceElement frame =
        ThreadStacks.firstMatching(
            (frameClass, methodName) -> {
              if (frameClass.equals(targetClassName)) {
                return false;
              }
              if (frameClass.startsWith("jdk.internal.reflect.")
                  || frameClass.startsWith("sun.reflect.")
                  || frameClass.startsWith("java.lang.reflect.")
                  || frameClass.startsWith("java.lang.invoke.")) {
                return false;
              }
              return !isAgentFrame(frameClass);
            },
            ThreadStacks.defaultSearchBudget());
    if (frame == null) {
      return null;
    }
    return new String[] {
      frame.getClassName(), frame.getMethodName(), String.valueOf(frame.getLineNumber())
    };
  }

  public static void captureCaller(MethodInvocation invocation) {
    // Frame 0 is ThreadStacks' entry point, then this method, the inlined advice and the target
    // class. Index-based starts break as soon as a helper is inserted in between, so every skip is
    // decided by class name, and the walk stops at the first frame none of the rules skip.
    String targetClassName =
        invocation.getTargetClass() != null ? invocation.getTargetClass().getName() : null;
    StackTraceElement callerFrame =
        ThreadStacks.firstMatching(
            (frameClassName, methodName) -> isCallerFrame(frameClassName, targetClassName),
            ThreadStacks.defaultSearchBudget());
    if (callerFrame == null) {
      return;
    }
    String callerClassName = callerFrame.getClassName();
    try {
      invocation.setCaller(
          Class.forName(callerClassName, false, Thread.currentThread().getContextClassLoader()),
          callerFrame.getMethodName(),
          callerFrame.getLineNumber());
    } catch (ClassNotFoundException e) {
      // Caller class not visible to our classloader — store what we can
      invocation.setCaller(null, callerFrame.getMethodName(), callerFrame.getLineNumber());
    }
  }

  /**
   * Whether a frame is the caller {@link #captureCaller} is looking for: not the base, not the
   * target class, not agent infrastructure, not a reflection hop, not a test-runner intermediary.
   *
   * <p>Separate from {@code firstExternalFrame}'s rule on purpose: this one is used by products
   * that call it with their own target, and it treats every agent frame as infrastructure by prefix
   * where {@code isAgentFrame} additionally checks the class loader.
   */
  private static boolean isCallerFrame(String frameClassName, String targetClassName) {
    if (frameClassName.startsWith("com.github.cc11001100.weavergirl.api.util.ThreadStacks")
        || frameClassName.equals(InterceptorHolder.class.getName())) {
      return false;
    }
    // Frames of the intercepted target class: the inlined advice may appear at several depths.
    if (frameClassName.equals(targetClassName)) {
      return false;
    }
    if (frameClassName.startsWith("com.github.cc11001100.weavergirl.core.")
        || frameClassName.startsWith("com.github.cc11001100.weavergirl.api.")) {
      return false;
    }
    // Reflection / method-handle hops sit between the real caller and the intercepted method.
    if (frameClassName.startsWith("jdk.internal.reflect.")
        || frameClassName.startsWith("sun.reflect.")
        || frameClassName.startsWith("java.lang.reflect.")) {
      return false;
    }
    // Test / framework intermediaries.
    if (frameClassName.startsWith("org.junit.")
        || frameClassName.startsWith("org.testng.")
        || frameClassName.startsWith("org.junit.platform.commons.")) {
      return false;
    }
    // JDK utility frames that may appear in test runners.
    return !frameClassName.startsWith("java.util.")
        && !frameClassName.startsWith("java.lang.");
  }
}
