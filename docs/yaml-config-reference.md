# YAML Configuration Reference

Complete reference for weaver-girl agent YAML configuration.

## File Location

Pass the config file path to the agent:

```bash
java -javaagent:weaver-girl-agent.jar=config=/path/to/weaver.yml -jar your-app.jar
```

## Agent-Level Settings

All agent-level settings are optional. Defaults are shown below.

> **Sampling and circuit-breaker keys are read from agent arguments, not from this file.**
> `samplingThreshold`, `circuitBreakerFailures`, `circuitBreakerCooldown` and `logLevel` are
> parsed into the YAML model but nothing in the engine consumes them; the live keys are the
> agent-argument names shown in the next section (and they now take effect, including at runtime
> through the dynamic config). Setting the YAML spellings has no effect.
>
> `alertRules` is **not** one of those keys: it is consumed from this file at startup (see
> [Alert rules](#alert-rules--consumed-from-the-yaml-file)).

```yaml
maxTransformations: 10000        # max classes to transform (increase for large apps)

# Scope control
excludedClasses:                 # class name patterns to exclude (regex)
  - "com.example.internal.*"
onlyInterceptPackages:           # only intercept classes in these packages
  - "com.myapp"

# Plugin control. A disabled capability's jar is never loaded.
disabledPlugins:                 # built-in plugins to skip (by name)
  - servlet
  - kafka
# enabledPlugins:                # if set, ONLY these are loaded (ignores disabledPlugins)
#   - jdbc
```

### Runtime settings that do work — agent arguments

```bash
# comma-separated key=value pairs after the agent jar path
java -javaagent:weaver-girl-agent.jar=\
samplingRate=1,samplingMaxRate=100,circuitBreakerThreshold=5,circuitBreakerCooldownMs=60000 \
-jar your-app.jar
```

| Agent argument | Meaning | Default |
|---|---|---|
| `samplingRate` | Sample 1 in N invocations (1 = sample all) | `1` |
| `samplingMaxRate` | Highest rate adaptive sampling may reach | `100` |
| `circuitBreakerThreshold` | Consecutive failures before an interceptor is disabled | `5` |
| `circuitBreakerCooldownMs` | Cooldown before retry | `60000` |
| `adaptiveSampling` | Raise the sampling rate when the invocation rate exceeds `samplingThreshold`; `false` starts no monitor thread | `true` |
| `samplingCheckIntervalSeconds` | How often the sampling monitor re-evaluates the rate | `5` |
| `stateFile` | Directory for periodic agent-state snapshots (a final one is written on shutdown). Unset means no snapshot thread | unset |
| `statePersistIntervalMs` | Snapshot interval | `60000` |
| `emergencyDisable=true` | Start with interception disabled | off |
| `maxTransformations` | Max classes to transform | `10000` |
| `telemetry` | Record per-callback timing and per-hook metrics. `false` removes the largest per-call cost | `true` |
| `returnSnapshot` | Build a `ReturnSnapshot` on each successful return | `true` |
| `mdc` | Bridge ThreadContext (`traceId`/`spanId`/`tenantId`) into SLF4J MDC around each call | `true` |
| `pluginMetrics` | Write the plugin-level metrics mirror in addition to the per-hook metrics | `true` |
| `circuitBreaker` | Consult and feed the per-hook breaker. `false` means a failing hook is never skipped | `true` |
| `endpointBindAddress` | Bind address for the metrics/health/diagnostics/management endpoints | `127.0.0.1` |
| `endpointMaxThreads` | Request-thread ceiling per endpoint server | `16` |
| `endpointAuthToken` | Bearer token every endpoint requires (management API, health, metrics, diagnostics); empty means no authentication | unset |

The five boolean switches above can also be written as top-level YAML keys of the same name, or
flipped with the equivalent system property (`-Dweavergirl.<name>.enabled=false`). A system
property always wins, so an operator overriding a YAML file from the command line is not undone by
the file. **These switches change only what the agent records, never whether interception happens**;
with all of them off a matched call went from ~335 ns to ~88 ns on the reference machine. See
[docs/observability.md](observability.md) §4.2.4a for the measured cost of each.

The endpoint defaults are loopback-only because the endpoints have no authentication: anyone who
can reach the port can read `/events`, `/traces`, `/audit`, flip the global interception
switch with `POST /agent/interception`, and detach the agent with `POST /agent/uninstall`. Set
`endpointBindAddress=0.0.0.0` only behind a firewall or a proxy, and set `endpointAuthToken` when
you do.

`POST /agent/uninstall` is the detach path: it unweaves (restores woven classes to their original
bytecode), tears the engine down and closes the endpoints, without a process restart. It answers
`202` and is one-way — the endpoints disappear, and a later attach starts fresh.

Opt into hot reload by adding `watch=true` to the same argument list:

```bash
java -javaagent:weaver-girl-agent.jar=config=/path/to/weaver.yml,watch=true -jar your-app.jar
```

### Alert rules — consumed from the YAML file

`alertRules` is read from this file at startup and **is consumed**: the rules are registered into
the process-wide alert engine, which is the same object `/alerts` renders and
`PluginContext.registerAlertRule` writes to. A rule declared here fires without any extra code.

```yaml
alertRules:
  - name: high-error-rate          # unique identifier, required
    type: high_error_rate          # a label only; the metric decides what is measured
    metric: error_rate             # error_rate | duration_ms | circuit_state
    operator: gt                   # gt | gte | lt | lte | eq
    threshold: 0.1                 # 0..1 for error_rate, milliseconds for duration_ms
    severity: critical             # info | warning | critical (free-form label)
    message: "callbacks are failing"   # optional; a generic one is generated otherwise
    windowMs: 60000
  - name: slow-hook
    type: slow_call
    metric: duration_ms
    operator: gt
    threshold: 200
    severity: warning
  - name: breaker-open
    type: circuit_open
    metric: circuit_state
    operator: gt
    threshold: 0
    severity: critical
# Neither of the next two is required; a launch without them keeps the old behaviour
# (alerts land in the history and are visible on /alerts, nothing is pushed anywhere).
alertLog: true                                       # also log each alert at WARN
alertWebhook: "https://hooks.example.com/weaver"     # also POST the alert as JSON
alertEvaluationIntervalSeconds: 30                   # how often the rules are evaluated
alertRefireSeconds: 300                              # a condition that stays true re-alerts this often
```

| Field | Meaning | Default |
|---|---|---|
| `name` | Rule identifier; the name `/alerts` prints. Required | — |
| `metric` | What the rule watches. Required; see the metric table below | — |
| `type` | Free label (`high_error_rate`, `slow_call`, `circuit_open`, `custom`); kept in the rule for tooling | `custom` |
| `operator` | `gt` / `gte` / `lt` / `lte` / `eq` — comparison symbols (`>=`, `=>`) are not accepted and the rule then never fires | `gt` |
| `threshold` | The value the operator compares against | `0` |
| `windowMs` | The documented evaluation window for the rule | `60000` |
| `severity` | Free-form label (`info` / `warning` / `critical` by convention) | `warning` |
| `message` | Alert message; a generic `<metric> <operator> <threshold>` is generated when absent | — |
| `enabled` | `false` keeps the rule in the file without registering it | `true` |

The metrics the agent measures for you (the evaluator runs only when at least one rule is
configured, so a launch with no `alertRules` starts no thread and pays nothing):

| Metric | Value | Not evaluated when |
|---|---|---|
| `error_rate` | failing callbacks / callbacks in the window, `0.0`–`1.0` | no callback ran in the window |
| `duration_ms` | the slowest callback in the window, milliseconds (a "slow call" is ≥ 50 ms; `-Dweavergirl.hook.slowThresholdNanos` retunes it) | no slow call in the window |
| `circuit_state` | how many circuit breakers are OPEN right now | never |

A metric name outside that table is still accepted (a plugin may call `evaluate` itself), but the
agent's own timer will not produce values for it.

`alertLog` and `alertWebhook` are scalar launch options, so they can be written at the top level of
this file **or** after the agent jar as `alertLog=true,alertWebhook=https://…`; both land in the
same option map and open the same channels. With both off (the default) the process keeps its alert
history and notifies nobody. The channels are opened independently of `alertRules`: a plugin that
registers its own rule through `PluginContext.registerAlertRule` still reaches a configured webhook.
The full URL is never logged (webhook URLs commonly carry a token in their path); only the
`scheme://host` is.

### disabledPlugins — Built-in Plugin Names

| Plugin Name | Target Framework |
|-------------|-----------------|
| `servlet` | javax.servlet / Jakarta Servlet |
| `spring` | Spring Framework (@Controller, @Service, etc.) |
| `jdbc` | java.sql (JDBC drivers) |
| `redis` | Jedis / Lettuce Redis clients |
| `httpclient` | Apache HttpClient / HttpURLConnection |
| `grpc` | gRPC (io.grpc) |
| `kafka` | Apache Kafka (producer/consumer) |
| `mongo` | MongoDB Java Driver |
| `method-timing` | Method execution timing |
| `trace-correlation` | Cross-service trace ID propagation |
| `exception-monitor` | Exception monitoring and tracking |
| `logging` | Log-to-trace correlation: `traceId`/`spanId` in SLF4J MDC and Log4j2 `ThreadContext` |

The names in this table are the values returned by `WeaverPlugin.name()` in the corresponding plugin module, and they are what `disabledPlugins` / `enabledPlugins` / `depends()` match. The bundled plugin set is much larger than the table (about 120 modules); the module directory name and the plugin name usually agree but not always (`weaver-girl-plugin-timing` is `method-timing`, `weaver-girl-plugin-exception` is `exception-monitor`). Read `name()` rather than guessing from the artifact id.

## Interceptor Definitions

Define custom interceptors via YAML. Advice classes must implement
`com.github.cc11001100.weavergirl.api.interceptor.Interceptor`.

### Class Matching

| Field | Type | Description |
|-------|------|-------------|
| `className` | exact string | Exact fully-qualified class name (e.g., `com.example.UserService`) |
| `classPattern` | regex | Regex pattern for class name (e.g., `com\.example\..*Service`) |
| `classAnnotation` | exact string | Match classes with this annotation (e.g., `org.springframework.web.bind.annotation.RestController`) |
| `superClass` | exact string | Match classes that extend this superclass |
| `interfaceName` | exact string | Match classes that implement this interface |

**Note:** `className` uses exact match. `classPattern` uses Java regex. Do NOT use glob patterns like `com.example.*Service` — use `com\.example\..*Service` instead.

### Method Matching

| Field | Type | Description |
|-------|------|-------------|
| `method` | exact string | Exact method name. Omit it (or set `methodPattern: ".*"`) to match every method — `"*"` is a literal name and matches nothing. |
| `methodPattern` | regex | Regex pattern for method name |
| `methodAnnotation` | FQN | Match methods carrying this annotation |
| `methodSignature` | `name(param1,param2)` | Match name and parameter types together |
| `pointcut` | pointcut expression | Full expression, e.g. `execution(* com.example..*(..))` or `cflow(...)` |

### Advice Callbacks

| Field | Description |
|-------|-------------|
| `before` | Fully-qualified class name implementing `Interceptor.before()` — called before method execution |
| `after` | Fully-qualified class name implementing `Interceptor.after()` — called after method execution |
| `around` | Fully-qualified class name implementing both `before()` and `after()` — called on both entry and exit |

### Priority

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `priority` | integer | 0 | Lower value = higher priority. Interceptors are invoked in priority order. |

### Examples

```yaml
interceptors:
  # Example 1: Intercept a specific method on a specific class
  - className: com.example.UserService
    method: createUser
    before: com.example.interceptor.AuditBeforeAdvice

  # Example 2: Intercept all methods matching a regex pattern
  - classPattern: com\.example\..*Service
    methodPattern: ^(find|get|query).*
    after: com.example.interceptor.QueryTimingAdvice

  # Example 3: Intercept all methods on annotated classes
  # (omit `method`, or use `methodPattern: ".*"` — `method: "*"` is a literal name)
  - classAnnotation: org.springframework.web.bind.annotation.RestController
    methodPattern: ".*"
    around: com.example.interceptor.ApiMonitoringAdvice

  # Example 4: With priority ordering
  - className: com.example.PaymentService
    method: process
    before: com.example.interceptor.AuthCheckAdvice
    priority: 1
  - className: com.example.PaymentService
    method: process
    after: com.example.interceptor.AuditLogAdvice
    priority: 10
```

## Plugin-Specific Configuration

Every plugin reads its settings through `PluginContext`, so the same key can be supplied in
several places. The lookup order, first match wins:

1. system property `weavergirl.plugin.<plugin-name>.<key>`
2. YAML `plugins.<plugin-name>.<key>`
3. plain system property `<key>`
4. agent arguments (`-javaagent:...=config=...,<key>=<value>`) and top-level YAML keys
5. the default passed by the plugin

A YAML section is just a shorthand for the namespaced keys: `plugins.jdbc.logSql` is delivered to
the plugin named `jdbc` as `logSql`. Agent arguments of the form `plugins.jdbc.logSql=true` are
also accepted and win over the YAML file.

```yaml
plugins:
  # JDBC Plugin
  jdbc:
    slowQueryThreshold: 1000    # ms; log queries slower than this
    logSql: true                # log SQL statements
    maxSqlLength: 500           # truncate SQL longer than this

  # Redis Plugin
  redis:
    slowCommandThreshold: 100   # ms; log commands slower than this
    logKeys: true               # log Redis keys
    maxKeyLength: 200           # truncate keys longer than this

  # Kafka Plugin
  kafka:
    slowThreshold: 500          # ms; log operations slower than this
    logTopic: true              # log Kafka topics

  # Servlet Plugin
  servlet:
    slowRequestThreshold: 2000  # ms; log requests slower than this
    logUri: true                # log request URIs

  # MethodTiming Plugin (name() is "method-timing", not "timing")
  method-timing:
    slowThreshold: 100          # ms; log methods slower than this

  # Logging Plugin
  logging:
    mdcKeys: traceId,spanId,method  # context keys mirrored into MDC / Log4j2 ThreadContext
    baggageKeys: ""                 # extra ThreadContext keys to mirror as well (comma-separated)
    enabled: true                   # false = register nothing

  # ExceptionMonitor Plugin (name() is "exception-monitor")
  exception-monitor:
    maxStackTraceLength: 1000   # truncate stack traces longer than this

  # HttpClient Plugin
  httpclient:
    slowThreshold: 2000         # ms; log requests slower than this
    logUrl: true                # log request URLs

  # gRPC Plugin
  grpc:
    slowThreshold: 1000         # ms; log calls slower than this

  # MongoDB Plugin
  mongo:
    slowThreshold: 1000         # ms; log operations slower than this

  # TraceCorrelation Plugin
  trace-correlation:
    headerName: X-Trace-Id      # HTTP header for trace ID propagation

  # Spring Plugin
  spring:
    slowThreshold: 500          # ms; log bean method calls slower than this
```

### Capability options at the top level

Runtime capabilities (`metrics-port`, `management-api`, `jmx`, `span-export`, `plugin-watcher`,
...) are configured with plain scalar keys, exactly as they would be passed as agent arguments.
Any top-level key that is not an agent setting listed above is handed to the plugins; nested maps
are not, so a capability option is always a scalar.

```yaml
metricsPort: 9400
apiPort: 9402
watch: true                  # hot reload

# Trace export (otlpEndpoint is the historical alias of otlpTracesEndpoint)
otlpTracesEndpoint: http://collector:4318/v1/traces
otlpEndpoint: http://collector:4318/v1/traces   # deprecated alias
otlpHeaders: "Authorization=Bearer token;X-Tenant=acme"

# OTLP resource attributes: distinguish services in one collector
serviceName: orders-api
serviceVersion: 2.1.0
deploymentEnvironment: prod

# Interception events as OTLP log records (separate endpoint from traces)
otlpLogsEndpoint: http://collector:4318/v1/logs
otlpTimeoutMs: 1000

# AI-native control (off unless aiEnabled is true). Any OpenAI-compatible chat endpoint works.
aiEnabled: true
aiEndpoint: https://api.openai.com/v1/chat/completions
aiApiKey: ${secret}           # read from config; never logged, never echoed
aiModel: gpt-4o-mini
aiTimeoutMs: 20000

# A local cap and a breaker in front of a paid endpoint. A refused call never reaches the provider.
aiRateLimit: 60               # calls per window; 0 or unset is unlimited
aiRateWindowMs: 60000         # the window length (default 1000)
aiBreakerFailures: 5          # consecutive failures that open the breaker; 0 disables it
aiBreakerCooldownMs: 60000    # how long the breaker stays open (default 60000)

# Optional. A decision-model-only deployment needs no credentials and no endpoint.
aiDecisionEnabled: true       # decide with a rule pack when no model is configured
aiPropagateContext: true      # carry the request's trace onto the AI worker (default true)
aiDecisionCacheMs: 600000     # cache the default judgement per subject; 0 disables

# A declarative rule pack: the deterministic half of the decision model, configured as data.
# It replaces the generic floor, and triage can run it before the model (no credentials required).
aiRuleSet: '{"name":"floor","baseScore":0,"confirmedAt":0.7,"suspiciousAt":0.4,
             "rules":[{"weight":0.4,"signal":"taint.sink","equals":true,"reason":"reaches a sink"}]}'

# AI governance (its own capability jar; each switch is off by default).
aiReviewHooks: true           # judge a model-proposed hook before it is registered
aiTriage: true                # judge incident events into ai-decision events
aiTriageEvents: iast-finding,slow-query,http-request
aiTriageRules: '{"name":"triage-pack","confirmedAt":0.5,"suspiciousAt":0.2,"deferWhenNoSignal":true,
                 "rules":[{"weight":0.6,"signal":"durationMs","numericAtLeast":1000,"reason":"slow"}]}'
```

### AI-native control

The `ai-control` capability turns a natural-language instruction into a Hook rule (or a
management operation) and applies it through the agent's own registry:

```
curl -X POST http://127.0.0.1:9402/ai/command \
  -d '{"instruction":"watch every method of com.example ..Controller"}'
```

The configured model is asked to pick **one** action from a fixed vocabulary (`ADD_HOOK`,
`ADD_FIELD_HOOK`, `ADD_CATCH_HOOK`, `REMOVE_HOOK`, `LIST_HOOKS`, `STATUS`) and return a strict
JSON object. The base parses the pointcut with its own `PointcutParser` and any pointcut it cannot
parse is refused; the model never supplies code. The endpoint answers `503` when the capability is
off, `400` when the action is refused (with the reason in the body), and `200` with the applied
result.

The API key is sent only as a bearer header to the configured endpoint. It is never written to a
log line, an exception message, or a response; a failed call reports the endpoint host and HTTP
status only. The endpoint itself inherits the management API's bind address and optional
`endpointAuthToken`.

### The AI bases, shared by every feature

The capability above installs two process-wide bases into `AiServices` (API module, parent-first),
so an interceptor, a span processor, a sampling strategy or an alert channel uses AI without
constructing a client and without depending on the plugin:

- **the model** — `AiServices.chat(...)` blocks for a management path; `AiServices.chatAsync(...)`
  never blocks and reports a reply or a failure. `AiServices.modelName()` is the model for an
  audit line, never a credential.
- **the decision model** — `AiServices.evaluate(subject)` runs a pipeline of engines (a model
  first, a deterministic `SignalRuleEngine` floor last) and answers one `Decision` (verdict,
  confidence, actionable, rationale, remediation, engine). `AiServices.evaluateAsync(...)` runs it
  on a bounded daemon pool. With nothing installed every call degrades to null/false, so a hook
  that calls it is never broken by AI being off.

The convenience layer `AiSupport` reduces the common shapes to one call: `isConfirmed(subject)`,
`verdictOf(subject)`, `judgeAndPublish(plugin, subject)` (which publishes the judgement as one
`ai-decision` event on the public event bus). `GET /status` reports the AI state (`enabled`,
`available`, `model`, `pipeline`, `contributedEngines`, `queued`, `dropped`, `propagateContext`,
`modelCalls`) when the capability is loaded.

**Calling AI from a hook or from application code.** The facade is static and in the parent-first
API, so any class that can see `weaver-girl-api` can call it — a woven interceptor, a product class
compiled with `provided` scope, a span processor. Nothing has to be wired: the capability installs
the client, and every call degrades to `null`/`false` when nothing is installed. Two rules keep it
safe on the request path:

- use the `…Async` form (`evaluateAsync`, `judgeAndPublish`, `askAsync`); a synchronous `judge`/`ask`
  blocks on the model;
- an async judgement runs on the AI worker, which **carries the caller's trace** (`aiPropagateContext`,
  on by default) and is **skipped by every woven joint point**, so a model call that touches a class a
  product hooks cannot recurse back into AI.

**Runtime switch and cost.** `GET /ai/state` / `POST /ai/state {"enabled":true|false}` flip the
process-wide switch without unloading the capability: while off every model call and judgement
degrades (a `POST /ai/command` answers `503`). `AiServices.snapshot()` reports the per-requester
model-call ledger (`modelCalls`), so an operator can see who spends the quota.

### AI governance

The `ai-governance` capability (its own jar, off unless `aiReviewHooks` or `aiTriage` is true) applies
the bases where a governance decision has an authority:

- `aiReviewHooks=true` — every hook the model proposes through `POST /ai/command` is judged by a
  deterministic audit rule set **before** it enters the registry. A proposal that names the agent's
  own classes, the JDK core, or every method is refused with the rule's reason in the 400 body.
  No model credentials are needed for this half.
- `aiTriage=true` — events of the types in `aiTriageEvents` (and any type ending in `-error`) are
  judged off the application's thread and published as one `ai-decision` event, so a product's
  audit trail or chatOps digest sees a verdict without holding a callback.
- `aiTriageRules` — an optional rule pack triage evaluates first. A pack that decides keeps the
  model off the path (deterministic and free); a pack that defers (`deferWhenNoSignal`) falls
  through to the shared pipeline.

### Metering, caps and the audit trail

- **Caps.** `aiRateLimit` / `aiRateWindowMs` cap calls locally, `aiTokenBudget` caps tokens per
  window, and `aiBreakerFailures` / `aiBreakerCooldownMs` open a breaker after consecutive
  failures. A refused call is a non-retryable `LlmException` and never spends provider quota. The
  token budget reserves an estimate (~4 chars per token) before the call and settles it with the
  provider's reported usage, so one oversized prompt cannot spend the window.
- **Metering.** Each call records `ai.llm.duration.ms`, `ai.llm.prompt.tokens`,
  `ai.llm.completion.tokens` and, on failure, `ai.llm.call.failed` into the process-wide metric
  registry (visible at `GET /metrics` and to the Prometheus exporter). Usage is read from the
  provider's `usage` block; a reply without one produces no token samples.
- **The audit trail.** Every judgement through the facade is recorded in a bounded ring (200),
  exposed at `GET /ai/decisions`: requester, pipeline or rule pack, subject id and category (**never
  a payload**), verdict, confidence, engine and rationale. `GET /status` reports `recentDecisions`.

These merge into the same launch map as agent arguments, and an agent argument with the same key
wins. A map-valued top-level key that is not `plugins:` (or another structured agent setting) is
logged and ignored.

The full signal-by-signal reference (trace propagation, Prometheus metric catalog, OTLP payloads,
limitations) is in [observability.md](observability.md).

### Plugin directory

`plugins:` is also the agent's switch for loading plugin jars from a directory:

```yaml
plugins: /opt/weaver-girl/plugins
```

This is equivalent to `-javaagent:...=plugins=/opt/weaver-girl/plugins` and takes the collector
plugin path rather than the map form. A plugin loaded this way is loaded once; the agent does not
also preload the same directory into its own class loader.

## Hot Reload

Enable hot reload to automatically pick up config changes without restarting the JVM:

```bash
java -javaagent:weaver-girl-agent.jar=config=/path/to/weaver.yml,watch=true -jar your-app.jar
```

When the config file changes:
1. All YAML-defined interceptors are unregistered
2. The new config is loaded
3. New interceptors are registered
4. Already-loaded classes are retransformed if needed

**Debounce:** File change events are debounced by 2 seconds to prevent rapid reloads from editors that write temporary files.
