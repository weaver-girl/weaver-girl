package com.github.cc11001100.weavergirl.plugins.druid;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.TimingInterceptor;
import com.github.cc11001100.weavergirl.api.plugin.AbstractPlugin;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Alibaba Druid instrumentation plugin. Times SQL execution on Druid's statement wrappers and
 * connection acquisition on the data source, and reports statements or acquisitions that run longer
 * than the threshold.
 *
 * <p>{@code DruidPooledConnection} and {@code DruidDataSource} are concrete classes matched by name.
 * The generic statement entry point extends {@code DruidStatementProxy} and the filter chain
 * implements {@code Filter}, so those are matched by superclass and interface. The prepared and
 * callable wrappers the pool actually hands out extend {@code DruidPooledStatement} instead, so
 * they are named explicitly — without them a prepared statement's execution is never timed.
 *
 * <p>Configuration:
 *
 * <ul>
 *   <li>{@code slowSqlThreshold} — Slow SQL threshold in ms (default: 200)
 *   <li>{@code slowConnectionThreshold} — Slow connection acquisition threshold in ms (default: 100)
 *   <li>{@code enabled} — Enable/disable (default: true)
 * </ul>
 */
public class DruidPlugin extends AbstractPlugin {

  private static final Logger log = LoggerFactory.getLogger(DruidPlugin.class);

  private long slowSqlThresholdMs = 200;
  private long slowConnectionThresholdMs = 100;
  private boolean enabled = true;

  private static final String DATA_SOURCE = "com.alibaba.druid.pool.DruidDataSource";
  private static final String POOLED_CONNECTION = "com.alibaba.druid.pool.DruidPooledConnection";
  /** Base of every statement wrapper. Subclasses cover prepared and callable statements. */
  private static final String STATEMENT_PROXY =
      "com.alibaba.druid.proxy.jdbc.StatementProxyImpl";
  private static final String FILTER = "com.alibaba.druid.filter.Filter";
  /**
   * The wrappers the pool hands the application for prepared/callable statements. They extend
   * {@code DruidPooledStatement}, <em>not</em> {@code StatementProxyImpl}, so the superclass rule
   * below never selects them: a prepared statement's {@code executeQuery()} is declared on this
   * class and only this class, which is why using a Druid pool with prepared statements produced
   * no {@code slow-druid-sql} at all. Both are named explicitly so the execution is timed.
   */
  private static final String POOLED_PREPARED_STATEMENT =
      "com.alibaba.druid.pool.DruidPooledPreparedStatement";
  private static final String POOLED_CALLABLE_STATEMENT =
      "com.alibaba.druid.pool.DruidPooledCallableStatement";

  private static final String STATEMENT_METHODS = "execute|executeQuery|executeUpdate|executeBatch";

  @Override
  public String name() {
    return "druid";
  }

  @Override
  public String instrumentedLibrary() {
    return "com.alibaba.druid.pool.DruidDataSource";
  }

  @Override
  public void init(PluginContext context) {
    slowSqlThresholdMs = context.getConfigLong("slowSqlThreshold", 200);
    slowConnectionThresholdMs = context.getConfigLong("slowConnectionThreshold", 100);
    enabled = context.getConfigBoolean("enabled", true);
  }

  @Override
  public void registerInterceptors(InterceptorRegistry registry) {
    if (!enabled) return;

    Interceptor sqlInterceptor = timingInterceptor(slowSqlThresholdMs, "slow-druid-sql", "druid-error");
    Interceptor connectionInterceptor =
        timingInterceptor(slowConnectionThresholdMs, "slow-druid-connection", "druid-error");

    registry.register(
        interceptSubclassOf(STATEMENT_PROXY)
            .methodPattern(STATEMENT_METHODS)
            .around(sqlInterceptor::before, sqlInterceptor::after)
            .onException(sqlInterceptor::onException)
            .priority(10)
            .build());

    registry.register(
        interceptImplementing(FILTER)
            .methodPattern(STATEMENT_METHODS)
            .around(sqlInterceptor::before, sqlInterceptor::after)
            .onException(sqlInterceptor::onException)
            .priority(20)
            .build());

    registry.register(
        intercept(POOLED_CONNECTION)
            .method("prepareStatement")
            .around(sqlInterceptor::before, sqlInterceptor::after)
            .onException(sqlInterceptor::onException)
            .priority(10)
            .build());

    // The wrapper the pool returns for a prepared statement declares its own executeQuery()/
    // executeUpdate()/executeBatch(), and it is a DruidPooledStatement — not a StatementProxyImpl
    // — so the subclass rule above cannot reach it. Name both wrapper types explicitly.
    registry.register(
        intercept(POOLED_PREPARED_STATEMENT)
            .methodPattern(STATEMENT_METHODS)
            .around(sqlInterceptor::before, sqlInterceptor::after)
            .onException(sqlInterceptor::onException)
            .name("druid-prepared-statement-execute")
            .priority(10)
            .build());

    registry.register(
        intercept(POOLED_CALLABLE_STATEMENT)
            .methodPattern(STATEMENT_METHODS)
            .around(sqlInterceptor::before, sqlInterceptor::after)
            .onException(sqlInterceptor::onException)
            .name("druid-callable-statement-execute")
            .priority(10)
            .build());

    registry.register(
        intercept(DATA_SOURCE)
            .method("getConnection")
            .around(connectionInterceptor::before, connectionInterceptor::after)
            .onException(connectionInterceptor::onException)
            .priority(10)
            .build());
  }

  private Interceptor timingInterceptor(long thresholdMs, String slowType, String errorType) {
    return TimingInterceptor.builder(name(), slowType, errorType, thresholdMs)
        .slowLog(
            (inv, elapsedMs) ->
                log.warn(
                    "[SLOW-DRUID] {}.{} took {}ms",
                    inv.getTargetClass().getSimpleName(),
                    inv.getMethodName(),
                    elapsedMs))
        .errorLog(
            (inv, thrown) ->
                log.warn(
                    "[DRUID-ERROR] {}.{} threw: {}",
                    inv.getTargetClass().getSimpleName(),
                    inv.getMethodName(),
                    thrown != null ? thrown.getMessage() : "unknown"))
        .build();
  }
}
