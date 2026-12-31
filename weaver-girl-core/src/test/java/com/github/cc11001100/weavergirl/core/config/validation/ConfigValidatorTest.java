package com.github.cc11001100.weavergirl.core.config.validation;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.*;

/** Tests for config validation (P63). */
class ConfigValidatorTest {

  @Test
  void validConfig_passes() {
    Map<String, String> config = new LinkedHashMap<>();
    config.put("samplingRate", "10");
    config.put("watch", "true");
    config.put("metricsPort", "9400");
    config.put("jsonEvents", "false");

    ConfigValidationResult result = ConfigValidator.validate(config);
    assertTrue(result.isValid());
    assertTrue(result.getErrors().isEmpty());
  }

  @Test
  void invalidBoolean_fails() {
    Map<String, String> config = new LinkedHashMap<>();
    config.put("watch", "yes");

    ConfigValidationResult result = ConfigValidator.validate(config);
    assertFalse(result.isValid());
    assertTrue(result.getErrors().get(0).contains("must be true/false"));
  }

  @Test
  void invalidPort_fails() {
    Map<String, String> config = new LinkedHashMap<>();
    config.put("metricsPort", "99999");

    ConfigValidationResult result = ConfigValidator.validate(config);
    assertFalse(result.isValid());
    assertTrue(result.getErrors().get(0).contains("1-65535"));
  }

  /** A long key that is not a number, and one that is not positive, are both rejected. */
  @Test
  void aLongThatDoesNotParseAndANonPositiveLongFail() {
    Map<String, String> unparsable = new LinkedHashMap<>();
    unparsable.put("circuitBreakerCooldownMs", "999999999999999999999");
    ConfigValidationResult overflow = ConfigValidator.validate(unparsable);
    assertFalse(overflow.isValid());
    assertTrue(overflow.getErrors().get(0).contains("positive number"));

    Map<String, String> nonPositive = new LinkedHashMap<>();
    nonPositive.put("circuitBreakerCooldownMs", "0");
    ConfigValidationResult zero = ConfigValidator.validate(nonPositive);
    assertFalse(zero.isValid());
    assertTrue(zero.getErrors().get(0).contains("must be > 0"));
  }

  @Test
  void negativeValue_fails() {
    Map<String, String> config = new LinkedHashMap<>();
    config.put("samplingRate", "-1");

    ConfigValidationResult result = ConfigValidator.validate(config);
    assertFalse(result.isValid());
    assertTrue(result.getErrors().get(0).contains("positive"));
  }

  @Test
  void emptyValue_fails() {
    Map<String, String> config = new LinkedHashMap<>();
    config.put("samplingRate", "");

    ConfigValidationResult result = ConfigValidator.validate(config);
    assertFalse(result.isValid());
    assertTrue(result.getErrors().get(0).contains("empty"));
  }

  @Test
  void unknownKey_warns() {
    Map<String, String> config = new LinkedHashMap<>();
    config.put("unknownKey123", "value");

    ConfigValidationResult result = ConfigValidator.validate(config);
    assertTrue(result.isValid()); // warnings don't block
    assertTrue(result.hasWarnings());
    assertTrue(result.getWarnings().get(0).contains("Unknown"));
  }

  @Test
  void nullConfig_passes() {
    ConfigValidationResult result = ConfigValidator.validate(null);
    assertTrue(result.isValid());
  }

  @Test
  void emptyConfig_passes() {
    ConfigValidationResult result = ConfigValidator.validate(new HashMap<>());
    assertTrue(result.isValid());
  }

  @Test
  void nonNumericPort_fails() {
    Map<String, String> config = new LinkedHashMap<>();
    config.put("metricsPort", "abc");
    ConfigValidationResult result = ConfigValidator.validate(config);
    assertFalse(result.isValid());
  }

  @Test
  void result_toString_valid() {
    ConfigValidationResult result = ConfigValidationResult.ok();
    assertTrue(result.toString().contains("valid"));
  }

  @Test
  void result_toString_withErrors() {
    ConfigValidationResult result = ConfigValidationResult.error("bad config");
    assertTrue(result.toString().contains("ERRORS"));
  }

  @Test
  void spanExportKeys_recognized() {
    Map<String, String> config = new LinkedHashMap<>();
    config.put("otlpEndpoint", "http://localhost:4318/v1/traces");
    config.put("otlpHeaders", "Authorization=Bearer token");
    config.put("spanExport", "true");
    config.put("spanExportBatchSize", "100");
    config.put("spanExportIntervalMs", "5000");
    config.put("spanExportBufferSize", "10000");

    ConfigValidationResult result = ConfigValidator.validate(config);
    assertTrue(result.isValid());
    assertTrue(result.getErrors().isEmpty());
  }

  @Test
  void invalidSpanExportValues_fail() {
    Map<String, String> config = new LinkedHashMap<>();
    config.put("spanExport", "yes");
    config.put("spanExportBatchSize", "-5");

    ConfigValidationResult result = ConfigValidator.validate(config);
    assertFalse(result.isValid());
    assertEquals(2, result.getErrors().size());
  }

  @Test
  void updateCheckKeys_recognized() {
    Map<String, String> config = new LinkedHashMap<>();
    config.put("updateCheckEndpoint", "https://example.com/version.json");
    config.put("updateCheckIntervalMs", "3600000");
    config.put("updateAutoStage", "true");
    config.put("updateStagingDir", "/tmp/updates");
    config.put("updateHeaders", "Authorization=Bearer token");

    ConfigValidationResult result = ConfigValidator.validate(config);
    assertTrue(result.isValid());
    assertTrue(result.getErrors().isEmpty());
  }

  @Test
  void invalidUpdateCheckValues_fail() {
    Map<String, String> config = new LinkedHashMap<>();
    config.put("updateAutoStage", "yes");
    config.put("updateCheckIntervalMs", "-5");

    ConfigValidationResult result = ConfigValidator.validate(config);
    assertFalse(result.isValid());
    assertEquals(2, result.getErrors().size());
  }

  /** A long that parses but is not positive is rejected on its own, apart from one that is not a number. */
  @Test
  void aNonPositiveLongIsRejected() {
    Map<String, String> config = new LinkedHashMap<>();
    config.put("samplingThreshold", "0");

    ConfigValidationResult result = ConfigValidator.validate(config);

    assertFalse(result.isValid());
    assertTrue(result.getErrors().get(0).contains("samplingThreshold"));
  }

  /** Warnings and a clean result both have something to say when printed. */
  @Test
  void theReportDescribesWarningsAndACleanResult() {
    ConfigValidationResult warned =
        new ConfigValidationResult(java.util.Collections.emptyList(), java.util.Collections.singletonList("odd"));
    assertTrue(warned.toString().contains("WARNINGS"));

    assertTrue(ConfigValidationResult.ok().toString().contains("valid"));
  }

  /** The AI capability's keys are typed: a typo'd cap is rejected, 0 (explicitly unlimited) is not. */
  @Test
  void theAiKeysAreRecognizedAndTyped() {
    Map<String, String> config = new LinkedHashMap<>();
    config.put("aiEnabled", "true");
    config.put("aiDecisionEnabled", "false");
    config.put("aiEndpoint", "http://localhost:11434/v1/chat/completions");
    config.put("aiModel", "qwen");
    config.put("aiTimeoutMs", "20000");
    config.put("aiRateLimit", "0");
    config.put("aiTokenBudget", "9000000000");
    config.put("aiRuleSet", "{\"name\":\"r\",\"confirmedAt\":0.5,\"rules\":[]}");
    ConfigValidationResult result = ConfigValidator.validate(config);
    assertTrue(result.isValid(), result.getErrors().toString());
    assertFalse(result.hasWarnings(), "every ai key must be known");
  }

  @Test
  void aTypoedAiCapIsAnErrorRatherThanSilentlyUnlimited() {
    Map<String, String> config = new LinkedHashMap<>();
    config.put("aiRateLimit", "sixty");
    config.put("aiTokenBudget", "-1");
    ConfigValidationResult result = ConfigValidator.validate(config);
    assertFalse(result.isValid());
    assertEquals(2, result.getErrors().size(), result.getErrors().toString());
  }

  @Test
  void getKnownKeys_notEmpty() {
    assertFalse(ConfigValidator.getKnownKeys().isEmpty());
    assertTrue(ConfigValidator.getKnownKeys().contains("samplingRate"));
  }
}
