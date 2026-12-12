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
