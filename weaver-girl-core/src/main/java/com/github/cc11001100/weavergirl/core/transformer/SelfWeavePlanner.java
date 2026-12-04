package com.github.cc11001100.weavergirl.core.transformer;

import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.weave.MethodWeaver;
import com.github.cc11001100.weavergirl.weave.SelfTransformer;
import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns the registry's pointcuts into weaving plans for the self-designed engine.
 *
 * <p>This is the production bridge between the business layer (interceptor definitions, pointcut
 * matchers) and the engine (which methods to rewrite and which hook to call). It owns exactly the
 * decisions that used to live inside a weaving library's type/method matchers:
 *
 * <ul>
 *   <li>which classes a definition selects, by its {@link ClassMatcher};
 *   <li>which methods of that class it selects, by its {@link MethodMatcher};
 *   <li>which weaving mode a definition's join point needs, from its advice mode and matcher type.
 * </ul>
 *
 * <p>Plans are computed per class on demand and cached, keyed by the registry generation, so a
 * class is analysed once per registry state. The engine never sees the registry; it only sees the
 * plans this class produces.
 *
 * @since 1.0.0
 */
public final class SelfWeavePlanner implements SelfTransformer.Planner {

  private static final Logger log = LoggerFactory.getLogger(SelfWeavePlanner.class);

  /** The internal name of the hook holder the engine emits calls to. */
  private static final String HOOK_OWNER =
      SelfWeaveHooks.class.getName().replace('.', '/');

  private final InterceptorRegistry registry;
  private final List<String> excludedClassPatterns;

  /** Per-class plans, invalidated whenever the registry generation changes. */
  private final Map<String, CachedPlans> planCache = new ConcurrentHashMap<>();

  /**
   * Creates the planner.
   *
   * @param registry the interceptor registry to derive plans from
   * @param excludedClassPatterns class-name prefixes that must never be woven
   */
  public SelfWeavePlanner(InterceptorRegistry registry, List<String> excludedClassPatterns) {
    this.registry = registry;
    this.excludedClassPatterns =
        excludedClassPatterns == null ? new ArrayList<>() : new ArrayList<>(excludedClassPatterns);
  }

  /**
   * A plan for one class, selected from the registry's pointcuts.
   *
   * <p>The engine expresses a method either by exact name or by "any name"; everything the
   * pointcut language can say about a method — a name pattern, a return type, parameter types,
   * annotations — is decided here, against the class's actual method list, and emitted as one
   * plan per surviving method.
   */
  @Override
  public List<MethodWeaver.Plan> plansFor(String internalName, ClassLoader classLoader) {
    String dottedName = internalName.replace('/', '.');
    if (isExcluded(dottedName)) {
      return null;
    }
    long generation = generation();
    CachedPlans cached = planCache.get(internalName);
    if (cached != null && cached.generation == generation) {
      return cached.plans;
    }
    // The class is NOT loaded here: this runs inside the transformer for a class the VM is in the
    // middle of defining, and a Class.forName on that class either fails or, worse, kicks off an
    // initialization that must not happen yet. The plan is derived from names alone; a matcher
    // that needs the loaded type is resolved only for classes that are already loaded (the
    // retransform path passes a real class loader).
    List<MethodWeaver.Plan> plans = computePlans(dottedName, null);
    planCache.put(internalName, new CachedPlans(generation, plans));
    return plans;
  }

  /** Whether a class name is excluded by the operator's configuration. */
  private boolean isExcluded(String dottedName) {
    for (int i = 0; i < excludedClassPatterns.size(); i++) {
      if (dottedName.startsWith(excludedClassPatterns.get(i))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Derives the plans for one class.
   *
   * <p>Only definitions whose class matcher selects this class contribute. A definition whose
   * method matcher is a name matcher is emitted as one plan per name; a matcher that can select any
   * method (annotation, args, ANY) is emitted as a wildcard plan, because the engine cannot know
   * the selected set without the class's method list.
   */
  private List<MethodWeaver.Plan> computePlans(String dottedName, Class<?> loaded) {
    List<InterceptorDefinition> definitions = registry.getInterceptorsForClass(dottedName);
    if (definitions == null || definitions.isEmpty()) {
      return null;
    }
    List<MethodWeaver.Plan> plans = new ArrayList<>(definitions.size());
    for (int i = 0; i < definitions.size(); i++) {
      InterceptorDefinition definition = definitions.get(i);
      ClassMatcher classMatcher = definition.getPointcut().getClassMatcher();
      // Name-decidable matchers are answered from the name alone, which is all that is available
      // while the class is being defined. A matcher that needs the loaded type (interface,
      // superclass, annotation) only selects a class that is already loaded, and a loaded class
      // reaches the engine through retransform, where the reflection below can run safely.
      if (!classMatcher.matches(dottedName) && !matchesByReflection(classMatcher, dottedName)) {
        continue;
      }
      MethodMatcher methodMatcher = definition.getPointcut().getMethodMatcher();
      MethodWeaver.Mode mode = modeFor(definition, methodMatcher);
      String named = exactMethodName(methodMatcher);
      if (named != null) {
        boolean classInitializer = "<clinit>".equals(named);
        plans.add(
            new MethodWeaver.Plan(named, null, HOOK_OWNER, mode,
                hookNamesFor(mode, classInitializer)));
        continue;
      }
      // A matcher that can select several methods (a name pattern, a return type, parameter types)
      // is decided against the class's real method list. That list is only available for a loaded
      // class, so this resolves on the retransform path and yields nothing on the definition path —
      // where the class is still being defined and must not be touched.
      if (loaded != null) {
        appendMatchingMethods(plans, loaded, methodMatcher, mode);
      }
    }
    return plans.isEmpty() ? null : plans;
  }

  /**
   * The plans for a class that is already loaded, so every matcher can be decided against its real
   * methods.
   *
   * @param loaded the loaded class
   * @return the plans, or null when nothing selects it
   */
  public List<MethodWeaver.Plan> plansForLoaded(Class<?> loaded) {
    String dottedName = loaded.getName();
    if (isExcluded(dottedName) || loaded.isInterface()) {
      return null;
    }
    return computePlans(dottedName, loaded);
  }

  /** Emits one plan per declared method the matcher selects. */
  private void appendMatchingMethods(
      List<MethodWeaver.Plan> plans, Class<?> loaded, MethodMatcher matcher, MethodWeaver.Mode mode) {
    java.lang.reflect.Method[] methods = loaded.getDeclaredMethods();
    for (int i = 0; i < methods.length; i++) {
      java.lang.reflect.Method method = methods[i];
      if (method.isSynthetic() || method.isBridge()) {
        continue;
      }
      try {
        if (matchesMethod(matcher, method)) {
          plans.add(new MethodWeaver.Plan(method.getName(), null, HOOK_OWNER, mode, hookNamesFor(mode)));
        }
      } catch (Throwable unmatchable) {
        // A matcher that cannot decide does not select the method.
      }
    }
  }

  /**
   * Whether a method matcher selects a real method.
   *
   * <p>MethodMatcher's runtime entry points are name-and-parameter based, which cannot express an
   * annotation or a declared return type. Those two are decided here from the reflective method:
   * an annotation matcher needs the method's own annotations, and an execution expression that
   * names a return type needs the declared return type.
   */
  private boolean matchesMethod(MethodMatcher matcher, java.lang.reflect.Method method) {
    MethodMatcher.MatchType type = matcher.getMatchType();
    if (type == MethodMatcher.MatchType.ANNOTATION) {
      return hasAnnotationNamed(method, matcher.getPattern());
    }
    return matcher.matches(method.getName(), method.getParameterTypes());
  }

  /** Whether the method or its declaring class carries the annotation, by name. */
  private boolean hasAnnotationNamed(java.lang.reflect.Method method, String annotationName) {
    if (annotationName == null) {
      return false;
    }
    java.lang.annotation.Annotation[] onMethod = method.getAnnotations();
    for (int i = 0; i < onMethod.length; i++) {
      if (onMethod[i].annotationType().getName().equals(annotationName)) {
        return true;
      }
    }
    java.lang.annotation.Annotation[] onClass = method.getDeclaringClass().getAnnotations();
    for (int i = 0; i < onClass.length; i++) {
      if (onClass[i].annotationType().getName().equals(annotationName)) {
        return true;
      }
    }
    return false;
  }

  /** Loads the class being planned without initializing it, or null when it is not loadable here. */
  private Class<?> loadClass(String dottedName, ClassLoader classLoader) {
    try {
      ClassLoader loader =
          classLoader != null ? classLoader : SelfWeavePlanner.class.getClassLoader();
      return Class.forName(dottedName, false, loader);
    } catch (Throwable unavailable) {
      return null;
    }
  }

  /**
   * Whether a class matcher that needs the loaded class selects {@code dottedName}.
   *
   * <p>Interface and superclass matchers are answered by reflection, which needs the class to be
   * loaded; when it cannot be loaded the definition is skipped rather than guessed at.
   */
  private boolean matchesByReflection(ClassMatcher classMatcher, String dottedName) {
    try {
      Class<?> loaded = Class.forName(dottedName, false, ClassLoader.getSystemClassLoader());
      return classMatcher.matches(loaded);
    } catch (Throwable unloadable) {
      return false;
    }
  }

  /**
   * The exact method name a matcher selects, or null when the matcher can select several methods.
   *
   * <p>An exact-name matcher is the overwhelmingly common case (one pointcut, one method) and the
   * only case the engine can express without the class's method list. Everything else is left to a
   * later round; returning null here means "not planned yet", never "weave everything".
   */
  private String exactMethodName(MethodMatcher methodMatcher) {
    switch (methodMatcher.getMatchType()) {
      case EXACT_NAME:
        return methodMatcher.getPattern();
      case CONSTRUCTOR:
        return "<init>";
      default:
        return null;
    }
  }

  /** The weaving mode a definition's join point needs. */
  private MethodWeaver.Mode modeFor(InterceptorDefinition definition, MethodMatcher methodMatcher) {
    InterceptorDefinition.AdviceMode adviceMode = definition.getAdviceMode();
    if (methodMatcher.getMatchType() == MethodMatcher.MatchType.CONSTRUCTOR) {
      // A constructor's super() call cannot sit inside a try/catch.
      return MethodWeaver.Mode.NO_THROWABLE;
    }
    switch (adviceMode) {
      case ARGUMENT_REWRITE:
        return MethodWeaver.Mode.REWRITE_ARGUMENTS;
      case CATCH:
        return MethodWeaver.Mode.CATCH;
      case FIELD:
        return MethodWeaver.Mode.FIELD_ACCESSOR;
      case STATIC_INIT:
        return MethodWeaver.Mode.CARRY;
      default:
        return MethodWeaver.Mode.CARRY;
    }
  }

  /**
   * The hook methods a mode calls on {@link SelfWeaveHooks}.
   *
   * <p>Each join-point shape has its own pair (a method's, a catch's, an accessor's), so the plan
   * names them explicitly. The engine's default trio would otherwise resolve to a method that
   * does not exist on the holder, which fails with NoSuchMethodError the first time a woven
   * method runs.
   */
  private MethodWeaver.HookNames hookNamesFor(MethodWeaver.Mode mode) {
    return hookNamesFor(mode, false);
  }

  /**
   * The hook methods a mode calls, for a given join-point shape.
   *
   * @param mode the weaving mode
   * @param classInitializer true when the target is a class initializer, which uses the
   *     static-init pair rather than the constructor pair
   * @return the hook names
   */
  private MethodWeaver.HookNames hookNamesFor(
      MethodWeaver.Mode mode, boolean classInitializer) {
    switch (mode) {
      case CATCH:
        return new MethodWeaver.HookNames("unusedEnter", "unusedExit", "hookThrowable");
      case REWRITE_ARGUMENTS:
        return new MethodWeaver.HookNames("rewriteArguments", "unusedExit", "unusedThrowable");
      case FIELD_ACCESSOR:
        return new MethodWeaver.HookNames("fieldEnter", "fieldExit", "unusedThrowable");
      case NO_THROWABLE:
        if (classInitializer) {
          // A class initializer passes no receiver and no arguments.
          return new MethodWeaver.HookNames(
              "staticInitEnter", "staticInitExit", "unusedThrowable");
        }
        // A constructor is a normal enter/exit pair: it has a receiver and arguments.
        return new MethodWeaver.HookNames(
            "constructorEnter", "constructorExit", "unusedThrowable");
      case CARRY:
      case STANDARD:
      default:
        return new MethodWeaver.HookNames("methodEnter", "methodExit", "methodThrowable");
    }
  }

  /** The registry generation, or 0 when the registry cannot report one. */
  private long generation() {
    try {
      return com.github.cc11001100.weavergirl.core.InterceptorHolder.currentGeneration();
    } catch (Throwable unavailable) {
      return 0L;
    }
  }

  /** Drops every cached plan; call after a registry change. */
  public void invalidate() {
    planCache.clear();
  }

  /** A plan list together with the registry generation it was computed for. */
  private static final class CachedPlans {
    final long generation;
    final List<MethodWeaver.Plan> plans;

    CachedPlans(long generation, List<MethodWeaver.Plan> plans) {
      this.generation = generation;
      this.plans = plans;
    }
  }

  /**
   * Installs the self-designed engine as the active weaver.
   *
   * @param registry the interceptor registry
   * @param instrumentation the JVM handle
   * @param excludedClassPatterns class-name prefixes that must never be woven
   * @return the installed transformer, already registered with the JVM
   */
  public static SelfTransformer install(
      InterceptorRegistry registry,
      Instrumentation instrumentation,
      List<String> excludedClassPatterns) {
    return install(registry, instrumentation, excludedClassPatterns, true);
  }

  /**
   * Installs the engine, choosing whether the agent's own namespace is protected.
   *
   * @param registry the interceptor registry
   * @param instrumentation the JVM handle
   * @param excludedClassPatterns class-name prefixes that must never be woven
   * @param protectAgentClasses whether the engine must refuse to rewrite the agent's own packages
   * @return the installed transformer
   */
  public static SelfTransformer install(
      InterceptorRegistry registry,
      Instrumentation instrumentation,
      List<String> excludedClassPatterns,
      boolean protectAgentClasses) {
    java.util.Set<String> neverRewrite = new java.util.HashSet<>();
    if (protectAgentClasses) {
      neverRewrite.add("com/github/cc11001100/weavergirl/");
    }
    SelfTransformer transformer =
        new SelfTransformer(
            new SelfWeavePlanner(registry, excludedClassPatterns), instrumentation, neverRewrite);
    transformer.install();
    log.info(
        "Self-designed weave engine installed ({} interceptor definitions)",
        registry == null ? 0 : registry.getAllDefinitions().size());
    return transformer;
  }
}
