# Compatibility matrix

> Status as of **2026-11-20**, agent `1.0.0-SNAPSHOT`. This page exists to make one distinction
> that the plugin list alone blurs: **what CI proves** versus **what is best-effort**.

Weaver-Girl ships 126 instrumentation plugins. Of those, the automated evidence is uneven, and
saying "supports Spring Boot 3.3" without a job behind it would be a claim the project cannot back.
So each row below states exactly what was executed and where, and everything not listed is marked
best-effort.

## How a plugin decides it applies

There is no per-library version metadata to derive a matrix from, and this page will not pretend
otherwise. A plugin declares one or more **fully-qualified class names** it instruments
(`WeaverPlugin.instrumentedLibrary()`), and the agent matches classes by name. Nothing in a plugin
records "tested against Spring 6.1.2" — a plugin POM depends only on `weaver-girl-api`, and its unit
tests assert the matcher strings, not a live framework.

Two consequences worth knowing before reading any row:

- **A framework upgrade can silently stop instrumentation** if a class name or method signature
  changes. That is why the last column matters more than the version column.
- **The plugin is inert when the library is absent.** Class-name matching means an unused plugin
  costs a class-name check and nothing else; a 126-plugin distribution does not need to be trimmed
  for correctness, only for startup time.

## JDK support — tested in CI

This is the only axis with exhaustive, per-version automation, and it is about the **agent
itself**, not any plugin.

| Agent JVM | How it is proven | Job |
|---|---|---|
| 8 | packaged agent attaches to a JDK-8 target; `/health`, `/ready`, `/stats`, `/metrics` asserted | `agent-smoke.yml` → `bare-attach` (matrix `8,11,17,21`) |
| 11 | same | `agent-smoke.yml` → `bare-attach` |
| 17 | same, plus the Jetty+H2 sample with the agent attached and interception asserted | `agent-smoke.yml` → `bare-attach`, `sample-attach` |
| 21 | same as 8/11 | `agent-smoke.yml` → `bare-attach` |
| Build JDK | 17 only; all main sources compile with `--release 8` | `ci.yml` → `build` (`17, 21`) |

`ci.yml`'s `compatibility-matrix` job also runs the packaged agent on 8/11/17/21, but it only
asserts the JVM starts — it is a smoke for "does `premain` crash", not for any plugin. The
`bare-attach` job is the stronger one.

The container image is `eclipse-temurin:8-jre`.

### Multi-vendor coverage (added 2026-11-29)

A version matrix over one distribution does not prove a hook base works on the JVMs it will
actually meet. `scripts/vendor-matrix.sh` discovers every JDK on the machine (SDKMAN and
`/usr/lib/jvm`), reports each by `java.vendor`, and runs the same attach+intercept smoke on all of
them. `agent-smoke.yml`'s `bare-attach` also carries Zulu (8) and Corretto (17, 21) rows beside
Temurin.

Locally verified PASS on six JVMs across three vendors: **Zulu 8**, **system OpenJDK 11/17/21**,
**Amazon Corretto 17/21**. The matrix immediately paid for itself: on **OpenJDK 11** the sample's
Jetty binds the IPv6 dual-stack socket, and the smoke's literal `127.0.0.1` could not reach it — a
fixed `sleep 2` had been masking this as a pass. The smoke now targets `localhost` and fails, rather
than passing, when Jetty never binds.

OpenJ9, GraalVM (JIT) and GraalVM Native Image are not yet in the automated set. The agent detects
them (`RuntimeCompatibility.isOpenJ9()` / `isGraalVm()` / `isNativeImage()`) and logs the JVM
vendor, so an operator on those JVMs has a visible signal; native-image support is inherently
limited (no `-javaagent` runtime attach) and is a separate, untested path.

## Framework support — what each row actually proves

Legend:

- **CI-tested** — a job boots the framework with the agent attached *and* asserts interception.
- **Loaded in CI** — the framework is on the classpath of a CI boot with the agent attached, but no
  assertion is specific to this plugin.
- **Best-effort** — unit tests assert the matcher only; no automation has ever booted the target
  library under the agent.
- **Harness-tested** — `PluginTestHarness` attaches the weaver, loads *this plugin*, weaves the real
  target library's classes, and asserts a callback actually ran (an event was published, a value was
  rewritten) rather than asserting a matcher string. Unlike "Loaded in CI" this is an interception
  assertion for this specific plugin.

| Plugin | Target class(es) it matches | Booted in CI | Level | Evidence |
|---|---|---|---|---|
| `servlet` | `javax.servlet.http.HttpServlet`, `jakarta.servlet.http.HttpServlet`, `*.Filter` | Jetty **9.4.58** / javax Servlet **4.0.1**, and **Tomcat 10.1 + jakarta.servlet 6.0** via Spring Boot **3.3.5** | **CI-tested** | `agent-smoke.yml` `sample-attach` (Jetty, javax) and `spring-boot-example` (Boot 3.3 fat jar, jakarta); both assert `weavergirl_operation_duration_ms_count{plugin="servlet"} ≥ 1` |
| `springmvc` | `org.springframework.web.servlet.HandlerAdapter` | Spring Framework **6.1.14** (Boot 3.3.5) | **CI-tested** | `agent-smoke.yml` `spring-boot-example` asserts a non-zero `weavergirl_operation_duration_ms_count{plugin="springmvc"}` |
| `tomcat` | `org.apache.catalina.connector.CoyoteAdapter` | Tomcat **10.1** (embedded in Boot 3.3.5) | Loaded in CI | same fat-jar job; the plugin activates, but no counter is asserted for it |
| `jetty` | `org.eclipse.jetty.server.HttpChannel` | Jetty **9.4.58** | Loaded in CI | same sample; the plugin activates but nothing asserts a jetty-specific series |
| `jdbc` | `java.sql.PreparedStatement` / `Statement` / `CallableStatement` | H2 **2.2.224** (sample) and H2 (Boot example) | Loaded in CI | SQL runs through H2 under the agent; `spring-boot-example` asserts servlet/springmvc rather than jdbc, and `scripts/cross-jdk-smoke.sh` (not wired into CI) checks that `topHooks` contains a `jdbc` hook. The interception claim for this plugin is harness-tested: `JdbcPluginEndToEndTest` |
| `hikari` | `com.zaxxer.hikari.pool.HikariPool`, `ProxyConnection` | HikariCP (Boot 3.3.5 default) | Loaded in CI | the example uses the Boot datasource; no hikari-specific counter is asserted. Harness-tested by `HikariPluginEndToEndTest` |
| `method-timing`, `timing`, `trace`, `trace-correlation`, `exception`, `logging` | framework-independent (any method / exception / HTTP headers) | Jetty sample, Boot example | Loaded in CI | they fire on both samples, but no assertion is specific to them. `method-timing`, `trace-correlation` and `exception-monitor` are harness-tested in `weaver-girl-plugins-tests` |
| `spring` | `org.springframework.stereotype.{Service,Controller,Repository}` + mapping annotations | Spring Framework **6.1.14** (Boot 3.3.5) | Loaded in CI | activates in the Boot example; no assertion is specific to it |

The rows above are the booted-in-CI set. The libraries below have no booted CI job, so their evidence
is a different kind: **harness-tested** means `PluginTestHarness` loaded *this plugin*, wove the real
library's classes, and asserted a callback actually ran. That is an interception proof (not a matcher
proof), and it runs in `mvn clean test` on every CI build — but it is not a booted application, so
it is listed here rather than in the first table.

| Plugin | Harness test (real target library, real weave) | What it asserts |
|---|---|---|
| `servlet` | `ServletPluginEndToEndTest` — real `HttpServlet` subclass, Servlet **4.0.1** | `request` event carries the HTTP method and URI, the woven body still runs, and `slow-request` fires over the threshold |
| `springmvc` | `SpringMvcPluginEndToEndTest` — real `HandlerAdapter`, Spring **5.3.28** | `slow-springmvc` on `handle`, the real adapter returns the controller's `ModelAndView`, and a throwing controller emits the error event |
| `jdbc` | `JdbcPluginEndToEndTest` — real H2 **2.2.224** `PreparedStatement` | `slow-query` carries the SQL text, and a tainted parameter produces an `iast-finding` whose `source` is the HTTP parameter |
| `hikari` | `HikariPluginEndToEndTest` — real `HikariDataSource`, HikariCP **4.0.3** on H2 | `pool-acquire` / `connection-close` on `HikariPool` and `ProxyConnection`, plus `pool-acquire-error` on a pool timeout |
| `druid` | `DruidPluginEndToEndTest` — real `DruidDataSource` on H2, Druid **1.2.20** | `slow-druid-connection` on `getConnection`; `slow-druid-sql` on the prepared-statement wrapper's `executeQuery` (the wrapper extends `DruidPooledStatement`, not `StatementProxyImpl`, so the plugin names it explicitly) |
| `httpclient` | `HttpClientPluginEndToEndTest` — real Apache HttpClient **4.5.14** | `slow-http` carries url/method/status, and a throwing request emits `http-error` |
| `caffeine` | `CaffeinePluginEndToEndTest` — real Caffeine **3.1.8** cache | bounded and unbounded caches publish `slow-caffeine` on their own classes, and a throwing loader emits the error event |
| `method-timing` | `MethodTimingPluginEndToEndTest` — real class selected by `classPattern` | `slow-method` for the exact method, and that nothing is woven without a pattern |
| `trace-correlation` | `TraceCorrelationPluginEndToEndTest` — real servlet | `trace` event, and its id is visible in the **application's** MDC during the call |
| `exception-monitor` | `ExceptionMonitorPluginEndToEndTest` — real class that throws | `exception` event with the thrown type, while the exception still reaches the caller |
| `reactor` | `ReactorPluginEndToEndTest` — real `Flux.just(1)` / `Mono.just(1)` subscribers, reactor-core **3.4.18** | `slow-reactor` on `FluxJust.subscribe` and `MonoJust.subscribe` (the publisher's own method, reached through a `BaseSubscriber`), and nothing at a threshold above the measured duration. Limitation: `Flux.just(a, b)` builds `FluxArray`, a different concrete class, so only the single-element publishers are covered |
| `rxjava` | `RxJavaPluginEndToEndTest` — real `ObservableJust` / `FlowableJust` subscriptions, RxJava **3.1.6** | `slow-rxjava` on `subscribeActual` of both sources, and nothing above a large threshold. The plugin probes both RxJava 2 (`io.reactivex`) and 3 (`io.reactivex.rxjava3`) names, so either major version activates it |
| `okhttp` | `OkHttpPluginEndToEndTest` — real `OkHttpClient.execute()` against a loopback server, OkHttp **3.12.12** | `slow-okhttp` on `RealCall.execute` carrying url / httpMethod / statusCode / responseBodySize, and `okhttp-call` without the slow label above the threshold. Limitation: 3.x keeps `RealCall` package-private, so the plugin's attribute extraction goes through the public `okhttp3.Call` interface |
| `lettuce` | `LettucePluginEndToEndTest` — real `StatefulRedisConnectionImpl.dispatch` with a recording channel writer, lettuce-core **6.1.8** | `slow-lettuce` on both the `StatefulRedisConnectionImpl` hop and the `RedisChannelHandler` base-class hop it delegates to (one dispatch reaches two same-named definitions), and nothing above the threshold |
| `jedis` | `JedisPluginEndToEndTest` — real `Connection` over a fake socket factory, Jedis **3.8.0** | `slow-jedis` / `jedis-error` from a real command round-trip, plus the threshold control |
| `vertx` | `VertxPluginEndToEndTest` — real `HttpClientRequestImpl.sendHead`, vertx-core **4.4.9** | `slow-vertx` on `sendHead`, and nothing above the threshold. Limitation: the `HttpClientRequest.send` overloads are interface `default` methods, and this weaver does not weave default bodies |
| `grpc` | `GrpcPluginEndToEndTest` — real `ServerCalls.UnaryMethod` implementation, grpc-stub **1.60.0** | `slow-grpc-server` on a real unary handler invocation, and `grpc-error` when the handler throws |
| `kafka` | `KafkaPluginEndToEndTest` — real `KafkaProducer` / `KafkaConsumer`, kafka-clients **3.6.1**, no broker | `kafka-send` on `send`, `kafka-poll` on `poll`, and the error event when a closed producer is used. Limitation: without a broker the network round-trip never completes, so only the producer's own enqueue path and the consumer's empty poll are covered |

### Reactor / coroutine context propagation — real weave, run on every `mvn test`

These two rows are not the `PluginTestHarness` shape (no events are published); they install the
plugin into a `DefaultInterceptorRegistry`, attach via `ByteBuddyAgent`, run `WeaverTransformer`
over loaded classes, and then drive the **real** library and assert what the application observes.
Their point is the `ARGUMENT_REWRITE` seam, which unit tests cannot prove: a matcher-only test
would pass while the woven argument rewrite silently did nothing.

| Plugin | Test (real target library, real weave) | What it asserts | Level |
|---|---|---|---|
| `reactor` | `ReactorContextPropagationIntegrationTest` — Reactor **3.4.18**, 4 cases | a `publishOn`/`subscribeOn` pipeline delivers the `ThreadContext` value captured at `subscribe` time to the terminal consumer and to a `CoreSubscriber` registered through `subscribe(Subscriber)`; the worker thread afterwards, and a disposed periodic subscription, leak nothing. `scripts/verify-reactive-context.sh` runs the same assertions with `propagateContext=false` and requires them to fail. | Harness-tested |
| `kotlin` | `KotlinContextPropagationIntegrationTest` — kotlinx-coroutines **1.5.0**, 3 cases | a coroutine `dispatch` to a real single-thread dispatcher carries the caller's `ThreadContext` into the worker; the worker keeps nothing after the task returns; a non-empty `CoroutineContext` does not change the outcome. Same sabotage contrast. | Harness-tested |

Both plugins stay free of any compile dependency on the instrumented library (`import reactor.` /
`import kotlinx.` appear only in the test module); the wrappers resolve `CoreSubscriber` and
`ContextRunnable` reflectively at runtime.

A regression worth naming, found while adding these tests: capability jars are **shaded**, so any
`org.slf4j` reference in a plugin — including the string literal in `Class.forName("org.slf4j.MDC")`
— is rewritten to the agent's relocated `com.github.cc11001100.weavergirl.shade.org.slf4j`. The
`trace-correlation` and `logging` plugins therefore wrote to a shadow MDC that no application log
line reads, so MDC correlation was inert in real deployments while unit tests passed. Both now go
through `api.context.MdcAvailability` (parent-first, reflective into the application's real MDC).
The trap is invisible to a unit test that compiles the plugin from sources; it only shows up when
the shaded jar is loaded, which is what the harness tests do.

| Plugin | Target class(es) it matches |
|---|---|
| `activej` | `io.activej.http.AsyncServlet` |
| `async` | `java.util.concurrent.{Callable,CompletableFuture,Executor,ExecutorService,ScheduledExecutorService}` |
| `asynchttp` | `org.asynchttpclient.AsyncHttpClient` |
| `avaje` | `io.avaje.jex.http.ExchangeHandler` |
| `awslambda` | `com.amazonaws.services.lambda.runtime.RequestHandler` |
| `awssdk` | `com.amazonaws.http.AmazonHttpClient` |
| `awssdk2` | `software.amazon.awssdk.awscore.client.handler.AwsAsyncClientHandler` |
| `azurecore` | `com.azure.core.http.HttpClient` |
| `c3p0` | `com.mchange.v2.c3p0.impl.AbstractPoolBackedDataSource` |
| `camel` | `org.apache.camel.processor.{SendProcessor,SendDynamicProcessor,MulticastProcessor,Enricher}` |
| `cassandra` | `com.datastax.oss.driver.api.core.cql.CqlSession` |
| `clickhouse` | `com.clickhouse.client.{ClickHouseClient,…}` |
| `commonshttp` | `org.apache.commons.httpclient.{HttpClient,HttpMethodDirector}` |
| `couchbase` | `com.couchbase.client.core.CouchbaseCore` |
| `cxf` | `org.apache.cxf.jaxrs.JAXRSInvoker` |
| `dbcp` | `org.apache.commons.dbcp2.BasicDataSource` |
| `dropwizard` | `io.dropwizard.views.ViewRenderer` |
| `dubbo` | `org.apache.dubbo.rpc.{Filter,Invoker,proxy.AbstractProxyInvoker}` |
| `elasticapm` | `co.elastic.apm.api.{CaptureTransaction,Traced}` |
| `elasticjob` | `org.apache.shardingsphere.elasticjob.*.executor.*JobExecutor` |
| `elasticsearch` | `org.elasticsearch.client.{RestClient,RestHighLevelClient}`, `co.elastic.clients.elasticsearch.ElasticsearchClient` |
| `estransport` | `org.elasticsearch.client.support.AbstractClient` |
| `feign` | `feign.*` (matcher is built from `feign.Client`-style names; no literal to derive) |
| `finatra` | `com.twitter.finatra.http.internal.routing.Route` |
| `geode` | `org.apache.geode.cache.Region` |
| `ghttp`, `googlehttp` | `com.google.api.client.http.HttpRequest` |
| `grails` | `org.grails.web.mapping.mvc.UrlMappingsInfoHandlerAdapter` |
| `graphql` | `graphql.*` |
| `grizzly` | `org.glassfish.grizzly.http.server.HttpHandler` |
| `grpc` | `io.grpc.stub.{ClientCalls,ServerCalls$UnaryMethod}` |
| `gwt` | `com.google.gwt.user.server.rpc.RPC` |
| `hbase` | `org.apache.hadoop.hbase.ipc.AbstractRpcClient` |
| `hibernate` | `org.hibernate.{Query,Transaction}` |
| `hibernatesearch` | `org.hibernate.search.FullTextQuery`, `…engine.search.query.SearchQuery` |
| `httpasync` | `org.apache.http.nio.client.{HttpAsyncClient,HttpPipeliningClient}` |
| `httpclient5` | `org.apache.hc.client5.http.{async,classic}.*` |
| `hystrix` | `com.netflix.hystrix.{HystrixCommand,HystrixObservableCommand}` |
| `influxdb` | `org.influxdb.impl.InfluxDBImpl` |
| `javalin` | `io.javalin.http.Handler` |
| `jaxrs` | `javax.ws.rs` / `jakarta.ws.rs` `ContainerRequestFilter` |
| `jaxws` | `javax.xml.ws.Provider`, `jakarta.xml.ws.Provider` |
| `jedis` | `redis.clients.jedis.Connection` |
| `jersey` | `org.glassfish.jersey.server.model.internal.AbstractJavaResourceMethodDispatcher` |
| `jetty12http` | `org.eclipse.jetty.client.transport.HttpRequest` |
| `jettyhttp` | `org.eclipse.jetty.client.HttpClient` |
| `jfinal` | `com.jfinal.aop.Invocation` |
| `jms` | `javax.jms` / `jakarta.jms` `{MessageProducer,MessageConsumer}` |
| `jodd` | `jodd.http.HttpRequest` |
| `jsf` | `javax.faces.event.ActionListener` and the MyFaces/Mojarra implementations |
| `jsp` | `javax.servlet.jsp.HttpJspPage`, `jakarta.servlet.jsp.HttpJspPage` |
| `kafka` | `org.apache.kafka.clients.{producer.KafkaProducer,consumer.KafkaConsumer}` |
| `kotlin` | `kotlinx.coroutines.flow.Flow` |
| `kubernetes` | `io.kubernetes.client.openapi.ApiClient` |
| `lettuce` | `io.lettuce.core.protocol.RedisChannelHandler` |
| `liberty` | `com.ibm.ws.webcontainer.webapp.WebApp` |
| `memcached` | `net.spy.memcached.MemcachedClient` |
| `mongo` | `com.mongodb.client.internal.{MongoClientImpl,MongoCollectionImpl,MongoDatabaseImpl}` |
| `mybatis` | `org.apache.ibatis.executor.{Executor,statement.StatementHandler}` |
| `nats` | `io.nats.client.{Connection,MessageHandler}` |
| `netty` | `io.netty.channel.AbstractChannelHandlerContext` |
| `ninghttp` | `com.ning.http.client.AsyncHttpClient` |
| `okhttp` | `okhttp3.internal.connection.{RealCall,RealConnectionPool}` |
| `opensearch` | `org.opensearch.client.RestClient` |
| `play` | `play.api.mvc.Action` |
| `playws` | `play.shaded.ahc.org.asynchttpclient.AsyncHttpClient` |
| `pool` | `org.apache.commons.pool2.impl.{GenericObjectPool,GenericKeyedObjectPool}` |
| `powerjob` | `tech.powerjob.worker.core.processor.sdk.BasicProcessor` |
| `pulsar` | `org.apache.pulsar.client.{api.MessageListener,impl.ProducerImpl}` |
| `quarkus` | `org.jboss.resteasy.reactive.common.core.AbstractResteasyReactiveContext` |
| `quartz` | `org.quartz.Job` |
| `rabbitmq` | `com.rabbitmq.client.{ConnectionFactory,impl.ChannelN,impl.WorkPool}` |
| `ratpack` | `ratpack.http.client.internal.RequestActionSupport` |
| `reactor` | `reactor.core.publisher.{Flux,Mono}` |
| `redis` | `redis.clients.jedis.{Jedis,JedisPool}`, `io.lettuce.core.*` |
| `rediscala` | `akka`/`redis` Scala client (matcher built at runtime) |
| `redisson` | `org.redisson.{api.RLock,command.RedisExecutor}` |
| `resteasy` | `org.jboss.resteasy.core.ResourceMethodInvoker` |
| `restlet` | `org.restlet.Server` |
| `resttemplate` | `org.springframework.http.client.ClientHttpRequest` |
| `rocketmq` | `org.apache.rocketmq.client.*` producer/consumer internals |
| `rxjava` | `io.reactivex.rxjava3.core.{Flowable,Observable}` |
| `scalaforkjoin` | `scala.concurrent.forkjoin.ForkJoinTask` |
| `scalafuture` | `scala.concurrent.impl.Promise`, `…Promise$Transformation` |
| `scheduled` | `org.springframework.scheduling.annotation.{Scheduled,Schedules}` |
| `scheduling` | `org.springframework.scheduling.support.DelegatingErrorHandlingRunnable` |
| `sparkjava` | `spark.route.Routes` |
| `spring` | `org.springframework.stereotype.{Service,Controller,Repository}` + mapping annotations |
| `springamqp` | `org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer` |
| `springbatch` | `org.springframework.batch.core.step.item.SimpleChunkProcessor` |
| `springjms` | `org.springframework.jms.listener.AbstractPollingMessageListenerContainer` |
| `springkafka` | `org.springframework.kafka.listener.KafkaMessageListenerContainer$ListenerConsumer` |
| `springmvc` | `org.springframework.web.servlet.HandlerAdapter` |
| `springpulsar` | `org.springframework.pulsar.listener.DefaultPulsarMessageListenerContainer` |
| `springrmi` | `org.springframework.remoting.rmi.{RmiBasedExporter,RmiClientInterceptor}` |
| `springws` | `org.springframework.ws.*` endpoint annotations |
| `struts`, `struts2` | `com.opensymphony.xwork2.ActionInvocation`, `org.apache.struts2.ActionInvocation` |
| `tapestry` | `org.apache.tapestry5.internal.structure.ComponentPageElementImpl` |
| `thrift` | `org.apache.thrift.{TBaseProcessor,TServiceClient}` |
| `traceanno` | `com.newrelic.api.agent.Trace`, `datadog.trace.api.Trace`, `com.appoptics.api.ext.LogMethod`, … |
| `traced`, `withspan` | `io.opentelemetry…annotations.WithSpan` |
| `twilio` | `com.twilio.base.{Creator,Deleter,Fetcher,Reader,Updater}` |
| `undertow` | `io.undertow.server.HttpHandler` |
| `vertx` | `io.vertx.ext.web.RoutingContext`, `io.vertx.core.http.HttpClientRequest` |
| `vertxredis` | `io.vertx.redis.client.impl.RedisStandaloneConnection` |
| `vertxsql` | `io.vertx.sqlclient.impl.QueryExecutor` |
| `vibur` | `org.vibur.dbcp.ViburDBCPDataSource` |
| `webflux` | `org.springframework.web.reactive.DispatcherHandler` |
| `websocket` | `javax.websocket.server.ServerEndpoint`, `jakarta.websocket.server.ServerEndpoint` |
| `wicket` | `org.apache.wicket.request.RequestHandlerExecutor` |
| `xxljob` | `com.xxl.job.core.handler.IJobHandler` |

The table groups plugins; the authoritative per-plugin list is
`weaver-girl-plugins/*/src/main/resources/META-INF/weavergirl-capabilities` and each plugin's
`instrumentedLibrary()`.

### The `logging` row

`logging` records interception events for log statements. Injecting the active `traceId`/`spanId`
into application log lines is handled separately: the engine's `MdcInjector` bridges ThreadContext
into SLF4J MDC on every intercepted call when SLF4J is present, so log lines emitted *inside* an
intercepted call already carry `traceId`/`spanId`/`tenantId`. That behaviour is unit-tested
(`MdcInjectorTest`) but not end-to-end asserted in CI.

## What the roadmap needs to move rows up

1. A matrix of **smoke applications, one per major row**, each booted with the agent and asserting a
   plugin-specific counter — the Jetty+H2 sample is the template.
2. A per-plugin way to state a tested version range, so this page can print it instead of `—`.
3. Wiring `scripts/cross-jdk-smoke.sh` and `scripts/verify-benchmarks.sh` into CI (both exist, both
   currently run only by hand).

Until then: **treat every Best-effort row as "the matcher was written against this class name", not
as a support statement.** Pin the framework version, and file an issue if interception does not
fire.
