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

  /**
   * Plans for a class being defined, using its class file header for matchers that need a type.
   *
   * <p>{@link #plansFor} answers only name-decidable matchers because the class is mid-definition.
   * The header names the superclass and interfaces, so a {@code bySuperClass}/{@code byInterface}
   * pointcut can be answered without loading anything — which is what makes a servlet loaded after
   * install (the normal case: the container defines its servlets after the agent starts) get woven
   * on its first load instead of waiting for a later retransform that may never come.
   */
  @Override
  public List<MethodWeaver.Plan> plansForBeingDefined(
      String internalName, ClassLoader classLoader, String superName, String[] interfaces) {
    String dottedName = internalName.replace('/', '.');
    if (isExcluded(dottedName)) {
      return null;
    }
    long generation = generation();
    CachedPlans cached = planCache.get(internalName);
    if (cached != null && cached.generation == generation) {
      return cached.plans;
    }
    List<MethodWeaver.Plan> plans =
        computePlansFromHeader(dottedName, superName, interfaces, classLoader);
    planCache.put(internalName, new CachedPlans(generation, plans));
    return plans;
  }

  /**
   * Derives plans from a class file header, then the plan emission shared with the name-only path.
   *
   * <p>The registry is asked for the header-matchable definitions; the rest of the selection
   * (method matcher, mode, hooks) is identical to {@link #computePlans}'s tail, so the two paths
   * cannot drift.
   */
  private List<MethodWeaver.Plan> computePlansFromHeader(
      String dottedName, String superName, String[] interfaces, ClassLoader loader) {
    List<InterceptorDefinition> definitions;
    if (registry
        instanceof com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry) {
      definitions =
          ((com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry) registry)
              .matchForClassBeingDefined(
                  dottedName.replace('.', '/'), superName, interfaces, loader);
    } else {
      definitions = registry.getInterceptorsForClass(dottedName);
    }
    return emitPlans(dottedName, null, definitions, true);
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
    List<InterceptorDefinition> definitions;
    if (registry
        instanceof com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry) {
      com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry concrete =
          (com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry) registry;
      definitions =
          loaded != null
              // The class is loaded: a matcher that needs its type can be decided reflectively.
              ? concrete.matchForClass(dottedName, loaded)
              // The JVM is defining the class: only name-decidable matchers may contribute.
              // Resolving the class by name here starts a second definition ("attempted duplicate
              // class definition"); the interface/superclass/annotation matchers are picked up by
              // the install-time retransform pass instead.
              : concrete.matchForClassBeingDefined(dottedName);
    } else {
      definitions = registry.getInterceptorsForClass(dottedName);
    }
    return emitPlans(dottedName, loaded, definitions);
  }

  /**
   * The plan-emission tail shared by every selection path ({@link #computePlans},
   * {@link #computePlansFromHeader}): it decides the method matcher, the mode and the hooks, and
   * keeps both paths from drifting apart.
   */
  private List<MethodWeaver.Plan> emitPlans(
      String dottedName, Class<?> loaded, List<InterceptorDefinition> definitions) {
    return emitPlans(dottedName, loaded, definitions, false);
  }

  private List<MethodWeaver.Plan> emitPlans(
      String dottedName,
      Class<?> loaded,
      List<InterceptorDefinition> definitions,
      boolean fromHeader) {
    if (definitions == null || definitions.isEmpty()) {
      return null;
    }
    List<MethodWeaver.Plan> plans = new ArrayList<>(definitions.size());
    for (int i = 0; i < definitions.size(); i++) {
      InterceptorDefinition definition = definitions.get(i);
      ClassMatcher classMatcher = definition.getPointcut().getClassMatcher();
      // Name-decidable matchers are answered from the name alone, which is all that is available
      // while the class is being defined. A matcher that needs the loaded type (interface,
      // superclass, annotation) is never answered by loading that type here: on the definition
      // path the class is mid-definition and a Class.forName on it fails with "duplicate class
      // definition". Such a definition is selected when the class is retransformed after it loads;
      // the loaded branch below covers that path.
      if (!classMatcher.matches(dottedName)) {
        if (loaded == null || !classMatcher.matches(loaded)) {
          // The header path already let the registry decide a SUPER_CLASS/INTERFACE matcher from
          // the class file; that decision is authoritative, so it is not re-litigated here.
          if (!(loaded == null && fromHeader)) {
            continue;
          }
        }
      }
      MethodMatcher methodMatcher = definition.getPointcut().getMethodMatcher();
      MethodWeaver.Mode mode = modeFor(definition, methodMatcher);
      String named = exactMethodName(methodMatcher);
      if (named != null) {
        boolean classInitializer = "<clinit>".equals(named);
        // A constructor or class initializer is not in getDeclaredMethods, so it keeps a
        // descriptor-less plan. An ordinary method is expanded to its exact overloads: the
        // completion step below adds the class's other methods with real descriptors, and a
        // name-only plan for the same method would make the plan set differ from the completed
        // one by shape alone -- a retransform with identical bytes, which is exactly the cost
        // this change exists to avoid.
        if (classInitializer || "<init>".equals(named) || loaded == null) {
          plans.add(
              new MethodWeaver.Plan(named, null, HOOK_OWNER, mode,
                  hookNamesFor(mode, classInitializer)));
        } else {
          appendMatchingMethods(plans, loaded, methodMatcher, mode, definition);
        }
        continue;
      }
      // A matcher that can select several methods (a name pattern, a return type, parameter types)
      // is decided against the class's real method list. On the definition path there is no list
      // yet, so a field accessor matcher emits a wildcard plan instead: the hook derives the field
      // from the accessor's name, and a method that is not an accessor simply resolves no field and
      // does nothing. That keeps byFieldGet/byFieldSet working for classes woven as they load,
      // which is exactly when a plugin's targets are usually first seen.
      if (loaded != null) {
        appendMatchingMethods(plans, loaded, methodMatcher, mode, definition);
      } else if (mode == MethodWeaver.Mode.FIELD_ACCESSOR) {
        // A field accessor is decided from the accessor's name at runtime; weaving the whole class
        // and letting the hook resolve (or not resolve) a field is how a byFieldGet matcher reaches
        // a class that is still being defined.
        plans.add(
            new MethodWeaver.Plan(null, null, HOOK_OWNER, mode, hookNamesFor(mode, false)));
      }
      // A signature matcher is intentionally NOT planned at definition time: its pattern carries
      // parameter types, and a wildcard plan for it would weave every overload of that method name
      // and intercept the ones the signature excludes. It is decided on the retransform path.
    }
    if (plans.isEmpty()) {
      return null;
    }
    // Once a class is selected by any definition, every method it declares that could ever be
    // woven gets the standard protocol now. The hooks dispatch through the registry at call time,
    // so a later definition that selects a method this weave did not is served by the code already
    // in place. Without this, adding a pointcut to a new method of an already-woven class forces a
    // retransformClasses, and that call invalidates EVERY compiled method of the class -- including
    // the ones whose bytes did not change (measured: a sibling went 24 ms -> 101-162 ms per 100k
    // calls for six invalidations).
    if (loaded != null) {
      completeWithStandardProtocol(plans, loaded);
    }
    return composeSameMethodPlans(plans);
  }

  /**
   * Adds a standard-protocol plan for every method the definitions above did not already plan.
   *
   * <p>Only concrete, non-synthetic, non-bridge methods are added: a synthetic accessor or a
   * bridge has no business in a report, and a plan for an interface method would need the
   * declaration site. A method already planned keeps its plan: an ARGUMENT_REWRITE or FIELD_ACCESSOR
   * plan is a different protocol, not a redundant one.
   *
   * @param plans the plans selected by the registry, extended in place
   * @param loaded the class being woven
   */
  private void completeWithStandardProtocol(
      List<MethodWeaver.Plan> plans, Class<?> loaded) {
    java.util.Set<String> planned = new java.util.HashSet<>();
    for (int i = 0; i < plans.size(); i++) {
      planned.add(String.valueOf(plans.get(i).methodName()));
    }
    java.lang.reflect.Method[] methods = loaded.getDeclaredMethods();
    for (int i = 0; i < methods.length; i++) {
      java.lang.reflect.Method method = methods[i];
      if (method.isSynthetic() || method.isBridge()) {
        continue;
      }
      String name = method.getName();
      if (planned.contains(name)) {
        continue;
      }
      plans.add(
          new MethodWeaver.Plan(
              name,
              descriptorOf(method),
              HOOK_OWNER,
              MethodWeaver.Mode.CARRY,
              hookNamesFor(MethodWeaver.Mode.CARRY)));
    }
  }

  /**
   * Folds plans that select the same method into one, so a method carries a rewrite and a standard
   * protocol at once instead of the engine picking one and silently dropping the other.
   *
   * <p>Only the rewrite protocol composes: it runs before the body, and the standard hooks then see
   * the rewritten arguments. Two standard protocols on one method are not composed here — their
   * hooks already dispatch through the registry, so one woven call runs both.
   */
  private List<MethodWeaver.Plan> composeSameMethodPlans(List<MethodWeaver.Plan> plans) {
    java.util.Map<String, MethodWeaver.Plan> byMethod = new java.util.HashMap<>();
    List<MethodWeaver.Plan> result = new java.util.ArrayList<>(plans.size());
    for (MethodWeaver.Plan plan : plans) {
      String key = String.valueOf(plan.methodName()) + '|' + String.valueOf(plan.methodDescriptor());
      MethodWeaver.Plan existing = byMethod.get(key);
      if (existing == null) {
        byMethod.put(key, plan);
        result.add(plan);
        continue;
      }
      if (plan.mode() == MethodWeaver.Mode.REWRITE_ARGUMENTS
          && existing.mode() != MethodWeaver.Mode.REWRITE_ARGUMENTS) {
        // The rewrite must come first in the chain; rebuild the entry with the follow-on.
        MethodWeaver.Plan composed =
            new MethodWeaver.Plan(
                plan.methodName(), plan.methodDescriptor(), plan.hookOwner(),
                MethodWeaver.Mode.REWRITE_ARGUMENTS, plan.hookNames(), existing);
        byMethod.put(key, composed);
        result.set(result.indexOf(existing), composed);
      } else if (existing.mode() == MethodWeaver.Mode.REWRITE_ARGUMENTS
          && plan.mode() != MethodWeaver.Mode.REWRITE_ARGUMENTS
          && existing.then() == null) {
        MethodWeaver.Plan composed =
            new MethodWeaver.Plan(
                existing.methodName(), existing.methodDescriptor(), existing.hookOwner(),
                MethodWeaver.Mode.REWRITE_ARGUMENTS, existing.hookNames(), plan);
        byMethod.put(key, composed);
        result.set(result.indexOf(existing), composed);
      }
      // Any other duplicate is already served by one woven call (the hooks dispatch at runtime).
    }
    return result;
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
    // Cache by generation too: a retransform of an unchanged class repeats every round, and the
    // planner's per-class work would otherwise grow with the number of reloads.
    long generation = generation();
    CachedPlans cached = planCache.get(dottedName);
    if (cached != null && cached.generation == generation && cached.forLoadedType) {
      return cached.plans;
    }
    List<MethodWeaver.Plan> plans = computePlans(dottedName, loaded);
    planCache.put(dottedName, new CachedPlans(generation, plans, true));
    return plans;
  }

  /** Emits one plan per declared method the matcher selects. */
  private void appendMatchingMethods(
      List<MethodWeaver.Plan> plans,
      Class<?> loaded,
      MethodMatcher matcher,
      MethodWeaver.Mode mode,
      InterceptorDefinition definition) {
    if (matcher.getMatchType() == MethodMatcher.MatchType.CONSTRUCTOR) {
      // Constructors are not methods: getDeclaredMethods never returns them, so a signature-carrying
      // byConstructor matcher would silently match nothing.
      java.lang.reflect.Constructor<?>[] constructors = loaded.getDeclaredConstructors();
      for (int i = 0; i < constructors.length; i++) {
        java.lang.reflect.Constructor<?> constructor = constructors[i];
        try {
          if (matcher.matches("<init>", constructor.getParameterTypes())) {
            plans.add(
                new MethodWeaver.Plan(
                    "<init>", descriptorOf(constructor), HOOK_OWNER, mode, hookNamesFor(mode)));
          }
        } catch (Throwable unmatchable) {
          // A matcher that cannot decide does not select it.
        }
      }
      return;
    }
    java.lang.reflect.Method[] methods = loaded.getDeclaredMethods();
    for (int i = 0; i < methods.length; i++) {
      java.lang.reflect.Method method = methods[i];
      if (method.isSynthetic() || method.isBridge()) {
        continue;
      }
      try {
        if (matchesMethod(matcher, method) && matchesDeclaredReturnType(method, definition)) {
          // The descriptor is carried too: a plan that names only the method would select every
          // overload of it, and a signature matcher selected exactly one.
          plans.add(
              new MethodWeaver.Plan(
                  method.getName(),
                  descriptorOf(method),
                  HOOK_OWNER,
                  mode,
                  hookNamesFor(mode)));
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

  /**
   * Whether the method's declared return type satisfies an execution expression that names one.
   *
   * <p>{@code execution(String Foo.bar(..))} filters on the return type as well as the name; a
   * matcher that only knows the name would weave the int-returning overload too.
   *
   * @param method the reflective method
   * @param definition the definition whose expression to consult
   * @return false only when the expression names a return type the method does not have
   */
  private boolean matchesDeclaredReturnType(
      java.lang.reflect.Method method, InterceptorDefinition definition) {
    com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression expression =
        definition.getPointcut().getExpression();
    if (expression == null) {
      return true;
    }
    String declared = expression.getReturnType();
    if (declared == null || declared.isEmpty() || "*".equals(declared)) {
      return true;
    }
    String actual = method.getReturnType().getName();
    if (declared.equals(actual)) {
      return true;
    }
    if (declared.endsWith("*")) {
      return actual.startsWith(declared.substring(0, declared.length() - 1));
    }
    return false;
  }

  /** The JVM descriptor of a reflective constructor, for a plan that must not match its siblings. */
  private static String descriptorOf(java.lang.reflect.Constructor<?> constructor) {
    StringBuilder out = new StringBuilder("(");
    for (Class<?> parameter : constructor.getParameterTypes()) {
      out.append(descriptorOf(parameter));
    }
    return out.append(")V").toString();
  }

  /** The JVM descriptor of a reflective method, for a plan that must not match its overloads. */
  private static String descriptorOf(java.lang.reflect.Method method) {
    StringBuilder out = new StringBuilder("(");
    for (Class<?> parameter : method.getParameterTypes()) {
      out.append(descriptorOf(parameter));
    }
    out.append(')').append(descriptorOf(method.getReturnType()));
    return out.toString();
  }

  /** The JVM field descriptor of one type. */
  private static String descriptorOf(Class<?> type) {
    if (type == void.class) {
      return "V";
    }
    if (type == boolean.class) {
      return "Z";
    }
    if (type == byte.class) {
      return "B";
    }
    if (type == char.class) {
      return "C";
    }
    if (type == short.class) {
      return "S";
    }
    if (type == int.class) {
      return "I";
    }
    if (type == long.class) {
      return "J";
    }
    if (type == float.class) {
      return "F";
    }
    if (type == double.class) {
      return "D";
    }
    if (type.isArray()) {
      return "[" + descriptorOf(type.getComponentType());
    }
    return "L" + type.getName().replace('.', '/') + ";";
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
        // A constructor matcher may name a signature (byConstructor(String,int)); emitting "<init>"
        // without a descriptor would select every constructor of the class. It falls through to
        // the loaded-class path when the pattern carries parameters.
        return methodMatcher.getPattern() == null || !methodMatcher.getPattern().contains("(")
            ? "<init>"
            : null;
      default:
        // SIGNATURE is deliberately excluded: its pattern carries parameter types, so a name alone
        // would select every overload of that method. It is decided against the loaded class.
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
        // A class initializer cannot be wrapped in a try/catch and has no receiver: the
        // NO_THROWABLE pair is what its shape allows.
        return MethodWeaver.Mode.NO_THROWABLE;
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
    /** Whether the plans were computed against a loaded class (and are therefore narrower). */
    final boolean forLoadedType;

    CachedPlans(long generation, List<MethodWeaver.Plan> plans) {
      this(generation, plans, false);
    }

    CachedPlans(long generation, List<MethodWeaver.Plan> plans, boolean forLoadedType) {
      this.generation = generation;
      this.plans = plans;
      this.forLoadedType = forLoadedType;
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
    return install(
        registry,
        instrumentation,
        excludedClassPatterns,
        true,
        java.util.Collections.<String, Throwable>emptyMap(),
        null,
        null);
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
  /**
   * The plan fingerprints of the last weave, shared by every engine this process installs.
   *
   * <p>A reload builds a new transformer, so a per-instance record would start empty and every
   * reload would resubmit every matching class, discarding compiled code for byte-identical output.
   * The record is process-wide because the classes are: a JVM has one copy of each class, no matter
   * how many transformers were installed over its life.
   */
  private static final java.util.Map<String, String> PLAN_SIGNATURES =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * The plan fingerprints recorded across engine installations, for tests that must start from a
   * clean state.
   *
   * @return the shared map
   */
  static java.util.Map<String, String> planSignatures() {
    return PLAN_SIGNATURES;
  }

  public static SelfTransformer install(
      InterceptorRegistry registry,
      Instrumentation instrumentation,
      List<String> excludedClassPatterns,
      boolean protectAgentClasses,
      java.util.Map<String, Throwable> forcedFailures,
      com.github.cc11001100.weavergirl.weave.SelfTransformer.FailureListener failureReporter,
      com.github.cc11001100.weavergirl.api.introduction.IntroductionRegistry introductions) {
    java.util.Set<String> neverRewrite = new java.util.HashSet<>();
    if (protectAgentClasses) {
      neverRewrite.add("com/github/cc11001100/weavergirl/");
    }
    SelfWeavePlanner planner = new SelfWeavePlanner(registry, excludedClassPatterns);
    SelfTransformer transformer =
        new SelfTransformer(
            planner, instrumentation, neverRewrite, forcedFailures, PLAN_SIGNATURES);
    if (failureReporter != null) {
      transformer.addFailureListener(failureReporter);
    }
    transformer.install();
    if (introductions != null) {
      final com.github.cc11001100.weavergirl.api.introduction.IntroductionRegistry
          introductionSource = introductions;
      transformer.setIntroductionPlanner(
          (internalName, classLoader) -> {
            String dottedName = internalName.replace('/', '.');
            java.util.List<com.github.cc11001100.weavergirl.api.introduction.IntroductionDefinition>
                definitions = introductionSource.getAllDefinitions();
            java.util.List<com.github.cc11001100.weavergirl.weave.IntroductionWeaver.Plan> plans =
                new java.util.ArrayList<>(definitions.size());
            for (int i = 0; i < definitions.size(); i++) {
              com.github.cc11001100.weavergirl.api.introduction.IntroductionDefinition definition =
                  definitions.get(i);
              if (!definition.getClassMatcher().matches(dottedName)) {
                continue;
              }
              plans.add(
                  new com.github.cc11001100.weavergirl.weave.IntroductionWeaver.Plan(
                      definition.getIntroductionType()));
            }
            return plans.isEmpty() ? null : plans;
          });
    }
    log.info(
        "Self-designed weave engine installed ({} interceptor definitions)",
        registry == null ? 0 : registry.getAllDefinitions().size());
    return transformer;
  }

}
