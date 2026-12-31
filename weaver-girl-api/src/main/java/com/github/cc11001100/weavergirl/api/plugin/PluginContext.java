package com.github.cc11001100.weavergirl.api.plugin;

import com.github.cc11001100.weavergirl.api.alert.AlertChannel;
import com.github.cc11001100.weavergirl.api.alert.AlertEngine;
import com.github.cc11001100.weavergirl.api.alert.AlertRule;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventListener;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher;
import com.github.cc11001100.weavergirl.api.exporter.DataExporter;
import com.github.cc11001100.weavergirl.api.exporter.ExporterRegistry;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventTransformer;
import com.github.cc11001100.weavergirl.api.event.EventTransformers;
import com.github.cc11001100.weavergirl.api.observability.HealthCheck;
import com.github.cc11001100.weavergirl.api.observability.HealthCheckExtension;
import com.github.cc11001100.weavergirl.api.observability.HealthChecks;
import com.github.cc11001100.weavergirl.api.observability.MetricPoint;
import com.github.cc11001100.weavergirl.api.observability.MetricProcessor;
import com.github.cc11001100.weavergirl.api.observability.MetricProcessors;
import com.github.cc11001100.weavergirl.api.observability.MetricSource;
import com.github.cc11001100.weavergirl.api.observability.MetricSources;
import com.github.cc11001100.weavergirl.api.observability.ResourceAttributeProvider;
import com.github.cc11001100.weavergirl.api.observability.ResourceAttributes;
import com.github.cc11001100.weavergirl.api.observability.SpanSink;
import com.github.cc11001100.weavergirl.api.observability.SpanSinks;
import com.github.cc11001100.weavergirl.api.observability.TagEnricher;
import com.github.cc11001100.weavergirl.api.observability.TagEnrichers;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.api.tracing.SpanProcessor;
import com.github.cc11001100.weavergirl.api.tracing.SpanProcessors;
import java.util.Map;
import com.github.cc11001100.weavergirl.api.probe.ClassDependencyListener;
import com.github.cc11001100.weavergirl.api.probe.CallSiteSensor;
import com.github.cc11001100.weavergirl.api.probe.InstructionProbe;
import com.github.cc11001100.weavergirl.api.probe.SinkSensor;

/**
 * Context provided to plugins during initialization, giving them access to agent services and
 * configuration.
 *
 * <p>This interface is the primary gateway for plugins to interact with the agent runtime. It is
 * passed to {@link WeaverPlugin#init(PluginContext)} before interceptors are registered.
 *
 * <h3>Configuration sources</h3>
 *
 * <p>Configuration keys are resolved in this priority order, most specific first:
 *
 * <ol>
 *   <li><strong>Namespaced system property</strong> &mdash; {@code
 *       weavergirl.plugin.&lt;pluginName&gt;.&lt;key&gt;}
 *   <li><strong>YAML plugin section</strong> &mdash; {@code plugins.&lt;pluginName&gt;.&lt;key&gt;}
 *   <li><strong>Plain system property</strong> &mdash; {@code -D&lt;key&gt;=...}, kept for launch
 *       lines written before plugin sections existed
 *   <li><strong>Agent arguments / top-level YAML options</strong> &mdash; the global key, for example
 *       {@code metricsPort=9400}
 * </ol>
 *
 * <p>Both {@link #getConfig(String)} and {@link #getConfig(String, String)} use this chain, so a
 * default value never hides a system property or a plugin-scoped YAML entry.
 *
 * <h3>Thread safety</h3>
 *
 * <p>The {@link #getRegistry()} method returns the same registry instance for all calls. The
 * registry itself is thread-safe. Configuration values are immutable after initialization.
 *
 * <h3>Usage example</h3>
 *
 * <pre>
 * &#64;Override
 * public void init(PluginContext context) {
 *     String threshold = context.getConfig("threshold", "1000");
 *     String mode = context.getConfig("mode"); // may return null
 *     InterceptorRegistry registry = context.getRegistry();
 * }</pre>
 *
 * @see WeaverPlugin
 * @see InterceptorRegistry
 * @since 1.0.0
 */
public interface PluginContext {

  /**
   * Returns the interceptor registry.
   *
   * <p>Plugins can use this to dynamically register or unregister interceptors at runtime, beyond
   * what is done in {@link WeaverPlugin#registerInterceptors(InterceptorRegistry)}.
   *
   * @return the interceptor registry, never null
   */
  InterceptorRegistry getRegistry();

  /**
   * Get a configuration value by key.
   *
   * <p>Configuration keys are derived from the YAML config or system properties. System properties
   * override YAML values. Returns {@code null} if the key is not set in either source.
   *
   * @param key the configuration key
   * @return the configuration value, or null if not set
   */
  String getConfig(String key);

  /**
   * Get a configuration value by key with a default fallback.
   *
   * <p>If the key is not set in either the YAML config or system properties, the provided default
   * value is returned.
   *
   * @param key the configuration key
   * @param defaultValue the value to return if the key is not set
   * @return the configuration value, or defaultValue if not set
   */
  String getConfig(String key, String defaultValue);

  /**
   * Get the configuration map as an unmodifiable view.
   *
   * <p>This is the flat map the agent was launched with: YAML plugin sections appear as {@code
   * plugins.&lt;name&gt;.&lt;key&gt;} entries and agent arguments keep their plain keys. System
   * properties are not copied into it, because they can change after startup; use {@link
   * #getConfig(String)} to read a key through the full precedence chain.
   *
   * @return an unmodifiable view of the merged YAML and launch configuration
   */
  Map<String, String> getAllConfig();

  /**
   * A logger named after this plugin, writing through the agent's logging.
   *
   * <p>A drop-in plugin is loaded by its own class loader, so a logger it builds itself resolves
   * against the application's logging and can end up silent or bound to a different configuration
   * than the agent's. This logger is created by the agent, so it always reaches the agent's log.
   *
   * <p>Default implementation returns a logger that writes to standard error, which is what a test
   * double of this interface gets. The agent's own implementation returns its real logger.
   *
   * @return a logger for this plugin, never null
   * @since 1.0.0
   */
  default PluginLogger getLogger() {
    return new PluginLogger() {
      @Override
      public void info(String message) {
        System.err.println("[weaver-girl] [" + getPluginName() + "] " + message);
      }

      @Override
      public void warn(String message) {
        System.err.println("[weaver-girl] [" + getPluginName() + "] WARN " + message);
      }

      @Override
      public void error(String message, Throwable error) {
        System.err.println("[weaver-girl] [" + getPluginName() + "] ERROR " + message);
        if (error != null) {
          error.printStackTrace(System.err);
        }
      }
    };
  }

  /**
   * Publish {@code implementation} as this plugin's provider of {@code service}, so other plugins can find
   * it through {@link PluginServices#get}. The implementation is withdrawn automatically when this plugin
   * is unloaded or destroyed, which a registration made on {@link PluginServices} directly is not.
   *
   * <p>Default implementation delegates to {@link PluginServices#register} without remembering the plugin,
   * which is all a test double of this interface can do. The agent's implementation tracks the
   * registration and removes it at unload.
   *
   * @param service the interface other plugins look up
   * @param implementation this plugin's implementation of it
   * @since 1.0.0
   */
  default void registerService(Class<?> service, Object implementation) {
    PluginServices.register(service, implementation);
  }

  /**
   * Register a consumer of completed spans, so this plugin can export them to its own backend.
   *
   * <p>The agent's implementation withdraws the sink when the plugin is unloaded or destroyed, so a
   * plugin does not have to keep the reference only to unregister it later. The default
   * implementation registers directly on {@link SpanSinks}, which a test double gets.
   *
   * <p>Sinks are called on the thread that ends the span; see {@link SpanSink} for the cost rules.
   *
   * @param sink the sink to receive completed spans
   * @see SpanSink
   * @since 1.0.0
   */
  default void registerSpanSink(SpanSink sink) {
    SpanSinks.register(sink);
  }

  /**
   * Register a processor that can modify or drop finished spans before any consumer sees them.
   *
   * <p>Processors run inside {@code Tracer.endSpan}, before completion listeners, so this is the
   * hook for governance that must apply everywhere: dropping noisy operations, redacting sensitive
   * attributes, or attaching application metadata. The agent's implementation withdraws the
   * processor when the plugin is unloaded or destroyed.
   *
   * <p>A processor runs on the application's thread; keep it fast and non-blocking.
   *
   * @param processor the processor to append to the chain
   * @see SpanProcessor
   * @since 1.0.0
   */
  default void registerSpanProcessor(SpanProcessor processor) {
    SpanProcessors.register(processor);
  }

  /**
   * Register a source of metrics read at scrape time, for values that are not recorded through
   * {@link com.github.cc11001100.weavergirl.api.metrics.MetricRegistry}.
   *
   * <p>The agent's implementation withdraws the source when the plugin is unloaded or destroyed.
   * The default implementation registers directly on {@link MetricSources}.
   *
   * @param source the metric source to add
   * @see MetricSource
   * @since 1.0.0
   */
  default void registerMetricSource(MetricSource source) {
    MetricSources.register(source);
  }

  /**
   * Contribute OTLP resource attributes for every span the agent exports.
   *
   * <p>Read at export time, so registering after the exporter started still applies. Explicit
   * configuration ({@code serviceName}, {@code serviceVersion}, {@code deploymentEnvironment})
   * wins over a provider. The agent's implementation withdraws the provider when the plugin is
   * unloaded or destroyed.
   *
   * @param provider the resource attribute provider to add
   * @see ResourceAttributeProvider
   * @since 1.0.0
   */
  default void registerResourceAttributes(ResourceAttributeProvider provider) {
    ResourceAttributes.register(provider);
  }

  /**
   * Contribute a health check for a component this plugin owns (a connection pool, a backend, a
   * cache).
   *
   * <p>Probes and the Prometheus exporter both read the same registry, so one check serves every
   * consumer. It runs on the caller's thread when health is evaluated — keep it fast and
   * non-blocking. A check that throws is reported as {@code DOWN} without affecting others. The
   * agent's implementation withdraws the check when the plugin is unloaded or destroyed.
   *
   * @param check the check to add
   * @see HealthCheck
   * @since 1.0.0
   */
  default void registerHealthCheck(HealthCheck check) {
    HealthChecks.register(check);
  }

  /**
   * Report the health of an extension this plugin owns, without building a separate {@link
   * HealthCheck} object.
   *
   * <p>This is the recommended shape when the extension that keeps the stateful resource (a sink, a
   * source, a backend client) is the same object that knows whether it is healthy: implement {@link
   * HealthCheckExtension} on it and register it here. The component name is the extension's {@link
   * HealthCheckExtension#name()} prefixed with this plugin's name, so two plugins can report the
   * same component name without colliding in the health report.
   *
   * <p>Runs on the caller's thread when health is evaluated — keep it fast and non-blocking. A check
   * that throws is reported as {@code DOWN} without affecting others, and is counted in {@link
   * com.github.cc11001100.weavergirl.api.observability.ExtensionPerformanceTracker}. The agent's
   * implementation withdraws the check when the plugin is unloaded or destroyed.
   *
   * @param extension the extension to monitor
   * @see HealthCheckExtension
   * @since 1.0.0
   */
  default void registerHealthCheckExtension(HealthCheckExtension extension) {
    HealthChecks.register(extension);
  }

  /**
   * Register an enricher that adds application-specific tags to every span before it is exported.
   *
   * <p>Enrichers run inside {@code Tracer.endSpan}, before the {@code SpanProcessor} chain, so
   * governance still sees — and can redact or drop — what an enricher added. They run on the thread
   * that ends the span: keep them cheap and non-blocking. An enricher that throws is skipped and
   * counted, and the span is exported unchanged.
   *
   * <p>The agent's implementation withdraws the enricher when the plugin is unloaded or destroyed.
   *
   * @param enricher the enricher to add
   * @see TagEnricher
   * @since 1.0.0
   */
  default void registerTagEnricher(TagEnricher enricher) {
    TagEnrichers.register(enricher);
  }

  /**
   * Deliver alerts raised by {@link AlertEngine} to a channel this plugin owns (a chat webhook, a
   * ticketing API, an on-call integration).
   *
   * <p>The agent's implementation withdraws the channel when the plugin is unloaded or destroyed.
   * Channels are notified synchronously on the thread that evaluates the rule, so queue the work
   * rather than blocking on IO.
   *
   * @param channel the channel to add
   * @see AlertChannel
   * @since 1.0.0
   */
  default void registerAlertChannel(AlertChannel channel) {
    AlertEngine.addChannel(channel);
  }

  /**
   * Contribute an alert rule for a metric this plugin produces.
   *
   * <p>The newest rule with a given name wins, and the agent's implementation withdraws this one on
   * unload only if it is still the active rule for its name — a replacement registered later is left
   * untouched.
   *
   * @param rule the rule to add
   * @see AlertRule
   * @since 1.0.0
   */
  default void registerAlertRule(AlertRule rule) {
    AlertEngine.addRule(rule);
  }

  /**
   * Register a processor that governs every metric sample this plugin's {@link MetricSource}s
   * emit, before the agent renders them for a consumer.
   *
   * <p>Processors run on the scrape thread inside the collector, in {@link MetricProcessor#priority()}
   * order. Returning {@code null} drops the sample, returning a rebuilt {@link MetricPoint} changes
   * it (rename, relabel, revalue). A processor that throws is skipped and counted; the sample is
   * kept as it was. The agent's implementation withdraws the processor when the plugin is unloaded
   * or destroyed.
   *
   * @param processor the processor to add
   * @see MetricProcessor
   * @since 1.0.0
   */
  default void registerMetricProcessor(MetricProcessor processor) {
    MetricProcessors.register(processor);
  }

  /**
   * Register a transformer that governs every interceptor event this plugin (or any other) publishes,
   * before listeners, exporters and the event history see it.
   *
   * <p>Transformers run on the thread that published the event, in {@link
   * InterceptorEventTransformer#priority()} order. Returning {@code null} drops the event, returning
   * a modified {@code InterceptorEvent} changes it. A transformer that throws is skipped and counted;
   * the event is delivered unchanged. The agent's implementation withdraws the transformer when the
   * plugin is unloaded or destroyed.
   *
   * @param transformer the transformer to add
   * @see InterceptorEventTransformer
   * @since 1.0.0
   */
  default void registerEventTransformer(InterceptorEventTransformer transformer) {
    EventTransformers.register(transformer);
  }

  /**
   * Contribute a sampling strategy that decides which intercepted invocations are actually traced.
   *
   * <p>The strategy is registered under {@link
   * com.github.cc11001100.weavergirl.api.sampling.SamplingStrategy#name()} and made the active one, so
   * it takes effect immediately. The built-in load-shedding rate still runs first: a strategy only
   * sees invocations the agent has not already dropped to protect the host. It is called on the
   * application's thread for every remaining invocation, so it must be fast, thread-safe and must not
   * throw — a strategy that throws is bypassed and the invocation is kept.
   *
   * <p>The agent's implementation withdraws the strategy when the plugin is unloaded or destroyed, and
   * only when it is still the one registered under its name, so a replacement registered later is
   * left untouched. Withdrawing the active strategy falls back to the built-in adaptive sampling.
   *
   * @param strategy the strategy to add and activate
   * @see com.github.cc11001100.weavergirl.api.sampling.SamplingStrategy
   * @since 1.0.0
   */
  default void registerSamplingStrategy(
      com.github.cc11001100.weavergirl.api.sampling.SamplingStrategy strategy) {
    com.github.cc11001100.weavergirl.api.sampling.SamplingStrategyRegistry.register(strategy);
    if (strategy != null && strategy.name() != null) {
      com.github.cc11001100.weavergirl.api.sampling.SamplingStrategyRegistry.setActive(
          strategy.name());
    }
  }

  /**
   * Subscribe to interceptor events published through {@link InterceptorEventPublisher}.
   *
   * <p>The same listener instance is added to the dispatch list at most once, so registering it
   * again from this context does not deliver the event twice. Calling {@link
   * InterceptorEventPublisher#addListener} directly is unchanged and can still add the same
   * instance more than once. The agent's implementation withdraws the subscription when the plugin
   * is unloaded or destroyed. The default implementation only registers, which is all a test double
   * of this interface can do.
   *
   * <p>The listener runs on the thread that published the event. Do not block or do IO here. A
   * listener that throws is skipped; the other listeners and the exporters still receive the event.
   *
   * @param listener the subscriber to add
   * @see InterceptorEventListener
   * @since 1.0.0
   */
  default void registerEventListener(InterceptorEventListener listener) {
    if (listener == null) {
      return;
    }
    InterceptorEventPublisher publisher = InterceptorEventPublisher.getInstance();
    for (InterceptorEventListener existing : publisher.getListeners()) {
      if (existing == listener) {
        return;
      }
    }
    publisher.addListener(listener);
  }

  /**
   * Register a probe for the instruction-level events no advice can express.
   *
   * <p>The interceptor registry reaches methods, constructors, fields, catch blocks and
   * introductions. An {@link InstructionProbe} reaches what happens <em>inside</em> one instruction:
   * a branch's outcome, a switch arm, an arithmetic result, a numeric conversion, an allocation, an
   * array access, a monitor, a constant, a local slot, an {@code athrow}, an {@code
   * invokedynamic} site.
   *
   * <p>The agent's implementation withdraws the probe when the plugin is unloaded or destroyed. The
   * default implementation does nothing, so a test double can call it safely; a probe only fires
   * when the agent's own context registered it.
   *
   * <p>A probe is woven into every class {@code wants} accepts, once per selected event. Keep
   * {@link InstructionProbe#wants} narrow and {@link InstructionProbe#events()} minimal.
   *
   * @param probe the probe to register
   * @see InstructionProbe
   * @since 1.0.0
   */
  default void registerInstructionProbe(InstructionProbe probe) {
    // No-op by default: only the agent's context can weave. A test double that wants to observe
    // registrations overrides it or holds the probe itself.
  }

  /**
   * Install the taint store backend every woven advice go through: the in-memory, disk-backed or
   * shared-memory store a plugin brings with it.
   *
   * <p>{@code TaintBridge} (the bootstrap-shared taint object) routes its scope/tag/lookup calls
   * through this backend, so a plugin that needs to compress, persist or share the taint data can
   * replace the store as a whole. The contract is the bridge's per-thread scope stack (see
   * {@code TaintBridge.TaintStore}); {@code null} restores the bridge's own store.
   *
   * <p>The agent withdraws the backend when the plugin is unloaded or destroyed, restoring the
   * default, so two plugins never both own the store. Register one backend per process: the
   * <em>first</em> plugin that registers wins and a later one is refused with a warning.</p>
   *
   * @param store the backend, or null to restore the bridge's own
   * @since 1.2.0
   */
  default void registerTaintStore(
      com.github.cc11001100.weavergirl.api.taint.TaintBridge.TaintStore store) {
    // No-op by default: only the agent's context can install a process-wide store.
  }

  /**
   * Register a taint sink check the base weaves into a method's own body.
   *
   * <p>{@link #registerInstructionProbe(InstructionProbe)} observes events; a {@link SinkSensor}
   * <em>acts</em> on them: the base weaves one {@code Taint.sink(kind, value)} call per declared
   * target, so a sink that must run before its method body (a flushing writer, a connecting URL)
   * reaches the base's finding pipeline without a hand-written {@code ClassFileTransformer}.
   *
   * <p>The agent withdraws the sink when the plugin is unloaded or destroyed. The default does
   * nothing, so a test double can call it safely.
   *
   * @param sensor the sink to weave
   * @see SinkSensor
   * @since 1.0.0
   */
  default void registerSinkSensor(SinkSensor sensor) {
    // No-op by default: only the agent's context can weave.
  }

  /**
   * Register a sink check at a call site: the arguments the application passes to a callee it does
   * not own.
   *
   * <p>{@link #registerSinkSensor(SinkSensor)} checks a method the base can weave;
   * {@link CallSiteSensor} checks the <em>caller</em>, which is what makes a JDK or library
   * callee's arguments visible without touching its class.
   *
   * <p>The agent withdraws the sensor when the plugin is unloaded or destroyed.
   *
   * @param sensor the call-site sink to weave
   * @see CallSiteSensor
   * @since 1.0.0
   */
  default void registerCallSiteSensor(CallSiteSensor sensor) {
    // No-op by default: only the agent's context can weave.
  }

  /**
   * Register a listener for the class-level dependency reports the agent computes from class files.
   *
   * <p>The report is computed from the bytes as a class is defined, without loading it or weaving
   * anything, and covers the header, descriptors, call and field owners, constants and catch types.
   * Use it for reachability ("which classes can reach this sink") rather than for per-call events;
   * per-call observation is {@link #registerInstructionProbe(InstructionProbe)}.
   *
   * <p>The agent's implementation withdraws the listener when the plugin is unloaded or destroyed.
   * The default implementation does nothing.
   *
   * @param listener the listener to register
   * @see ClassDependencyListener
   * @since 1.0.0
   */
  default void registerClassDependencyListener(ClassDependencyListener listener) {
    // No-op by default: only the agent's context can scan class files.
  }

  /**
   * Export interceptor events to a backend this plugin owns.
   *
   * <p>Unlike {@link ExporterRegistry#register}, which leaves the exporter idle until {@link
   * ExporterRegistry#activate}, registering here makes it receive events immediately. The agent's
   * implementation withdraws it on unload only when this instance is still the one registered under
   * its name, so a replacement registered later keeps receiving events. The default implementation
   * registers and activates on {@link ExporterRegistry}, which is all a test double can do.
   *
   * <p>Called on the thread that published the event. An exporter that throws is skipped and does
   * not stop the others, or fail the publish.
   *
   * @param exporter the exporter to register and activate
   * @see DataExporter
   * @since 1.0.0
   */
  default void registerDataExporter(DataExporter exporter) {
    if (exporter == null || exporter.name() == null) {
      return;
    }
    ExporterRegistry.register(exporter);
    ExporterRegistry.activate(exporter.name());
  }

  /**
   * Contribute a named decision pipeline to the AI base, so a judgement this plugin produces is
   * reachable from anywhere in the process.
   *
   * <p>A pipeline is the JEV-style decision model: engines tried in order, a deterministic floor
   * last. Registering one here makes it reachable through {@code
   * com.github.cc11001100.weavergirl.api.ai.AiServices#evaluate(String,
   * com.github.cc11001100.weavergirl.api.ai.decision.Subject)}; the agent's implementation
   * withdraws it when the plugin is unloaded or destroyed, and only when it is still the instance
   * registered under that name.
   *
   * <p>The default implementation registers directly on the AI facade, which is all a test double
   * can do.
   *
   * @param name the pipeline name callers use to select it
   * @param pipeline the pipeline to register
   * @since 1.2.0
   */
  default void registerAiDecisionPipeline(
      String name, com.github.cc11001100.weavergirl.api.ai.decision.DecisionPipeline pipeline) {
    com.github.cc11001100.weavergirl.api.ai.AiServices.register(name, pipeline);
  }

  /**
   * Contribute an AI decision engine this plugin owns, so its judgement is attempted before the
   * default deterministic floor.
   *
   * <p>This is the additive form: a plugin that has one generator (a model-backed engine, or a
   * deterministic rule set of its own) does not replace the default pipeline, so several plugins
   * can extend the same one. Engines are tried in priority order; a plugin engine should report
   * {@code available()==false} when it cannot answer, so the default floor still decides.
   *
   * <p>The agent's implementation withdraws the engine when the plugin is unloaded or destroyed.
   * The default implementation does nothing, so a test double can call this safely.
   *
   * @param engine the engine to add
   * @see com.github.cc11001100.weavergirl.api.ai.decision.DecisionEngine
   * @since 1.2.0
   */
  default void registerAiDecisionEngine(
      com.github.cc11001100.weavergirl.api.ai.decision.DecisionEngine engine) {
    // No-op by default: only the agent's context can extend the process-wide pipeline.
  }

  /**
   * Contribute an AI decision engine under a name, replacing an earlier engine of the same name.
   *
   * <p>A plugin that hands the same model-backed engine a different system prompt per domain
   * (triage, hook review, runbook selection) needs several instances; this is the named form.
   * The agent's implementation withdraws the engine on unload, only when it is still the one
   * registered under the name.
   *
   * <p>The default implementation does nothing, so a test double can call this safely.
   *
   * @param name the engine name callers and the snapshot use
   * @param engine the engine to add
   * @since 1.2.0
   */
  default void registerAiDecisionEngine(
      String name, com.github.cc11001100.weavergirl.api.ai.decision.DecisionEngine engine) {
    // No-op by default: only the agent's context can extend the process-wide pipeline.
  }

  /**
   * Contribute a deterministic rule set to the default decision pipeline, so the default judgement
   * understands this plugin's subject domain.
   *
   * <p>This is the JEV half a product most often supplies: its own signals and weights, with no
   * model call, so it always decides. A later registration replaces an earlier one under the same
   * name; the agent withdraws it on unload only when it is still the registered instance.
   *
   * @param name the engine name
   * @param baseScore the score before any rule fires
   * @param confirmedAt the score at or above which the verdict is CONFIRMED
   * @param suspiciousAt the score at or above which the verdict is SUSPICIOUS
   * @param rules the rules, or null for none
   * @see com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine
   * @since 1.2.0
   */
  default void registerAiSignalRules(
      String name,
      double baseScore,
      double confirmedAt,
      double suspiciousAt,
      java.util.List<com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine.SignalRule>
          rules) {
    // No-op by default: only the agent's context can extend the process-wide pipeline.
  }

  /**
   * Whether {@code className} can be seen from {@code classLoader} without loading it.
   *
   * <p>A plugin decides from this whether the library it instruments is on the classpath. Loading the class
   * to find out would define it before the transformer is installed, so the interceptor registered for it
   * would never be woven in. Presence is decided from the class file being visible as a resource.
   *
   * <p>Default implementation looks through {@code classLoader}, then the context loader, then the loader
   * that defined this interface. An agent supplies the loader its plugins were loaded by, which is the one
   * that can see both the agent and the application.
   *
   * @param classLoader the loader to look through, or null to look only through the context and system loaders
   * @param className a fully-qualified class name, for example {@code "io.grpc.Server"}
   * @return true when the class file is visible
   * @since 1.0.0
   */
  default boolean classPresent(ClassLoader classLoader, String className) {
    if (className == null || className.isEmpty()) {
      return false;
    }
    String resource = className.replace('.', '/') + ".class";
    // The loader that defined the plugin is child-first and only carries the agent, so the library it
    // instruments is visible through its parent — the application loader — and not through it. Walk the
    // whole chain. A loader is only asked once; a child-first loader delegates getResource to its parent
    // anyway, and asking twice would report the same class twice.
    java.util.Set<ClassLoader> seen = new java.util.HashSet<ClassLoader>();
    for (ClassLoader current = classLoader; current != null; current = current.getParent()) {
      if (seen.add(current) && current.getResource(resource) != null) {
        return true;
      }
    }
    ClassLoader context = Thread.currentThread().getContextClassLoader();
    if (context != null && seen.add(context) && context.getResource(resource) != null) {
      return true;
    }
    ClassLoader api = PluginContext.class.getClassLoader();
    if (api != null && seen.add(api) && api.getResource(resource) != null) {
      return true;
    }
    // No loader can see it. That is expected, not conclusive: in a Spring Boot executable jar the
    // application and every framework jar sit inside the launcher jar, which only Spring Boot's own
    // loader can open — and that loader does not exist yet when the agent runs from premain. Fall
    // back to the launch class path, where the nested jars are indexed directly.
    return ApplicationClasspath.present(className);
  }

  /**
   * Returns the plugin's own name (same as {@link WeaverPlugin#name()}).
   *
   * <p>This is useful for scoping configuration keys or logging messages with the plugin identity.
   *
   * @return the plugin name, never null
   */
  String getPluginName();

  /**
   * Get a configuration value as a long, with validation. If the value cannot be parsed, logs a
   * warning and returns the default.
   *
   * @param key the configuration key
   * @param defaultValue the value to return if the key is not set or invalid
   * @return the parsed long value, or defaultValue if invalid or missing
   */
  default long getConfigLong(String key, long defaultValue) {
    String value = getConfig(key);
    if (value == null) return defaultValue;
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException e) {
      System.err.println(
          "[weaver-girl] WARNING: Invalid config '"
              + key
              + "="
              + value
              + "' for plugin '"
              + getPluginName()
              + "': expected integer, using default "
              + defaultValue);
      return defaultValue;
    }
  }

  /**
   * Get a configuration value as an int, with validation. If the value cannot be parsed, logs a
   * warning and returns the default.
   *
   * @param key the configuration key
   * @param defaultValue the value to return if the key is not set or invalid
   * @return the parsed int value, or defaultValue if invalid or missing
   */
  default int getConfigInt(String key, int defaultValue) {
    return (int) getConfigLong(key, defaultValue);
  }

  /**
   * Get a configuration value as a boolean, with validation. Accepts "true"/"false"
   * (case-insensitive). Invalid values log a warning and return the default.
   *
   * @param key the configuration key
   * @param defaultValue the value to return if the key is not set or invalid
   * @return the parsed boolean value, or defaultValue if invalid or missing
   */
  default boolean getConfigBoolean(String key, boolean defaultValue) {
    String value = getConfig(key);
    if (value == null) return defaultValue;
    if ("true".equalsIgnoreCase(value)) return true;
    if ("false".equalsIgnoreCase(value)) return false;
    System.err.println(
        "[weaver-girl] WARNING: Invalid config '"
            + key
            + "="
            + value
            + "' for plugin '"
            + getPluginName()
            + "': expected true/false, using default "
            + defaultValue);
    return defaultValue;
  }

  /**
   * Get a configuration value, validating it against a set of allowed values. If the value is not
   * in the allowed set, logs a warning and returns the default.
   *
   * @param key the configuration key
   * @param defaultValue the value to return if the key is not set or invalid
   * @param allowedValues the set of valid values
   * @return the config value, or defaultValue if invalid or missing
   */
  /**
   * The instrumentation handle, for a plugin that has to weave classes the declarative registry
   * cannot reach.
   *
   * <p>Most products never need this: {@link com.github.cc11001100.weavergirl.api.registry
   * .InterceptorRegistry} covers methods, constructors, fields, catch blocks, static initializers
   * and introductions. It is here for the escape-hatch cases — a {@code ClassFileTransformer} of the
   * product's own, bytecode the base has no matcher for, or retransformation of classes loaded
   * before attach. See {@link InstrumentationHandle} for the rules and limits.
   *
   * <p><b>Experimental.</b> This is the raw escape hatch — it hands out {@code
   * java.lang.instrument} and lets a plugin define bytes outside the declarative model. The handle
   * is here to stay, but the exact weaving rules may tighten in a later minor release; prefer the
   * pointcut API wherever it can express what you need.
   *
   * <p>The default implementation returns {@code null}: a test double of this interface, and any
   * host that attaches without an {@code Instrumentation}, has no handle to give. The agent's
   * implementation returns the real one.
   *
   * @return the handle, or null when the agent has none
   * @since 1.0.0
   */
  default java.lang.instrument.Instrumentation getInstrumentation() {
    return null;
  }

  /**
   * Register a class file transformer whose lifecycle the agent manages.
   *
   * <p>The transformer is withdrawn when this plugin is disabled, unloaded or destroyed, and it
   * never sees the agent's own classes. See {@link InstrumentationHandle} for the rules a
   * transformer has to follow.
   *
   * <p>Implementations must throw {@link IllegalStateException} when {@link #getInstrumentation()}
   * returned {@code null}. The default implementation does exactly that, so a plugin written against
   * this method fails loudly instead of assuming the transformer ran.
   *
   * @param transformer the product's transformer
   * @return a handle to retransform and to withdraw early
   * @since 1.0.0
   */
  default InstrumentationHandle.Retransformation registerTransformer(
      java.lang.instrument.ClassFileTransformer transformer) {
    throw new IllegalStateException(
        "Plugin '"
            + getPluginName()
            + "' cannot register a ClassFileTransformer: the agent has no Instrumentation handle");
  }

  /**
   * Answers "would this pointcut expression weave any of these classes?" without loading them.
   *
   * <p>The question a plugin author actually asks when a hook silently does nothing is the one the
   * engine answers internally per class: does the registry's current definition set select this
   * class, and which methods of it? Until this method existed, answering it meant either loading
   * the class and observing (a side effect, and impossible for a type that is not on the path yet)
   * or re-implementing the engine's matching rules in a separate tool. This is the engine's own
   * answer, computed from class files opened as resources and never defined.
   *
   * <p>The result distinguishes three answers that used to look the same from outside: nothing
   * selects the class, the class cannot be rewritten by this agent at all (a JDK internal, the
   * agent's own packages), and the class file could not be read. It also flags the parts of the
   * selection that are decided per call ({@code args()}, {@code target()}, {@code if()}, …) and
   * the parts that need the loaded type (a class-level annotation): those widen the answer instead
   * of narrowing it, because reporting them as "no match" is the silent failure this exists to
   * expose.
   *
   * <p>The default implementation returns {@link
   * com.github.cc11001100.weavergirl.api.pointcut.PointcutPreviewResult#unsupported(String)}, so a
   * test double and a host without an engine keep working. The agent's context answers for real.
   *
   * @param expression a pointcut expression, as {@code PointcutParser} accepts it
   * @param classNames the dotted names to test; the caller supplies them, since discovery over a
   *     whole class path is a different question
   * @param classLoader the loader to read class files from, or null for the context loader
   * @return the engine's answer, never null
   * @since 1.2.0
   */
  default com.github.cc11001100.weavergirl.api.pointcut.PointcutPreviewResult previewPointcut(
      String expression, java.util.List<String> classNames, ClassLoader classLoader) {
    return com.github.cc11001100.weavergirl.api.pointcut.PointcutPreviewResult.unsupported(
        expression);
  }

  default String getConfigEnum(String key, String defaultValue, String... allowedValues) {
    String value = getConfig(key);
    if (value == null) return defaultValue;
    for (String allowed : allowedValues) {
      if (allowed.equalsIgnoreCase(value)) return allowed;
    }
    StringBuilder allowedList = new StringBuilder();
    for (int i = 0; i < allowedValues.length; i++) {
      if (i > 0) allowedList.append(", ");
      allowedList.append(allowedValues[i]);
    }
    System.err.println(
        "[weaver-girl] WARNING: Invalid config '"
            + key
            + "="
            + value
            + "' for plugin '"
            + getPluginName()
            + "': expected one of ["
            + allowedList
            + "], using default "
            + defaultValue);
    return defaultValue;
  }
}
