package com.github.cc11001100.weavergirl.core.registry;

import com.github.cc11001100.weavergirl.api.ValidationUtils;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.api.security.SecurityPolicy;
import com.github.cc11001100.weavergirl.api.security.SecurityAuditLog;
import com.github.cc11001100.weavergirl.annotation.DeclarePrecedence;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher;
import com.github.cc11001100.weavergirl.api.event.LifecycleEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Default thread-safe implementation of InterceptorRegistry. Uses a ConcurrentHashMap index for
 * fast class-level lookup.
 */
public class DefaultInterceptorRegistry implements InterceptorRegistry {

  private static final Logger log = LoggerFactory.getLogger(DefaultInterceptorRegistry.class);

  /**
   * The canonical, ordered definition list. A plain ArrayList, not a CopyOnWriteArrayList: every
   * append to a COW list copies the whole backing array, which made a bulk load of N pointcuts
   * O(N^2) in copying and dominated the registration profile. Concurrency is handled by the
   * registry monitor for writers and by the immutable snapshot in {@link #getAllDefinitions()} for
   * readers, so no reader ever touches this list directly while it changes.
   */
  private final List<InterceptorDefinition> definitions = new ArrayList<>();
  private volatile Map<String, List<InterceptorDefinition>> classIndex = new ConcurrentHashMap<>();
  /**
   * Definitions whose class matcher is not an exact name (pattern / annotation / superclass /
   * interface / any). Only these have to be examined on every lookup: an EXACT_NAME definition is
   * found through {@link #classIndex} and needs no scan. Kept as its own list so a registry with
   * thousands of exact-name pointcuts does not turn every lookup into a full scan.
   */
  private volatile List<InterceptorDefinition> looseDefinitions = java.util.Collections.emptyList();
  /**
   * Every definition by name. Register replaces by name and unregister removes by name; both used to
   * scan the whole list, which made a bulk load of N pointcuts O(N^2). The map makes each of those
   * O(1), which is what keeps a 10,000-pointcut load linear.
   */
  private final Map<String, InterceptorDefinition> definitionsByName =
      new ConcurrentHashMap<>();
  /**
   * Definitions registered since some earlier generation, kept so the dispatch cache can fold a
   * registration in instead of rebuilding its whole classification. Bounded: when it grows past
   * {@link #CHANGE_LEDGER_LIMIT} the oldest entries are dropped and a reader that needs them falls
   * back to a full rebuild.
   */
  private final java.util.concurrent.ConcurrentHashMap<Long, InterceptorDefinition>
      changeLedger = new java.util.concurrent.ConcurrentHashMap<>();
  private static final int CHANGE_LEDGER_LIMIT = 40_000;
  private volatile boolean indexDirty = true;
  private final AtomicLong generation = new AtomicLong();
  private final CopyOnWriteArrayList<Runnable> reloadHooks = new CopyOnWriteArrayList<>();
  private volatile SecurityPolicy securityPolicy;
  private final Map<String, Integer> precedenceMap = new ConcurrentHashMap<>();

  /**
   * The definitions registered at the given generations, in generation order, or {@code null} when
   * the ledger no longer holds that range (it was cleared, or that generation is older than the
   * ledger). A {@code null} means the caller must rebuild from scratch.
   *
   * @param fromGeneration the generation the caller's view was built at
   * @param toGeneration the current generation
   * @return the definitions registered in {@code (fromGeneration, toGeneration]}, or null
   */
  public java.util.List<InterceptorDefinition> changesSince(
      long fromGeneration, long toGeneration) {
    int span = (int) (toGeneration - fromGeneration);
    if (span <= 0) {
      return java.util.Collections.emptyList();
    }
    java.util.List<InterceptorDefinition> changes = new java.util.ArrayList<>(span);
    for (long g = fromGeneration + 1; g <= toGeneration; g++) {
      InterceptorDefinition definition = changeLedger.get(g);
      if (definition == null) {
        // A hole means an unregister (no ledger entry), which the cache cannot fold in.
        return null;
      }
      changes.add(definition);
    }
    return changes;
  }

  /** Return the current generation counter, incremented on every mutation. */
  public long getGeneration() {
    return generation.get();
  }

  public void setSecurityPolicy(SecurityPolicy policy) {
    this.securityPolicy = policy;
  }

  private SecurityPolicy getSecurityPolicy() {
    SecurityPolicy p = securityPolicy;
    return p != null ? p : SecurityPolicy.builder().defaultAllow(true).build();
  }

  /**
   * Register a hook to be invoked after any mutation (register/unregister/clear).
   * The hook runs inside the same lock as the mutation, so it must be fast and non-blocking.
   * Hooks are stored in a CopyOnWriteArrayList, so iteration is safe during invocation.
   */
  public void addReloadHook(Runnable hook) {
    if (hook != null) {
      reloadHooks.add(hook);
    }
  }

  /** Remove a previously registered reload hook. */
  public void removeReloadHook(Runnable hook) {
    reloadHooks.remove(hook);
  }

  /**
   * Invoke all registered reload hooks.
   *
   * <p>Must NOT be called while holding this registry's monitor: each hook is plugin code that may
   * block on another thread that is itself waiting for the registry lock — the startup deadlock this
   * used to cause. Callers run it after releasing the lock, once the definition is already visible.
   */
  private void fireReloadHooks() {
    for (Runnable hook : reloadHooks) {
      try {
        hook.run();
      } catch (Throwable t) {
        log.warn("[DynamicRegistry] Reload hook failed: {}", t.getMessage());
      }
    }
  }

  /**
   * Refresh the precedence map by scanning all registered aspect classes for {@link DeclarePrecedence}
   * annotations. The precedence map assigns each aspect class a stable precedence index based on its
   * position in its own declaration.
   */
  /**
   * Aspect names that failed to resolve to a class. {@code getAspectClassName()} falls back to
   * the definition name, which is not a class, so every registration used to repeat a failing
   * {@code Class.forName} per definition — quadratic, and the dominant cost of the
   * concurrent-registration stress tests. Names that do resolve are not cached, so a precedence
   * annotation added later is still picked up.
   */
  private final Set<String> precedenceUnresolvable = new HashSet<>();

  /**
   * The ordered names declared by one aspect's {@link DeclarePrecedence}, cached by aspect name.
   * An aspect class cannot gain an annotation after it is loaded, so this never goes stale; an
   * empty array means "loaded, no annotation". Caching here is what keeps registration linear:
   * rebuilding the precedence map used to resolve every aspect through {@code Class.forName} once
   * per definition, which is quadratic in the number of pointcuts.
   */
  private final Map<String, String[]> aspectPrecedence = new ConcurrentHashMap<>();

  /**
   * Set on every mutation; the map is rebuilt lazily inside {@link #rebuildIndex()}, in the same
   * synchronized pass that rebuilds the class index, so a burst of registrations pays for one
   * rebuild instead of one per definition.
   */
  private volatile boolean precedenceDirty = true;

  /** Resolves one aspect's declared order, or {@code null} when the aspect cannot be loaded. */
  private String[] aspectOrder(String aspectName) {
    if (precedenceUnresolvable.contains(aspectName)) {
      return null;
    }
    String[] cached = aspectPrecedence.get(aspectName);
    if (cached != null) {
      return cached;
    }
    try {
      Class<?> aspectClass = tryLoad(aspectName);
      if (aspectClass == null) {
        throw new IllegalStateException("Cannot resolve class " + aspectName);
      }
      DeclarePrecedence declarePrecedence = aspectClass.getAnnotation(DeclarePrecedence.class);
      if (declarePrecedence == null) {
        aspectPrecedence.put(aspectName, new String[0]);
        return new String[0];
      }
      String[] ordered = declarePrecedence.value().split(",");
      for (int i = 0; i < ordered.length; i++) {
        ordered[i] = ordered[i].trim();
      }
      aspectPrecedence.put(aspectName, ordered);
      return ordered;
    } catch (Throwable t) {
      precedenceUnresolvable.add(aspectName);
      log.debug("Failed to load aspect class {} for precedence resolution: {}", aspectName, t.getMessage());
      return null;
    }
  }

  /**
   * The {@code @DeclarePrecedence} index (aspect class name to ordering position), refreshed
   * lazily after a mutation. Empty when no aspect declares precedence.
   *
   * <p>Read by {@code InterceptorHolder}'s dispatch cache, which must order the definitions it
   * hands to the inlined advice exactly as {@link #getInterceptorsForClass(String)} does.
   */
  public Map<String, Integer> getPrecedenceMap() {
    if (precedenceDirty) {
      synchronized (this) {
        refreshPrecedence();
      }
    }
    if (precedenceMap.isEmpty()) {
      return java.util.Collections.emptyMap();
    }
    // A snapshot: the map is cleared and refilled in place on the next mutation, and the dispatch
    // cache must keep the ordering it was built with for its whole generation.
    synchronized (this) {
      return new java.util.HashMap<>(precedenceMap);
    }
  }

  private synchronized void refreshPrecedence() {
    if (!precedenceDirty) {
      return;
    }
    // The aspect name declared by @DeclarePrecedence is resolved to a class only to read the
    // annotation; the actual ordering must be recorded under the definition's own aspect class
    // name, which is what the lookup in getInterceptorsForClass and the dispatch cache read. A
    // dotted nested-class spelling (Repro.Aspect) never equals Class.getName() (Repro$Aspect),
    // and after the dots-to-dollars walk the resolved name no longer matches the definition
    // string either, so both forms are mapped below.
    Map<String, Integer> newMap = new LinkedHashMap<>();
    for (InterceptorDefinition def : getAllDefinitions()) {
      String aspectName = def.getAspectClassName();
      if (aspectName == null || aspectName.isEmpty()) {
        continue;
      }
      String[] ordered = aspectOrder(aspectName);
      if (ordered == null) {
        continue;
      }
      for (int i = 0; i < ordered.length; i++) {
        String name = ordered[i];
        if (name.isEmpty()) {
          continue;
        }
        newMap.putIfAbsent(name, i);
        // Nested classes are written with dots in source and dollars in Class.getName().
        Class<?> resolved = resolveAspectClass(name);
        if (resolved != null) {
          newMap.putIfAbsent(resolved.getName(), i);
        }
        // The definition carries its aspect class's own getName() spelling; give it the same
        // index so a dotted declaration still orders the definition it names.
        if (def.getAspectClassName() != null
            && (name.equals(def.getAspectClassName())
                || (resolved != null && resolved.getName().equals(def.getAspectClassName())))) {
          newMap.put(def.getAspectClassName(), i);
        }
      }
    }
    precedenceMap.clear();
    precedenceMap.putAll(newMap);
    precedenceDirty = false;
  }

  /**
   * {@code @DeclarePrecedence} names nested classes with dots. {@code Class.getName()} uses
   * {@code $}. Walk the dots from the right until the class loads.
   */
  private static Class<?> resolveAspectClass(String name) {
    Class<?> direct = tryLoad(name);
    if (direct != null) {
      return direct;
    }
    // A nested class written in source form (Outer.Middle.Inner) uses dots where the binary name
    // uses dollars. Rewriting only the last dot handles one level; try every dot in the suffix so
    // a two-level nest resolves too. The outermost class always uses dots (it is a package).
    int firstDollarlessDot = name.lastIndexOf('.');
    while (firstDollarlessDot >= 0) {
      String prefix = name.substring(0, firstDollarlessDot);
      String nested = name.substring(firstDollarlessDot + 1);
      // Every combination of '.' -> '$' within the nested suffix.
      Class<?> resolved = tryNestedCombinations(prefix, nested);
      if (resolved != null) {
        return resolved;
      }
      firstDollarlessDot = prefix.lastIndexOf('.');
    }
    return null;
  }

  private static Class<?> tryNestedCombinations(String prefix, String nested) {
    int dots = (int) nested.chars().filter(c -> c == '.').count();
    if (dots > 8) {
      return null; // pathological; a nest this deep is not a real class reference
    }
    for (int mask = 0; mask < (1 << dots); mask++) {
      StringBuilder candidate = new StringBuilder(prefix).append('$');
      int bit = 0;
      for (int i = 0; i < nested.length(); i++) {
        char c = nested.charAt(i);
        if (c == '.') {
          candidate.append(((mask >> bit++) & 1) == 1 ? '$' : '.');
        } else {
          candidate.append(c);
        }
      }
      Class<?> resolved = tryLoad(candidate.toString());
      if (resolved != null) {
        return resolved;
      }
    }
    return null;
  }

  /**
   * Resolve a class by name for precedence bookkeeping.
   *
   * <p>The thread context class loader alone is not enough: a thread that once ran with a
   * restricted or child-first loader pinned as its context loader leaves later resolutions
   * unable to see application classes, and {@code @DeclarePrecedence} then silently falls back
   * to registration order. Try the context loader first (the normal case, and the one that keeps
   * plugin-private classes visible), then the loader that defined this engine, then the system
   * loader. Only when every one of them fails does the caller treat the class as unresolvable.
   *
   * @param name the fully-qualified binary name
   * @return the class, or {@code null} when no loader can see it
   */
  private static Class<?> tryLoad(String name) {
    for (ClassLoader loader : resolutionLoaders()) {
      try {
        return Class.forName(name, false, loader);
      } catch (Throwable ignored) {
        // Try the next loader; null means the bootstrap loader, which is only consulted once.
      }
    }
    return null;
  }

  private static ClassLoader[] resolutionLoaders() {
    ClassLoader context = Thread.currentThread().getContextClassLoader();
    ClassLoader engine = DefaultInterceptorRegistry.class.getClassLoader();
    ClassLoader system = ClassLoader.getSystemClassLoader();
    // Null (the bootstrap loader) is appended last as a final attempt for JDK types.
    return new ClassLoader[] {context, engine, system, null};
  }

  // Plugin-ownership bookkeeping (the per-loader and per-declared-class maps plus the reflective
  // stack walk) lives in PluginCallStackTracker; these same-name static delegates are the API the
  // loader and tests call, and `ignoreCallStack` stays here as the test flag the tracker reads.

  /** Set by a test to pretend CallStack cannot be loaded, which is what a Java 8 runtime does. */
  public static volatile boolean ignoreCallStack = false;

  /**
   * Run {@code action} with {@code plugin} recorded as the owner of every interceptor registered on
   * this thread while it runs.
   */
  public static void registeringAs(
      com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin plugin, Runnable action) {
    PluginCallStackTracker.registeringAs(plugin, action);
  }

  /** The plugin whose registration is in progress on this thread, or {@code null}. */
  public static com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin registeringPlugin() {
    return PluginCallStackTracker.registeringPlugin();
  }

  /** Remember that {@code plugin} was loaded, so later registrations from its classes can be credited. */
  public static void track(com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin plugin) {
    PluginCallStackTracker.track(plugin);
  }

  /** Credit registrations made through {@code helper} to {@code plugin}. */
  public static void track(
      com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin plugin, Class<?> helper) {
    PluginCallStackTracker.track(plugin, helper);
  }

  /** Forget every tracked plugin and every declared loader. */
  public static void clearTracking() {
    PluginCallStackTracker.clearTracking();
  }

  /** Forget {@code plugin}, because it was unloaded. */
  public static void untrack(com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin plugin) {
    PluginCallStackTracker.untrack(plugin);
  }



  @Override
  public void register(InterceptorDefinition definition) {
    if (definition == null) {
      log.warn(
          "Attempted to register null InterceptorDefinition, ignoring. Call stack:",
          new Exception());
      return;
    }

    // Security policy enforcement
    SecurityPolicy policy = getSecurityPolicy();
    if (policy != null) {
      String targetClass = definition.getPointcut().getClassMatcher().getPattern();
      if (!policy.isClassAllowed(targetClass)) {
        log.warn("SecurityPolicy denied registration of interceptor {} for class {}", definition.getName(), targetClass);
        SecurityAuditLog.recordInterception(definition.getName(), targetClass, false);
        return;
      }
    }

    // Whoever is loading a plugin on this thread owns the definition, even when the plugin registered
    // it through a registry it reached on its own rather than the one it was handed.
    if (definition.getOwner() == null) {
      com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin owner =
          PluginCallStackTracker.registeringPlugin();
      if (owner == null) {
        // A plugin can register long after it loaded, and from a thread it started itself, where the
        // thread-local above is empty. The frame that called register still belongs to a class the
        // plugin defined, and that class says which plugin it was.
        owner = PluginCallStackTracker.pluginOnCallStack();
      }
      if (owner != null) {
        definition.setOwner(owner);
      }
    }

    synchronized (this) {
      InterceptorDefinition replaced = definitionsByName.put(definition.getName(), definition);
      if (replaced != null) {
        // Same name: replace in place rather than scanning the whole list for it.
        definitions.remove(replaced);
      }
      definitions.add(definition);
      indexDirty = true;
      // Precedence is rebuilt lazily by rebuildIndex(): doing it per registration made a bulk load
      // of thousands of pointcuts quadratic.
      precedenceDirty = true;
      long registeredAt = generation.incrementAndGet();
      // The hot path caches its dispatch view against the site serial; a new hook must invalidate
      // it or a warm method would never see the registration.
      InterceptorHolder.noteRegistryChanged();
      // Record what this registration added, so the dispatch cache can absorb it incrementally.
      if (changeLedger.size() >= CHANGE_LEDGER_LIMIT) {
        changeLedger.clear();
      }
      changeLedger.put(registeredAt, definition);
      republishView();
    }
    // User code runs OUTSIDE the lock. initialize(), the reload hooks and the lifecycle event can
    // reach plugin code that blocks on another thread waiting for this registry's monitor — inside
    // the lock that is a startup deadlock, and it also stretched the critical section during a bulk
    // plugin load. The definition is already visible (added to the CopyOnWriteArrayList above and
    // the generation bumped), so a reader sees it before its initialize() has run, which is the
    // intended order: interception is available, and a failed initialize only downgrades initOk.
    fireReloadHooks();
    boolean initOk = true;
    try {
      definition.getInterceptor().initialize();
    } catch (Throwable t) {
      initOk = false;
      log.warn("Interceptor {} initialize() failed: {}", definition.getName(), t.getMessage());
    }
    try {
      InterceptorEventPublisher.getInstance()
          .publish(
              LifecycleEvents.registry(
                  LifecycleEvents.PHASE_REGISTER, definition.getName(), initOk,
                  "targetClass=" + definition.getPointcut().getClassMatcher().getPattern()
                      + ";success=" + initOk));
    } catch (Throwable t) {
      log.debug("Lifecycle event publish failed: {}", t.getMessage());
    }
    log.info("Registered interceptor: {}", definition.getName());
    warnIfUnsupportedRuntimeCondition(definition);
  }

  /**
   * Name an {@code if()} condition the runtime evaluator cannot parse.
   *
   * <p>Before this, an unparseable condition answered {@code true} at dispatch, so a typo silently
   * widened the hook to every call of the selected methods — the opposite of what its author
   * wrote. The evaluator now answers {@code false}, and this line is what turns "the hook never
   * fires" into a named cause at registration instead of a mystery later. A pointcut reaches here
   * either from the builder (which already rejected the condition, so this is quiet) or from a
   * composite whose operand carries it (which is where the rejected form could still arrive).
   */
  private static void warnIfUnsupportedRuntimeCondition(InterceptorDefinition definition) {
    String condition = unsupportedIfCondition(definition);
    if (condition == null) {
      return;
    }
    log.warn(
        "Interceptor '{}' has an if() condition the runtime evaluator cannot parse ('{}'), so the"
            + " hook will never fire. Supported forms: args.length > N, args.length >= N,"
            + " args != null, args == null, args[i] != null, result != null, return != null,"
            + " exception != null.",
        definition.getName(), condition);
  }

  /**
   * The first {@code if()} condition in the definition's pointcut that the runtime evaluator cannot
   * parse, or null when every one is supported.
   *
   * <p>Package-visible so a test can assert on the detection without parsing logs.
   */
  static String unsupportedIfCondition(InterceptorDefinition definition) {
    if (definition == null || definition.getPointcut() == null) {
      return null;
    }
    return unsupportedConditionIn(definition.getPointcut().getExpression());
  }

  /** The first unparseable {@code if()} operand in the tree, or null when every one is supported. */
  private static String unsupportedConditionIn(PointcutExpression expression) {
    if (expression == null) {
      return null;
    }
    if (expression.getType() == PointcutExpression.Type.IF) {
      String condition = expression.getIfCondition();
      return PointcutExpression.isIfConditionSupported(condition) ? null : condition;
    }
    String fromLeft = unsupportedConditionIn(expression.getLeft());
    if (fromLeft != null) {
      return fromLeft;
    }
    return unsupportedConditionIn(expression.getRight());
  }

  /**
   * Dispatch order for definitions that share a priority: lower priority first, then definition
   * name. The name tiebreak matters because plugins register in parallel ({@code
   * loadPluginsParallel}), so two plugins at the same priority register in a nondeterministic
   * order; without a stable tiebreak their interceptors would run in a different order on each
   * start, which makes "before A then B" behaviour unreproducible. Listing order in
   * {@code CopyOnWriteArrayList} is kept by {@code List.sort} only when no comparator is given, so
   * an explicit name tiebreak is what makes the order deterministic across runs and JVMs.
   */
  static int compareForDispatch(InterceptorDefinition a, InterceptorDefinition b) {
    int cmp = Integer.compare(a.getPriority(), b.getPriority());
    if (cmp != 0) {
      return cmp;
    }
    return a.getName().compareTo(b.getName());
  }

  @Override
  public List<InterceptorDefinition> getInterceptorsForClass(String className) {
    ValidationUtils.requireNonEmpty(className, "className");
    return matchForClass(className, null);
  }

  /**
   * The definitions matching {@code className}, told what the class already is when the caller has
   * the loaded object.
   *
   * <p>{@code candidate} matters only for INTERFACE / SUPER_CLASS / ANNOTATION matchers, which the
   * registry decides at runtime. The {@link #getInterceptorsForClass(String)} entry passes
   * {@code null} and is meant for a class that is already loaded: it reflects the class up. A caller
   * inside the JVM's class-definition path (the transform listener) must use {@link
   * #matchForClassBeingDefined} instead — resolving the name there would define the class a second
   * time.
   */
  public List<InterceptorDefinition> matchForClass(String className, Class<?> candidate) {
    return matchForClass(className, candidate, true);
  }

  /**
   * The definitions matching a class the JVM is in the middle of defining.
   *
   * <p>Only name-decidable matchers contribute. An INTERFACE / SUPER_CLASS / ANNOTATION matcher is
   * deliberately left out: answering it would mean {@code Class.forName} on the class being
   * defined, which fails with "attempted duplicate class definition". Such a definition is selected
   * when the class is retransformed after it loads (the engine does that in its install pass), so it
   * fires on every later call, only not on the class's own first load.
   *
   * @param internalName the class's internal name
   * @return the definitions whose matcher can be decided from the name alone
   */
  public List<InterceptorDefinition> matchForClassBeingDefined(String internalName) {
    return matchForClass(internalName.replace('/', '.'), null, false);
  }

  /**
   * The definitions matching a class the JVM is in the middle of defining, decided from its class
   * file header instead of a loaded type.
   *
   * <p>{@link #matchForClassBeingDefined(String)} can only answer name-decidable matchers, because
   * resolving the class would start a second definition. But the class file itself already names
   * its superclass and interfaces, so an {@code INTERFACE} / {@code SUPER_CLASS} matcher can be
   * answered by walking that hierarchy over the class path — reading class files, never defining
   * them. This closes the gap where a class loaded after install (a servlet, a framework handler)
   * silently escaped a {@code bySuperClass}/{@code byInterface} pointcut until some later reload.
   *
   * <p>{@code ANNOTATION} still needs the loaded type (an annotation's presence is not in the
   * header) and stays on the retransform path.
   *
   * @param internalName the class's internal name
   * @param superName the internal name of its superclass, or null
   * @param interfaces the internal names of its direct interfaces, or null
   * @param loader the defining loader, or null for the bootstrap loader
   * @return the matching definitions, ordered like {@link #matchForClass}
   */
  public List<InterceptorDefinition> matchForClassBeingDefined(
      String internalName, String superName, String[] interfaces, ClassLoader loader) {
    if ((superName == null || superName.isEmpty())
        && (interfaces == null || interfaces.length == 0)) {
      return matchForClassBeingDefined(internalName);
    }
    java.util.List<InterceptorDefinition> result =
        new ArrayList<>(matchForClassBeingDefined(internalName));
    for (InterceptorDefinition def : looseDefinitions) {
      if (result.contains(def)) {
        continue;
      }
      ClassMatcher classMatcher = def.getPointcut().getClassMatcher();
      if (classMatcher.matches(internalName.replace('/', '.'))) {
        continue;
      }
      if (matchesHierarchy(classMatcher, internalName, superName, interfaces, loader)) {
        result.add(def);
      }
    }
    result.sort(DefaultInterceptorRegistry::compareForDispatch);
    return result;
  }

  /**
   * Whether a matcher's pattern appears in the hierarchy named by a class file header.
   *
   * <p>Walks superclass and interface names by reading {@code .class} resources from the defining
   * loader (and its parents). No class is defined, so this is safe while the JVM is defining the
   * class itself. A name that cannot be read stops that branch; the matcher then answers false.
   *
   * <p>Public wrapper: the sink-site selection has the header but not the defining loader, so it
   * asks with the context loader instead.
   *
   * @param matcher the matcher
   * @param superName the class's superclass internal name, or null
   * @param interfaces its direct interfaces, or null
   * @return true when the pattern is an ancestor or a direct interface
   */
  public static boolean matchesHierarchyNames(
      ClassMatcher matcher, String superName, String[] interfaces) {
    return matchesHierarchy(
        matcher, null, superName, interfaces, Thread.currentThread().getContextClassLoader());
  }

  private static boolean matchesHierarchy(
      ClassMatcher matcher, String internalName, String superName, String[] interfaces,
      ClassLoader loader) {
    String target = matcher.getPattern().replace('.', '/');
    boolean wantInterface = matcher.getMatchType() == ClassMatcher.MatchType.INTERFACE;
    boolean wantSuperclass = matcher.getMatchType() == ClassMatcher.MatchType.SUPER_CLASS;
    if (!wantInterface && !wantSuperclass) {
      return false;
    }
    java.util.ArrayDeque<String> pending = new java.util.ArrayDeque<>();
    if (superName != null && !superName.isEmpty()) {
      pending.add(superName);
    }
    if (interfaces != null) {
      for (String itf : interfaces) {
        if (itf != null && !itf.isEmpty()) {
          pending.add(itf);
        }
      }
    }
    java.util.Set<String> visited = new java.util.HashSet<>();
    while (!pending.isEmpty()) {
      String current = pending.poll();
      if (!visited.add(current)) {
        continue;
      }
      if (current.equals(target)) {
        // A superclass name is the class itself only through inheritance; the direct superclass
        // counts, so no "not equal to self" check is needed here — the candidate is a different
        // name than any pending entry on the definition path.
        return true;
      }
      String[] header = readHeader(current, loader);
      if (header == null) {
        continue;
      }
      String parent = header[0];
      if (parent != null && !parent.isEmpty()) {
        pending.add(parent);
      }
      for (int i = 1; i < header.length; i++) {
        if (header[i] != null && !header[i].isEmpty()) {
          pending.add(header[i]);
        }
      }
    }
    return false;
  }

  /**
   * Reads {@code superName, interfaces...} from a class file resource, or returns null.
   *
   * <p>Only the class header is read; the class is never defined. This is what lets the definition
   * path answer a superclass/interface matcher without touching the class being defined.
   */
  private static String[] readHeader(String internalName, ClassLoader loader) {
    String resource = internalName + ".class";
    java.io.InputStream in = null;
    try {
      ClassLoader[] candidates = {loader, Thread.currentThread().getContextClassLoader()};
      for (ClassLoader candidate : candidates) {
        if (candidate == null) {
          continue;
        }
        in = candidate.getResourceAsStream(resource);
        if (in != null) {
          break;
        }
      }
      if (in == null) {
        in = ClassLoader.getSystemResourceAsStream(resource);
      }
      if (in == null) {
        return null;
      }
      org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(in);
      String superName = reader.getSuperName();
      String[] interfaces = reader.getInterfaces();
      String[] header = new String[1 + (interfaces == null ? 0 : interfaces.length)];
      header[0] = superName;
      if (interfaces != null) {
        System.arraycopy(interfaces, 0, header, 1, interfaces.length);
      }
      return header;
    } catch (Throwable unreadable) {
      return null;
    } finally {
      if (in != null) {
        try {
          in.close();
        } catch (java.io.IOException ignored) {
          // best effort
        }
      }
    }
  }

  /**
   * The shared body of the two class lookups.
   *
   * @param className the class name
   * @param candidate the loaded class, or null
   * @param reflectWhenUnloaded whether a name-only lookup may reflect the class up (true for an
   *     already-loaded class, false while the JVM is defining it)
   */
  private List<InterceptorDefinition> matchForClass(
      String className, Class<?> candidate, boolean reflectWhenUnloaded) {
    ValidationUtils.requireNonEmpty(className, "className");
    if (indexDirty || precedenceDirty) {
      rebuildIndex();
    }
    List<InterceptorDefinition> result =
        new ArrayList<>(classIndex.getOrDefault(className, Collections.emptyList()));

    // Only matchers that cannot be indexed by class name are examined here. An EXACT_NAME
    // definition was already resolved through classIndex above and is absent from this list.
    for (InterceptorDefinition def : looseDefinitions) {
      ClassMatcher classMatcher = def.getPointcut().getClassMatcher();
      if (classMatcher.matches(className)) {
        if (!result.contains(def)) {
          result.add(def);
        }
        continue;
      }
      // INTERFACE/SUPER_CLASS/ANNOTATION matchers cannot be decided by
      // ClassMatcher.matches(String). With the loaded Class in hand they are answered reflectively;
      // with only a name, only a caller that knows the class is loaded (reflectWhenUnloaded) may
      // reflect it up. While the JVM is defining the class it must not be resolved by name.
      boolean matched =
          candidate != null
              ? matchesLoadedClass(classMatcher, candidate)
              : (reflectWhenUnloaded && matchesByReflection(classMatcher, className));
      if (matched && !result.contains(def)) {
        result.add(def);
      }
    }

    // Sort by priority first, then apply @DeclarePrecedence ordering. Both comparators fall back to
    // the definition name so equal rank is deterministic (see compareForDispatch).
    result.sort(DefaultInterceptorRegistry::compareForDispatch);
    if (!precedenceMap.isEmpty()) {
      result.sort((a, b) -> {
        Integer pA = precedenceMap.get(a.getAspectClassName());
        Integer pB = precedenceMap.get(b.getAspectClassName());
        int cmp = Integer.compare(pA != null ? pA : Integer.MAX_VALUE, pB != null ? pB : Integer.MAX_VALUE);
        if (cmp != 0) {
          return cmp;
        }
        return compareForDispatch(a, b);
      });
    }
    return result;
  }

  @Override
  public List<InterceptorDefinition> getAllDefinitions() {
    // A CopyOnWriteArrayList copies its whole backing array on every structure-changing write, and
    // an unmodifiable wrapper still makes every reader walk that array. Publishing an immutable
    // snapshot (rebuilt only when the list actually changed) keeps a 10,000-definition read cheap
    // and allocation-free for the common read-only case.
    // A live, unmodifiable view: callers expect a later registration to show up here, and the
    // registry's own index/reload code iterates it while writers run. CopyOnWriteArrayList gives
    // exactly that for readers at O(1) per read, and it is only written when the definition list
    // structure changes — not on every read.
    return publishedView;
  }

  /**
   * The published read view: a live, unmodifiable view over {@link #definitions}.
   *
   * <p>A live view keeps the contract callers and tests already rely on (a later registration shows
   * up in a list obtained earlier), while being read-mostly. It is backed by a
   * CopyOnWriteArrayList that is only rewritten when the definition structure changes, so the
   * expensive array copy happens on writes (which are already serialized under the monitor), never
   * on reads — the opposite of the previous arrangement, which copied on every read.
   */
  private final CopyOnWriteArrayList<InterceptorDefinition> published =
      new CopyOnWriteArrayList<>();

  private final java.util.List<InterceptorDefinition> publishedView =
      Collections.unmodifiableList(published);

  /** Re-publish {@link #definitions} into the read view. Call while holding the writer monitor. */
  private void republishView() {
    published.clear();
    published.addAll(definitions);
  }

  @Override
  public boolean unregister(String name) {
    ValidationUtils.requireNonEmpty(name, "name");
    // Find the definition before removal so we can call destroy(); lookup by name, not by scan.
    InterceptorDefinition toRemove = definitionsByName.remove(name);
    boolean removed;
    synchronized (this) {
      removed = toRemove != null && definitions.remove(toRemove);
      if (removed) {
        republishView();
      }
    }
    if (removed) {
      indexDirty = true;
      precedenceDirty = true;
      bumpGeneration();
      fireReloadHooks();
      log.info("Unregistered interceptor: {}", name);
      boolean destroyOk = true;
      if (toRemove != null) {
        try {
          toRemove.getInterceptor().destroy();
        } catch (Throwable t) {
          destroyOk = false;
          log.warn("Interceptor {} destroy() failed: {}", name, t.getMessage());
        }
      }
      try {
        InterceptorEventPublisher.getInstance()
            .publish(LifecycleEvents.registry(LifecycleEvents.PHASE_UNREGISTER, name, destroyOk, null));
      } catch (Throwable t) {
        log.debug("Lifecycle event publish failed: {}", t.getMessage());
      }
    }
    return removed;
  }

  /**
   * Remove every registered definition and reset the registry to its empty state. Part of the
   * unweave/uninstall path: wiped before the transformer is reset so the advice inlined into
   * still-woven classes finds nothing while the JVM restores their original bytecode.
   */
  @Override
  public void clear() {
    List<InterceptorDefinition> clearedDefinitions;
    synchronized (this) {
      clearedDefinitions = new ArrayList<>(definitions);
      definitions.clear();
      definitionsByName.clear();
      republishView();
      classIndex = new ConcurrentHashMap<>();
      indexDirty = true;
      bumpGeneration();
    }
    // Out of the lock, same reason as register(): the hooks are plugin code that may block.
    fireReloadHooks();
    precedenceMap.clear();
    precedenceUnresolvable.clear();
    aspectPrecedence.clear();
    precedenceDirty = true;
    for (InterceptorDefinition def : clearedDefinitions) {
      boolean destroyOk = true;
      try {
        def.getInterceptor().destroy();
      } catch (Throwable t) {
        destroyOk = false;
        log.warn("Interceptor {} destroy() failed during clear(): {}", def.getName(), t.getMessage());
      }
      try {
        InterceptorEventPublisher.getInstance()
            .publish(
                LifecycleEvents.registry(LifecycleEvents.PHASE_CLEAR, def.getName(), destroyOk, null));
      } catch (Throwable t) {
        log.debug("Lifecycle event publish failed: {}", t.getMessage());
      }
    }
  }

  /**
   * Reflective runtime check for match types that {@link ClassMatcher#matches(String)} cannot
   * decide (INTERFACE, SUPER_CLASS, ANNOTATION). Used by {@link #getInterceptorsForClass(String)}
   * so that dynamic-attach retransformation can select already-loaded implementors/subtypes/annotated classes.
   *
   * <p>Loads the candidate class via {@code Class.forName} (no initialization). Since this is only
   * consulted for classes reported by {@code Instrumentation.getAllLoadedClasses()} during
   * retransformation, the class is already loaded and this is a no-op lookup.
   *
   * <p>Public so {@code InterceptorHolder}'s snapshot cache can reuse the reflective runtime check
   * for INTERFACE/SUPER_CLASS/ANNOTATION matchers without duplicating logic.
   *
   * @param classMatcher the matcher with a non-name match type
   * @param className the fully-qualified class name to test
   * @return true if the loaded class satisfies the matcher, false otherwise (including when the
   *     class cannot be loaded)
   */
  public boolean matchesByReflection(ClassMatcher classMatcher, String className) {
    Class<?> candidate;
    try {
      candidate = Class.forName(className, false, Thread.currentThread().getContextClassLoader());
    } catch (Throwable t) {
      // ClassNotFoundException, NoClassDefFoundError, SecurityException, etc.
      // — common for synthetic/hidden JVM-internal classes encountered during
      // retransformation scanning; treat as non-matching.
      return false;
    }
    return matchesLoadedClass(classMatcher, candidate);
  }

  /**
   * The reflective half of {@link #matchesByReflection}, for a candidate that is already loaded.
   *
   * <p>The transform listeners call this from {@code onTransformation} to record a class's matching
   * set. That listener runs <em>while the JVM is defining</em> the class, so a {@code Class.forName}
   * on the candidate's own name there starts a second, recursive definition and the JVM fails with
   * "attempted duplicate class definition". The caller looks the class up in the loaded set (which
   * defines nothing) and passes the object it already has. The matcher's <em>pattern</em> is a
   * different type — the interface, superclass or annotation — so loading it by name is safe.
   */
  public boolean matchesLoadedClass(ClassMatcher classMatcher, Class<?> candidate) {
    if (candidate == null) {
      return false;
    }
    try {
      switch (classMatcher.getMatchType()) {
        case INTERFACE:
          {
            Class<?> iface = resolvePatternType(classMatcher.getPattern(), candidate);
            return iface != null && iface.isInterface() && iface.isAssignableFrom(candidate);
          }
        case SUPER_CLASS:
          {
            Class<?> sup = resolvePatternType(classMatcher.getPattern(), candidate);
            return sup != null && sup.isAssignableFrom(candidate) && !sup.equals(candidate);
          }
        case ANNOTATION:
          // Annotation presence requires resolving the annotation type and reflecting
          // over the candidate; keep this path cheap by checking only direct/inheritable
          // annotations via the JVM-cached annotation array.
          Class<?> annoType = resolvePatternType(classMatcher.getPattern(), candidate);
          if (annoType == null) {
            return false;
          }
          if (!annoType.isAnnotation()) {
            return false;
          }
          @SuppressWarnings("unchecked")
          Class<? extends java.lang.annotation.Annotation> annoClass =
              (Class<? extends java.lang.annotation.Annotation>) annoType;
          return candidate.isAnnotationPresent(annoClass);
        default:
          return false;
      }
    } catch (Throwable t) {
      return false;
    }
  }

  /**
   * Resolves a matcher's pattern type (a superclass, an interface or an annotation) from the
   * candidate's own class loader.
   *
   * <p>The loader is the candidate's, not the thread context loader. A class an isolated plugin
   * loader defines — the normal case for a product's own jar, and the only case for a class a
   * library generated at run time and defined from an array — sees its superclass and annotations
   * <em>only</em> through that loader. Resolving from the thread context loader answers null for a
   * type the candidate can see perfectly well, and a woven method whose class matcher was decided
   * from the class file header (a {@code subclassOf}/{@code implementing}/{@code @within} pointcut)
   * then carries the weave and never dispatches: the class loads, the hook is present, and no
   * interceptor runs.
   *
   * <p>The context and system loaders stay as fallbacks: a matcher pattern may legitimately name a
   * shared type (a container's servlet interface) that the candidate's loader delegates upward for.
   *
   * @param typeName the pattern type's binary name
   * @param candidate the loaded class the matcher is deciding on
   * @return the resolved type, or null when no loader can see it
   */
  static Class<?> resolvePatternType(String typeName, Class<?> candidate) {
    ClassLoader own = candidate == null ? null : candidate.getClassLoader();
    if (own != null) {
      try {
        return Class.forName(typeName, false, own);
      } catch (Throwable notInCandidatesLoader) {
        // fall through to the context loader, then the default one
      }
    }
    ClassLoader context = Thread.currentThread().getContextClassLoader();
    if (context != null && context != own) {
      try {
        return Class.forName(typeName, false, context);
      } catch (Throwable notInContextLoader) {
        // fall through to the default loader
      }
    }
    try {
      return Class.forName(typeName, false, ClassLoader.getSystemClassLoader());
    } catch (Throwable nowhere) {
      return null;
    }
  }

  private synchronized void rebuildIndex() {
    if (!indexDirty && !precedenceDirty) {
      return;
    }
    // Precedence first: the index lists below are sorted with it.
    refreshPrecedence();
    if (!indexDirty) {
      return;
    }
    Map<String, List<InterceptorDefinition>> newIndex = new ConcurrentHashMap<>();
    for (InterceptorDefinition def : getAllDefinitions()) {
      String pattern = def.getPointcut().getClassMatcher().getPattern();
      newIndex.computeIfAbsent(pattern, k -> new CopyOnWriteArrayList<>()).add(def);
    }
    // Sort each list by priority first, then apply @DeclarePrecedence ordering
    for (List<InterceptorDefinition> list : newIndex.values()) {
      list.sort(DefaultInterceptorRegistry::compareForDispatch);
      if (!precedenceMap.isEmpty()) {
        list.sort((a, b) -> {
          Integer pA = precedenceMap.get(a.getAspectClassName());
          Integer pB = precedenceMap.get(b.getAspectClassName());
          int cmp = Integer.compare(pA != null ? pA : Integer.MAX_VALUE, pB != null ? pB : Integer.MAX_VALUE);
          if (cmp != 0) {
            return cmp;
          }
          return compareForDispatch(a, b);
        });
      }
    }
    // The scan list holds only matchers that cannot be indexed by class name. On a registry with
    // many exact-name pointcuts this turns the per-lookup walk from O(all definitions) into
    // O(loose definitions), which is what keeps scale flat.
    List<InterceptorDefinition> loose = new ArrayList<>();
    for (InterceptorDefinition def : getAllDefinitions()) {
      if (def.getPointcut().getClassMatcher().getMatchType() != ClassMatcher.MatchType.EXACT_NAME) {
        loose.add(def);
      }
    }
    classIndex = newIndex; // atomic swap
    looseDefinitions = loose;
    indexDirty = false;
  }

  /**
   * Register many definitions as one change.
   *
   * <p>Registering N definitions one at a time pays the per-registration post-work N times: the
   * reload hooks (which invalidate the dispatch cache), the lifecycle event, and a log line each.
   * That is what makes a bulk load of ten thousand pointcuts slow, and it is not the matching work
   * itself. This path does the bookkeeping once and reports one summary line, which is what a
   * plugin loading a large rule set should use.
   *
   * <p>Each interceptor's {@code initialize()} still runs individually — that is the plugin's own
   * code and may legitimately differ per definition — but the registry-side notifications are
   * coalesced.
   *
   * @param batch the definitions to add; same-name definitions replace earlier ones
   */
  public void registerAll(java.util.Collection<InterceptorDefinition> batch) {
    ValidationUtils.requireNonNull(batch, "batch");
    if (batch.isEmpty()) {
      return;
    }
    java.util.List<InterceptorDefinition> added = new java.util.ArrayList<>(batch.size());
    synchronized (this) {
      for (InterceptorDefinition definition : batch) {
        InterceptorDefinition replaced = definitionsByName.put(definition.getName(), definition);
        if (replaced != null) {
          definitions.remove(replaced);
        }
        definitions.add(definition);
        added.add(definition);
      }
      indexDirty = true;
      precedenceDirty = true;
      long firstGeneration = generation.get() + 1;
      generation.addAndGet(batch.size());
      InterceptorHolder.noteRegistryChanged();
      if (changeLedger.size() + batch.size() >= CHANGE_LEDGER_LIMIT) {
        changeLedger.clear();
      }
      long registeredAt = firstGeneration;
      for (InterceptorDefinition definition : batch) {
        changeLedger.put(registeredAt++, definition);
      }
      republishView();
    }
    // One invalidation for the whole batch, not one per definition.
    fireReloadHooks();
    int initialized = 0;
    for (InterceptorDefinition definition : added) {
      try {
        definition.getInterceptor().initialize();
        initialized++;
      } catch (Throwable t) {
        log.warn("Interceptor {} initialize() failed: {}", definition.getName(), t.getMessage());
      }
    }
    try {
      InterceptorEventPublisher.getInstance()
          .publish(
              LifecycleEvents.registry(
                  LifecycleEvents.PHASE_REGISTER, "batch:" + added.size(), true,
                  "registered=" + added.size() + ";initialized=" + initialized));
    } catch (Throwable t) {
      log.debug("Lifecycle event publish failed: {}", t.getMessage());
    }
    log.info("Registered {} interceptors in one batch", added.size());
  }

  private void bumpGeneration() {
    generation.incrementAndGet();
    // The hot path caches its dispatch view against this serial; a structural change must
    // invalidate it or a warm method would keep dispatching to a hook set that no longer exists.
    InterceptorHolder.noteRegistryChanged();
  }
}
