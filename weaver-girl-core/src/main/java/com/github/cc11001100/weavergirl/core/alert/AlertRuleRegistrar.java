package com.github.cc11001100.weavergirl.core.alert;

import com.github.cc11001100.weavergirl.api.alert.AlertEngine;
import com.github.cc11001100.weavergirl.api.alert.AlertRule;
import com.github.cc11001100.weavergirl.core.config.WeaverConfig;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Publishes the {@code alertRules} block of a {@code weaver.yml} into the process-wide alert engine.
 *
 * <p>Before this class the YAML loader modelled {@code alertRules} and nothing read the field: an
 * operator could configure a rule and the engine would never learn it. Bootstrap calls {@link
 * #register(WeaverConfig)} once, so a rule in the file is the same rule {@code /alerts} and the
 * plugin contexts see.
 *
 * <p>The rules go into {@link AlertEngine} (the API-level static engine), not into a {@link
 * DefaultAlertEngine} instance. That is the object {@code AgentApiServer}'s {@code /alerts} handler,
 * {@code PluginContext.registerAlertRule} and the alert-file plugin all read and write; a rule
 * registered anywhere else would be a second copy nobody queries.
 *
 * <p>One bad entry does not cost the rest: {@link WeaverConfig.AlertRuleConfig#toAlertRule()} throws
 * for a rule without a name or a metric, so each conversion is isolated and a rejected entry is
 * logged at warn level.
 */
public final class AlertRuleRegistrar {

  private static final Logger log = LoggerFactory.getLogger(AlertRuleRegistrar.class);

  private AlertRuleRegistrar() {}

  /**
   * Register every enabled rule from the configuration.
   *
   * @param config the loaded YAML configuration, may be {@code null}
   * @return the rules that were registered, empty when none was (never {@code null})
   */
  public static List<AlertRule> register(WeaverConfig config) {
    if (config == null || config.getAlertRules() == null || config.getAlertRules().isEmpty()) {
      return Collections.emptyList();
    }
    // A sabotage switch used by scripts/verify-alert-rules.sh: it makes the registration fail
    // loudly so the gate can prove its assertions notice a rule that never reached the engine.
    if (Boolean.getBoolean("weavergirl.alert.sabotage")) {
      log.warn("Alert rule registration sabotaged by weavergirl.alert.sabotage");
      return Collections.emptyList();
    }
    List<AlertRule> registered = new ArrayList<>();
    for (WeaverConfig.AlertRuleConfig entry : config.getAlertRules()) {
      if (entry == null) {
        continue;
      }
      if (!entry.isEnabled()) {
        log.info("Alert rule '{}' is disabled in configuration; not registered", entry.getName());
        continue;
      }
      try {
        AlertRule rule = entry.toAlertRule();
        AlertEngine.addRule(rule);
        registered.add(rule);
      } catch (RuntimeException rejected) {
        // A rule with no name or no metric: the builder refuses it. Skip it, keep the others.
        log.warn(
            "Skipping invalid alert rule '{}': {}", entry.getName(), rejected.getMessage());
      }
    }
    if (!registered.isEmpty()) {
      log.info("Registered {} alert rule(s) from configuration", registered.size());
    }
    return registered;
  }

  /**
   * Withdraw rules this registrar registered.
   *
   * <p>Removal is by instance ({@link AlertEngine#removeRule(AlertRule)}), so a rule another
   * plugin registered under the same name later survives the removal.
   *
   * @param rules the rules {@link #register(WeaverConfig)} returned, may be {@code null}
   * @return how many were still registered and have been removed
   */
  public static int unregister(Collection<AlertRule> rules) {
    if (rules == null || rules.isEmpty()) {
      return 0;
    }
    int removed = 0;
    for (AlertRule rule : rules) {
      if (AlertEngine.removeRule(rule)) {
        removed++;
      }
    }
    return removed;
  }
}
