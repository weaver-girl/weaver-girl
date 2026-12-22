package com.github.cc11001100.weavergirl.core.config.validation;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Validates agent configuration against known rules.
 *
 * @since 1.2.0
 */
public class ConfigValidator {

  private static final Set<String> VALID_BOOLEAN_VALUES =
      new HashSet<>(Arrays.asList("true", "false"));
  private static final Pattern POSITIVE_INT = Pattern.compile("\\d+");
  private static final Pattern CLASS_NAME_PATTERN =
      Pattern.compile("[a-zA-Z_$][a-zA-Z0-9_$]*(\\.[a-zA-Z_$][a-zA-Z0-9_$]*)*");

  /** Known config keys with their expected types. */
  private static final Map<String, ConfigType> KNOWN_KEYS = new LinkedHashMap<>();

  static {
    KNOWN_KEYS.put("samplingRate", ConfigType.POSITIVE_INT);
    KNOWN_KEYS.put("samplingMaxRate", ConfigType.POSITIVE_INT);
    KNOWN_KEYS.put("samplingThreshold", ConfigType.POSITIVE_LONG);
    KNOWN_KEYS.put("circuitBreakerThreshold", ConfigType.POSITIVE_INT);
    KNOWN_KEYS.put("circuitBreakerCooldownMs", ConfigType.POSITIVE_LONG);
    KNOWN_KEYS.put("metricsPort", ConfigType.PORT);
    KNOWN_KEYS.put("healthPort", ConfigType.PORT);
    KNOWN_KEYS.put("diagnosticsPort", ConfigType.PORT);
    KNOWN_KEYS.put("apiPort", ConfigType.PORT);
    KNOWN_KEYS.put("watch", ConfigType.BOOLEAN);
    KNOWN_KEYS.put("jsonEvents", ConfigType.BOOLEAN);
    // Per-call performance switches; see PerformanceSwitches. All default to true.
    KNOWN_KEYS.put("telemetry", ConfigType.BOOLEAN);
    KNOWN_KEYS.put("returnSnapshot", ConfigType.BOOLEAN);
    KNOWN_KEYS.put("mdc", ConfigType.BOOLEAN);
    KNOWN_KEYS.put("pluginMetrics", ConfigType.BOOLEAN);
    KNOWN_KEYS.put("circuitBreaker", ConfigType.BOOLEAN);
    KNOWN_KEYS.put("disabledPlugins", ConfigType.STRING);
    KNOWN_KEYS.put("enabledPlugins", ConfigType.STRING);
    KNOWN_KEYS.put("config", ConfigType.STRING);
    KNOWN_KEYS.put("otlpEndpoint", ConfigType.STRING);
    KNOWN_KEYS.put("otlpTracesEndpoint", ConfigType.STRING);
    KNOWN_KEYS.put("otlpLogsEndpoint", ConfigType.STRING);
    KNOWN_KEYS.put("otlpTimeoutMs", ConfigType.POSITIVE_INT);
    KNOWN_KEYS.put("otlpHeaders", ConfigType.STRING);
    KNOWN_KEYS.put("spanExport", ConfigType.BOOLEAN);
    KNOWN_KEYS.put("spanExportBatchSize", ConfigType.POSITIVE_INT);
    KNOWN_KEYS.put("spanExportIntervalMs", ConfigType.POSITIVE_LONG);
    KNOWN_KEYS.put("spanExportBufferSize", ConfigType.POSITIVE_INT);
    KNOWN_KEYS.put("serviceName", ConfigType.STRING);
    KNOWN_KEYS.put("serviceVersion", ConfigType.STRING);
    KNOWN_KEYS.put("deploymentEnvironment", ConfigType.STRING);
    KNOWN_KEYS.put("updateCheckEndpoint", ConfigType.STRING);
    KNOWN_KEYS.put("updateCheckIntervalMs", ConfigType.POSITIVE_LONG);
    KNOWN_KEYS.put("updateAutoStage", ConfigType.BOOLEAN);
    KNOWN_KEYS.put("updateStagingDir", ConfigType.STRING);
    KNOWN_KEYS.put("updateHeaders", ConfigType.STRING);
    // The AI capability's keys (weaver-girl-runtime-ai). A typo here used to read as "unlimited":
    // the capability reads aiRateLimit/aiTokenBudget through getConfigInt, which turns a non-number
    // into its default (0 = no cap). Naming each key gives it a type check at startup instead.
    KNOWN_KEYS.put("aiEnabled", ConfigType.BOOLEAN);
    KNOWN_KEYS.put("aiDecisionEnabled", ConfigType.BOOLEAN);
    KNOWN_KEYS.put("aiEndpoint", ConfigType.STRING);
    KNOWN_KEYS.put("aiApiKey", ConfigType.STRING);
    KNOWN_KEYS.put("aiModel", ConfigType.STRING);
    KNOWN_KEYS.put("aiTimeoutMs", ConfigType.POSITIVE_INT);
    KNOWN_KEYS.put("aiMaxAttempts", ConfigType.POSITIVE_INT);
    KNOWN_KEYS.put("aiRetryBackoffMs", ConfigType.POSITIVE_INT);
    KNOWN_KEYS.put("aiRequireApiKey", ConfigType.BOOLEAN);
    // 0 means "unlimited"/"off" for the caps, so these are non-negative rather than strictly
    // positive; a non-number (a typo) is still rejected instead of silently lifting the cap.
    KNOWN_KEYS.put("aiRateLimit", ConfigType.NON_NEGATIVE_INT);
    KNOWN_KEYS.put("aiRateWindowMs", ConfigType.NON_NEGATIVE_LONG);
    KNOWN_KEYS.put("aiBreakerFailures", ConfigType.NON_NEGATIVE_INT);
    KNOWN_KEYS.put("aiBreakerCooldownMs", ConfigType.NON_NEGATIVE_LONG);
    KNOWN_KEYS.put("aiTokenBudget", ConfigType.NON_NEGATIVE_LONG);
    KNOWN_KEYS.put("aiReviewHooks", ConfigType.BOOLEAN);
    KNOWN_KEYS.put("aiTriage", ConfigType.BOOLEAN);
    KNOWN_KEYS.put("aiPropagateContext", ConfigType.BOOLEAN);
    KNOWN_KEYS.put("aiDecisionCacheMs", ConfigType.NON_NEGATIVE_LONG);
    // Free-form documents: a rule pack, an event-type list.
    KNOWN_KEYS.put("aiRuleSet", ConfigType.STRING);
    KNOWN_KEYS.put("aiTriageEvents", ConfigType.STRING);
    KNOWN_KEYS.put("aiTriageRules", ConfigType.STRING);
  }

  private ConfigValidator() {}

  /**
   * Validate a configuration map.
   *
   * @param config the configuration to validate
   * @return validation result
   */
  public static ConfigValidationResult validate(Map<String, String> config) {
    if (config == null) {
      return ConfigValidationResult.ok();
    }

    List<String> errors = new ArrayList<>();
    List<String> warnings = new ArrayList<>();

    for (Map.Entry<String, String> entry : config.entrySet()) {
      String key = entry.getKey();
      String value = entry.getValue();

      ConfigType expected = KNOWN_KEYS.get(key);
      if (expected == null) {
        warnings.add("Unknown config key: " + key);
        continue;
      }

      if (value == null || value.trim().isEmpty()) {
        errors.add("Config key '" + key + "' has empty value");
        continue;
      }

      switch (expected) {
        case BOOLEAN:
          if (!VALID_BOOLEAN_VALUES.contains(value.trim().toLowerCase())) {
            errors.add("Config '" + key + "' must be true/false, got: " + value);
          }
          break;
        case POSITIVE_INT:
          if (!POSITIVE_INT.matcher(value.trim()).matches()) {
            errors.add("Config '" + key + "' must be a positive integer, got: " + value);
          }
          break;
        case POSITIVE_LONG:
          try {
            long v = Long.parseLong(value.trim());
            if (v <= 0) errors.add("Config '" + key + "' must be > 0, got: " + value);
          } catch (NumberFormatException e) {
            errors.add("Config '" + key + "' must be a positive number, got: " + value);
          }
          break;
        case NON_NEGATIVE_INT:
          if (nonNegativeInt(value) < 0) {
            errors.add("Config '" + key + "' must be a non-negative integer, got: " + value);
          }
          break;
        case NON_NEGATIVE_LONG:
          if (nonNegativeLong(value) < 0) {
            errors.add("Config '" + key + "' must be a non-negative number, got: " + value);
          }
          break;
        case PORT:
          try {
            int port = Integer.parseInt(value.trim());
            if (port < 1 || port > 65535) {
              errors.add("Config '" + key + "' must be 1-65535, got: " + value);
            }
          } catch (NumberFormatException e) {
            errors.add("Config '" + key + "' must be a valid port number, got: " + value);
          }
          break;
        case STRING:
          break; // any value is valid
      }
    }

    return ConfigValidationResult.of(errors, warnings);
  }

  /** Get all known config keys. */
  public static Set<String> getKnownKeys() {
    return Collections.unmodifiableSet(KNOWN_KEYS.keySet());
  }

  /** The value as a non-negative int, or -1 when it is not one (also for overflow past int). */
  private static int nonNegativeInt(String value) {
    String text = value.trim();
    // A digit-only match keeps Long.parseLong from accepting a leading '+'; overflow past int
    // is a non-negative long that does not fit, so it is rejected rather than truncated.
    if (!POSITIVE_INT.matcher(text).matches()) {
      return -1;
    }
    try {
      long parsed = Long.parseLong(text);
      return parsed > Integer.MAX_VALUE ? -1 : (int) parsed;
    } catch (NumberFormatException tooLarge) {
      return -1;
    }
  }

  /** The value as a non-negative long, or -1 when it is not one. */
  private static long nonNegativeLong(String value) {
    String text = value.trim();
    if (!POSITIVE_INT.matcher(text).matches()) {
      return -1L;
    }
    try {
      return Long.parseLong(text);
    } catch (NumberFormatException tooLarge) {
      return -1L;
    }
  }

  private enum ConfigType {
    BOOLEAN,
    POSITIVE_INT,
    POSITIVE_LONG,
    NON_NEGATIVE_INT,
    NON_NEGATIVE_LONG,
    PORT,
    STRING
  }
}
