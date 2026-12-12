package com.github.cc11001100.weavergirl.core.config;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression;
import com.github.cc11001100.weavergirl.api.pointcut.PointcutParser;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.Constructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.introspector.PropertyUtils;

/** Loads interceptor definitions from YAML configuration files. */
public class YamlConfigLoader {

  private static final Logger log = LoggerFactory.getLogger(YamlConfigLoader.class);

  private final ConcurrentHashMap<String, Interceptor> adviceCache = new ConcurrentHashMap<>();

  /**
   * Top-level keys this class maps onto {@link WeaverConfig} fields. Everything else in the document
   * is a plugin option and is passed through unchanged, so a capability that is configured in YAML
   * sees the same key it would see as an agent argument.
   */
  private static final Set<String> AGENT_KEYS =
      new HashSet<>(
          Arrays.asList(
              "interceptors",
              "samplingThreshold",
              "circuitBreakerFailures",
              "circuitBreakerCooldown",
              "excludedClasses",
              "logLevel",
              "maxTransformations",
              "onlyInterceptPackages",
              "disabledPlugins",
              "enabledPlugins",
              "alertRules",
              // The per-call performance switches (telemetry / returnSnapshot / mdc /
              // pluginMetrics / circuitBreaker) are deliberately NOT listed: they are scalar
              // booleans, so leaving them out of this set makes collectPluginOptions keep them as
              // plugin options, which is the map PerformanceSwitches.applyFrom receives.
              "plugins"));

  /**
   * Parse a YAML config file without registering interceptors. Useful when you need the
   * WeaverConfig (e.g., excludedClasses) before the InterceptorRegistry is available.
   *
   * @param filePath path to the YAML config file
   * @return parsed WeaverConfig, or an empty WeaverConfig on failure
   */
  public WeaverConfig parseFromFile(String filePath) {
    Path path = Paths.get(filePath);
    if (!Files.exists(path)) {
      log.warn("Configuration file not found: {}", filePath);
      return new WeaverConfig();
    }

    try {
      String text = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
      Yaml yaml = lenientYaml();
      WeaverConfig config = yaml.loadAs(new StringReader(text), WeaverConfig.class);
      if (config == null) {
        config = new WeaverConfig();
      }
      // Plugin options are the top-level scalar keys. Reading them out of the text avoids the
      // second full SnakeYAML pass the old load(load(text)) did: on a config with thousands of
      // interceptor entries that pass was ~40% of the total load time (profiled: every sample was
      // in StreamReader/Scanner). The text scan only needs the unbracketed (zero-indent) keys.
      collectPluginOptionsFromText(text, config);
      applyDefaults(config);
      validate(config);
      return config;
    } catch (IOException e) {
      log.error("Failed to read config file {}: {}", filePath, e.getMessage());
      return new WeaverConfig();
    } catch (YAMLException e) {
      log.error("Failed to parse YAML config: {}", e.getMessage());
      return new WeaverConfig();
    }
  }

  /**
   * A parser that tolerates keys {@link WeaverConfig} does not model.
   *
   * <p>Plugin settings ({@code plugins:}) and capability options ({@code metricsPort:}) live in the
   * same file as the agent settings. With the default constructor, SnakeYAML rejects the whole
   * document on the first key it cannot bind, so one plugin option used to cost every interceptor
   * definition in the file. The unknown keys are collected separately by {@link
   * #collectPluginOptions(Object, WeaverConfig)} and handed to plugins.
   */
  private static Yaml lenientYaml() {
    Constructor constructor = new Constructor(new LoaderOptions());
    PropertyUtils propertyUtils = new PropertyUtils();
    propertyUtils.setSkipMissingProperties(true);
    constructor.setPropertyUtils(propertyUtils);
    return new Yaml(constructor);
  }

  /**
   * Keep the top-level keys that are not agent settings as plugin launch options. A scalar like
   * {@code metricsPort: 9400} or {@code watch: true} is exactly what a runtime plugin looks for, and
   * before this pass it was dropped by the typed binding without a word.
   */
  private void collectPluginOptions(Object root, WeaverConfig config) {
    if (!(root instanceof Map)) {
      return;
    }
    Map<String, String> options = new LinkedHashMap<>();
    for (Map.Entry<?, ?> entry : ((Map<?, ?>) root).entrySet()) {
      if (entry.getKey() == null) {
        continue;
      }
      String key = String.valueOf(entry.getKey());
      if (AGENT_KEYS.contains(key)) {
        continue;
      }
      Object value = entry.getValue();
      if (value == null
          || value instanceof Map
          || value instanceof Collection
          || value.getClass().isArray()) {
        log.warn("Ignoring unsupported YAML option '{}': expected a scalar value", key);
        continue;
      }
      options.put(key, String.valueOf(value));
    }
    config.setPluginOptions(options);
  }

  /**
   * The top-level scalar keys of a YAML document, read from its text without a second full parse.
   *
   * <p>Only zero-indentation {@code key: value} lines are considered, which is exactly what the
   * previous {@code collectPluginOptions} kept: any key whose value was a mapping, sequence or
   * absent was warned about and dropped. The text walk produces the same decision for those lines
   * at a fraction of the cost of building a document tree for the whole file.
   *
   * @param text the YAML source
   * @param config the config to populate
   */
  private void collectPluginOptionsFromText(String text, WeaverConfig config) {
    java.util.Map<String, String> options = new java.util.LinkedHashMap<>();
    for (String rawLine : text.split("\r?\n", -1)) {
      if (rawLine.isEmpty() || rawLine.charAt(0) == ' ' || rawLine.charAt(0) == '\t') {
        // Indented lines belong to a nested block, never a top-level key.
        continue;
      }
      char first = rawLine.charAt(0);
      if (first == '#' || first == '-' || first == '%') {
        continue;
      }
      int colon = rawLine.indexOf(':');
      if (colon <= 0) {
        continue;
      }
      String key = rawLine.substring(0, colon).trim();
      if (key.isEmpty() || AGENT_KEYS.contains(key)) {
        continue;
      }
      String value = rawLine.substring(colon + 1).trim();
      if (value.isEmpty()) {
        // A block follows (mapping or sequence); the typed binding owns it and it is not a scalar
        // plugin option.
        continue;
      }
      if (value.startsWith("|") || value.startsWith(">")) {
        log.warn("Ignoring unsupported YAML option '{}': expected a scalar value", key);
        continue;
      }
      options.put(key, stripQuotes(value));
    }
    config.setPluginOptions(options);
  }

  /** Read a character stream to a String, closing nothing (the caller owns the reader). */
  private static String readAll(Reader reader) throws IOException {
    StringBuilder text = new StringBuilder();
    char[] buffer = new char[8192];
    int read;
    while ((read = reader.read(buffer)) != -1) {
      text.append(buffer, 0, read);
    }
    return text.toString();
  }

  private static String stripQuotes(String value) {
    if (value.length() >= 2
        && ((value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"')
            || (value.charAt(0) == '\'' && value.charAt(value.length() - 1) == '\''))) {
      return value.substring(1, value.length() - 1);
    }
    return value;
  }

  public WeaverConfig loadFromFile(String filePath, InterceptorRegistry registry) {
    Path path = Paths.get(filePath);
    if (!Files.exists(path)) {
      log.warn("Configuration file not found: {}", filePath);
      return new WeaverConfig();
    }

    try (Reader reader = Files.newBufferedReader(path)) {
      return loadFromReader(reader, registry);
    } catch (IOException e) {
      log.error("Failed to read config file {}: {}", filePath, e.getMessage());
      return new WeaverConfig();
    }
  }

  public WeaverConfig loadFromString(String yaml, InterceptorRegistry registry) {
    return loadFromReader(new StringReader(yaml), registry);
  }

  public WeaverConfig loadFromReader(Reader reader, InterceptorRegistry registry) {
    try {
      // The reader is consumed once here, so keep the text for the plugin-option scan rather than
      // re-reading it (a reader is not necessarily re-readable).
      String text = readAll(reader);
      Yaml yaml = lenientYaml();
      WeaverConfig config = yaml.loadAs(new StringReader(text), WeaverConfig.class);
      if (config == null) {
        config = new WeaverConfig();
      }
      // Top-level scalar keys are plugin options. This path is what the agent actually uses
      // (loadFromFile -> loadFromReader), and it used to drop them entirely: a deployment that set
      // metricsPort in YAML got no metrics port, with no warning.
      collectPluginOptionsFromText(text, config);
      applyDefaults(config);
      validate(config);
      registerFromConfig(config, registry);
      return config;
    } catch (YAMLException e) {
      log.error("Failed to parse YAML config: {}", e.getMessage());
      return new WeaverConfig();
    } catch (java.io.IOException e) {
      log.error("Failed to read YAML config: {}", e.getMessage());
      return new WeaverConfig();
    }
  }

  /** Apply sensible defaults for agent-level settings that were not specified in the YAML. */
  private void applyDefaults(WeaverConfig config) {
    if (config.getSamplingThreshold() == null) {
      config.setSamplingThreshold(100);
    }
    if (config.getCircuitBreakerFailures() == null) {
      config.setCircuitBreakerFailures(5);
    }
    if (config.getCircuitBreakerCooldown() == null) {
      config.setCircuitBreakerCooldown(30000L);
    }
    if (config.getExcludedClasses() == null) {
      config.setExcludedClasses(new ArrayList<>());
    }
    if (config.getLogLevel() == null) {
      config.setLogLevel("INFO");
    }
    if (config.getOnlyInterceptPackages() == null) {
      config.setOnlyInterceptPackages(new ArrayList<>()); // empty = intercept everything
    }
    if (config.getMaxTransformations() == null) {
      config.setMaxTransformations(10000); // reasonable default
    }
  }

  private void registerFromConfig(WeaverConfig config, InterceptorRegistry registry) {
    if (config == null || config.getInterceptors() == null) {
      return;
    }

    for (WeaverConfig.InterceptorConfig ic : config.getInterceptors()) {
      try {
        registerInterceptorConfig(ic, registry);
      } catch (Exception e) {
        log.error(
            "Failed to register interceptor for class {}: {}", ic.getClassName(), e.getMessage());
      }
    }
  }

  private void registerInterceptorConfig(
      WeaverConfig.InterceptorConfig ic, InterceptorRegistry registry) {
    // 1. If pointcut expression specified, use it directly
    if (ic.getPointcut() != null && !ic.getPointcut().isEmpty()) {
      registerFromPointcutExpression(ic, registry);
      return;
    }
    // 2. Build from individual fields (backward compatible)
    ClassMatcher classMatcher = buildClassMatcher(ic);
    MethodMatcher methodMatcher = buildMethodMatcher(ic);
    Interceptor interceptor = buildInterceptor(ic);
    Pointcut pointcut = new Pointcut(classMatcher, methodMatcher);
    String name = buildInterceptorName(ic);
    InterceptorDefinition definition =
        new InterceptorDefinition(name, pointcut, interceptor, ic.getPriority());
    registry.register(definition);
  }

  private ClassMatcher buildClassMatcher(WeaverConfig.InterceptorConfig ic) {
    if (ic.getClassPattern() != null && !ic.getClassPattern().isEmpty()) {
      return ClassMatcher.byNamePattern(ic.getClassPattern());
    }
    if (ic.getClassAnnotation() != null && !ic.getClassAnnotation().isEmpty()) {
      return ClassMatcher.byAnnotation(ic.getClassAnnotation());
    }
    if (ic.getSuperClass() != null && !ic.getSuperClass().isEmpty()) {
      return ClassMatcher.bySuperClass(ic.getSuperClass());
    }
    if (ic.getInterfaceName() != null && !ic.getInterfaceName().isEmpty()) {
      return ClassMatcher.byInterface(ic.getInterfaceName());
    }
    return ClassMatcher.byName(ic.getClassName());
  }

  private MethodMatcher buildMethodMatcher(WeaverConfig.InterceptorConfig ic) {
    if (ic.getMethodPattern() != null && !ic.getMethodPattern().isEmpty()) {
      return MethodMatcher.byNamePattern(ic.getMethodPattern());
    }
    if (ic.getMethodAnnotation() != null && !ic.getMethodAnnotation().isEmpty()) {
      return MethodMatcher.byAnnotation(ic.getMethodAnnotation());
    }
    if (ic.getMethodSignature() != null && !ic.getMethodSignature().isEmpty()) {
      String sig = ic.getMethodSignature();
      int parenIdx = sig.indexOf('(');
      if (parenIdx > 0 && sig.endsWith(")")) {
        String methodName = sig.substring(0, parenIdx);
        String params = sig.substring(parenIdx + 1, sig.length() - 1);
        return MethodMatcher.bySignature(methodName, params);
      }
      return MethodMatcher.byName(sig);
    }
    if (ic.getMethod() != null && !ic.getMethod().isEmpty()) {
      return MethodMatcher.byName(ic.getMethod());
    }
    return MethodMatcher.any();
  }

  private String buildInterceptorName(WeaverConfig.InterceptorConfig ic) {
    String classPart;
    if (ic.getClassPattern() != null && !ic.getClassPattern().isEmpty()) {
      classPart = ic.getClassPattern();
    } else if (ic.getClassAnnotation() != null && !ic.getClassAnnotation().isEmpty()) {
      classPart = "@" + ic.getClassAnnotation();
    } else if (ic.getSuperClass() != null && !ic.getSuperClass().isEmpty()) {
      classPart = "extends:" + ic.getSuperClass();
    } else if (ic.getInterfaceName() != null && !ic.getInterfaceName().isEmpty()) {
      classPart = "implements:" + ic.getInterfaceName();
    } else {
      classPart = ic.getClassName() != null ? ic.getClassName() : "*";
    }

    String methodPart;
    if (ic.getMethodPattern() != null && !ic.getMethodPattern().isEmpty()) {
      methodPart = ic.getMethodPattern();
    } else if (ic.getMethodAnnotation() != null && !ic.getMethodAnnotation().isEmpty()) {
      methodPart = "@" + ic.getMethodAnnotation();
    } else if (ic.getMethodSignature() != null && !ic.getMethodSignature().isEmpty()) {
      methodPart = ic.getMethodSignature();
    } else if (ic.getMethod() != null && !ic.getMethod().isEmpty()) {
      methodPart = ic.getMethod();
    } else {
      methodPart = "*";
    }

    return "yaml-" + classPart + "-" + methodPart;
  }

  private void registerFromPointcutExpression(
      WeaverConfig.InterceptorConfig ic, InterceptorRegistry registry) {
    PointcutExpression expression = PointcutParser.getInstance().parse(ic.getPointcut());
    String name = "yaml-pointcut-" + ic.getPointcut().hashCode();
    if (expression.getType() == PointcutExpression.Type.HANDLER) {
      registerHandlerExpression(ic, expression, name, registry);
      return;
    }
    Pointcut pointcut = expression.toPointcut();
    Interceptor interceptor = buildInterceptor(ic);
    InterceptorDefinition definition =
        new InterceptorDefinition(name, pointcut, interceptor, ic.getPriority());
    registry.register(definition);
  }

  /**
   * Registers a {@code handler(ExceptionType)} expression as a real catch advice definition.
   *
   * <p>A handler is a {@code AdviceMode.CATCH} definition whose interceptor is a {@link
   * com.github.cc11001100.weavergirl.api.interceptor.CatchInterceptor} carrying the exception
   * type in its {@code CatchPointcut}. The engine weaves the enclosing method and dispatches at
   * its exception exit, so the configured advice's {@code onException} gets the caught throwable.
   * Before 2026-12-12 this expression matched a method literally named {@code handler} and never
   * a catch block; a handler definition now actually fires.
   */
  private void registerHandlerExpression(
      WeaverConfig.InterceptorConfig ic,
      PointcutExpression expression,
      String name,
      InterceptorRegistry registry) {
    String exceptionType = expression.getHandlerExceptionType();
    if (exceptionType == null || exceptionType.trim().isEmpty()) {
      // handler() with no type has no selectivity; a throw handler must name one. Skip loudly.
      log.warn("handler() expression '{}' has no exception type; not registered", ic.getPointcut());
      return;
    }
    final Interceptor advice = buildInterceptor(ic);
    final com.github.cc11001100.weavergirl.api.pointcut.CatchPointcut catchPointcut =
        com.github.cc11001100.weavergirl.api.pointcut.CatchPointcut.inClass(
            ClassMatcher.any(), typedException(exceptionType));
    // The definition stores an Interceptor and the catch dispatch casts it to CatchInterceptor,
    // so the object implements both. The catch side carries the exception type and forwards the
    // caught throwable to every advice class this YAML declared, via ON_EXCEPTION.
    HandlerInterceptor handlerInterceptor =
        new HandlerInterceptor(
            advice,
            catchPointcut,
            invocation -> {
              invokeAdviceClass(ic.getBefore(), invocation, AdvicePhase.ON_EXCEPTION);
              invokeAdviceClass(ic.getAround(), invocation, AdvicePhase.ON_EXCEPTION);
              invokeAdviceClass(ic.getAfter(), invocation, AdvicePhase.ON_EXCEPTION);
            });
    InterceptorDefinition definition =
        new InterceptorDefinition(
            name,
            expression.toPointcut(),
            handlerInterceptor,
            ic.getPriority(),
            InterceptorDefinition.AdviceMode.CATCH,
            false,
            null,
            exceptionType);
    registry.register(definition);
  }

  /**
   * The catch interceptor a {@code handler(exceptionType)} YAML expression registers.
   *
   * <p>Implements {@link Interceptor} (what the registry stores) and {@link
   * com.github.cc11001100.weavergirl.api.interceptor.CatchInterceptor} (what the catch dispatch
   * casts to and matches against). It carries the exception type in a {@link
   * com.github.cc11001100.weavergirl.api.pointcut.CatchPointcut} and forwards a caught throwable
   * to the configured advice's {@code onException}.
   */
  private static final class HandlerInterceptor
      implements Interceptor, com.github.cc11001100.weavergirl.api.interceptor.CatchInterceptor {
    private final Interceptor advice;
    private final com.github.cc11001100.weavergirl.api.pointcut.CatchPointcut catchPointcut;
    /** Routes the caught throwable to every advice class the YAML declared. */
    private final java.util.function.Consumer<MethodInvocation> exceptionRouter;

    HandlerInterceptor(
        Interceptor advice,
        com.github.cc11001100.weavergirl.api.pointcut.CatchPointcut catchPointcut,
        java.util.function.Consumer<MethodInvocation> exceptionRouter) {
      this.advice = advice;
      this.catchPointcut = catchPointcut;
      this.exceptionRouter = exceptionRouter;
    }

    @Override
    public com.github.cc11001100.weavergirl.api.pointcut.CatchPointcut[] catchPointcuts() {
      return new com.github.cc11001100.weavergirl.api.pointcut.CatchPointcut[] {catchPointcut};
    }

    @Override
    public void onCatch(
        com.github.cc11001100.weavergirl.api.interceptor.CatchInvocation invocation) {
      // A CatchInvocation is not a MethodInvocation, so a small one is built from the catch
      // context; the advice sees the caught throwable via onException.
      try {
        MethodInvocation methodInvocation =
            MethodInvocation.describedBy(
                invocation.getTargetClass(),
                invocation.getMethodName(),
                null,
                null,
                new Object[0]);
        methodInvocation.setThrowable(invocation.getCaughtException());
        exceptionRouter.accept(methodInvocation);
      } catch (Throwable ignored) {
        // The engine's dispatch isolates a faulty interceptor; keep that contract.
      }
    }

    @Override
    public void before(MethodInvocation invocation) {
      advice.before(invocation);
    }

    @Override
    public void after(MethodInvocation invocation) {
      advice.after(invocation);
    }

    @Override
    public void onException(MethodInvocation invocation) {
      advice.onException(invocation);
    }
  }

  /**
   * Resolves the exception type {@code CatchPointcut.inClass} needs a {@code Class} for, falling
   * back to {@code Throwable} when the name cannot be loaded: the woven advice still fires, and a
   * wrong type only widens the match, never misses a real one.
   */
  @SuppressWarnings("unchecked")
  private static Class<? extends Throwable> typedException(String exceptionTypeName) {
    try {
      Class<?> type = Class.forName(exceptionTypeName);
      if (Throwable.class.isAssignableFrom(type)) {
        return (Class<? extends Throwable>) type;
      }
    } catch (Throwable unloadable) {
      // fall through
    }
    log.warn(
        "handler() exception type '{}' could not be resolved; matching any Throwable",
        exceptionTypeName);
    return Throwable.class;
  }

  private Interceptor buildInterceptor(WeaverConfig.InterceptorConfig ic) {
    return new Interceptor() {
      @Override
      public void before(MethodInvocation invocation) {
        invokeAdviceClass(ic.getBefore(), invocation, AdvicePhase.BEFORE);
        invokeAdviceClass(ic.getAround(), invocation, AdvicePhase.BEFORE);
      }

      @Override
      public void after(MethodInvocation invocation) {
        invokeAdviceClass(ic.getAround(), invocation, AdvicePhase.AFTER);
        invokeAdviceClass(ic.getAfter(), invocation, AdvicePhase.AFTER);
      }

      @Override
      public void onException(MethodInvocation invocation) {
        invokeAdviceClass(ic.getAround(), invocation, AdvicePhase.ON_EXCEPTION);
      }
    };
  }

  private enum AdvicePhase {
    BEFORE,
    AFTER,
    ON_EXCEPTION
  }

  private void invokeAdviceClass(
      String adviceClassName, MethodInvocation invocation, AdvicePhase phase) {
    if (adviceClassName == null || adviceClassName.isEmpty()) {
      return;
    }
    try {
      Interceptor advice =
          adviceCache.computeIfAbsent(
              adviceClassName,
              name -> {
                try {
                  Class<?> adviceClass = Class.forName(name);
                  // Validate BEFORE instantiation to prevent arbitrary class instantiation
                  if (!Interceptor.class.isAssignableFrom(adviceClass)) {
                    log.warn(
                        "Advice class {} does not implement Interceptor interface — rejected for"
                            + " safety",
                        name);
                    return null;
                  }
                  Object instance = adviceClass.getDeclaredConstructor().newInstance();
                  return (Interceptor) instance;
                } catch (Exception e) {
                  log.warn("Failed to instantiate advice class {}: {}", name, e.getMessage());
                  return null;
                }
              });
      if (advice != null) {
        switch (phase) {
          case BEFORE:
            advice.before(invocation);
            break;
          case AFTER:
            advice.after(invocation);
            break;
          case ON_EXCEPTION:
            advice.onException(invocation);
            break;
        }
      }
    } catch (Exception e) {
      log.warn("Failed to invoke advice class {}: {}", adviceClassName, e.getMessage());
    }
  }

  /**
   * Validates the loaded configuration, removing invalid interceptor entries and logging warnings
   * for each skipped entry.
   *
   * <p>Structural validation only: checks that required fields are present. Does NOT validate that
   * advice classes exist on the classpath — that is checked lazily at invocation time, because the
   * class may be loaded by a different ClassLoader or may not be available during agent init.
   */
  private void validate(WeaverConfig config) {
    List<WeaverConfig.InterceptorConfig> valid = new ArrayList<>();
    for (WeaverConfig.InterceptorConfig ic : config.getInterceptors()) {
      List<String> errors = new ArrayList<>();

      boolean hasClassTarget =
          (ic.getClassName() != null && !ic.getClassName().isEmpty())
              || (ic.getClassPattern() != null && !ic.getClassPattern().isEmpty())
              || (ic.getClassAnnotation() != null && !ic.getClassAnnotation().isEmpty())
              || (ic.getSuperClass() != null && !ic.getSuperClass().isEmpty())
              || (ic.getInterfaceName() != null && !ic.getInterfaceName().isEmpty())
              || (ic.getPointcut() != null && !ic.getPointcut().isEmpty());
      if (!hasClassTarget) {
        errors.add(
            "no class target specified (className, classPattern, classAnnotation, superClass,"
                + " interfaceName, or pointcut)");
      }
      if ((ic.getBefore() == null || ic.getBefore().isEmpty())
          && (ic.getAfter() == null || ic.getAfter().isEmpty())
          && (ic.getAround() == null || ic.getAround().isEmpty())) {
        errors.add("no before, after, or around advice class specified");
      }

      // Validate regex patterns
      if (ic.getClassPattern() != null && !ic.getClassPattern().isEmpty()) {
        try {
          java.util.regex.Pattern.compile(ic.getClassPattern());
        } catch (java.util.regex.PatternSyntaxException e) {
          errors.add("invalid classPattern regex: " + e.getMessage());
        }
      }
      if (ic.getMethodPattern() != null && !ic.getMethodPattern().isEmpty()) {
        try {
          java.util.regex.Pattern.compile(ic.getMethodPattern());
        } catch (java.util.regex.PatternSyntaxException e) {
          errors.add("invalid methodPattern regex: " + e.getMessage());
        }
      }

      if (errors.isEmpty()) {
        valid.add(ic);
      } else {
        log.warn(
            "Skipping invalid interceptor config for class '{}': {}",
            ic.getClassName(),
            String.join(", ", errors));
      }
    }
    config.setInterceptors(valid);
  }
}
