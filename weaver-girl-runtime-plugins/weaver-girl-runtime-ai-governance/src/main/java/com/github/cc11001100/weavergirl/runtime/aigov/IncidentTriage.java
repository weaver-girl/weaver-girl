package com.github.cc11001100.weavergirl.runtime.aigov;

import com.github.cc11001100.weavergirl.api.ai.AiServices;
import com.github.cc11001100.weavergirl.api.ai.AiSupport;
import com.github.cc11001100.weavergirl.api.ai.decision.Decision;
import com.github.cc11001100.weavergirl.api.ai.decision.Subject;
import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventListener;

/**
 * Turns an incident event into a judged subject, off the application's thread.
 *
 * <p>The event bus is the one stream that every capability publishes into — a taint finding, a slow
 * query, an error, an alert — so triage does not need to know each feature. It recognises the types
 * it was configured for (and any type ending in {@code -error}), builds a {@link Subject} from the
 * event's own fields, hands it to {@link AiServices#evaluateAsync}, and publishes the verdict as one
 * {@code ai-decision} event.
 *
 * <p><b>What the model sees.</b> Only the event type, the class and method, the duration and a few
 * bounded attributes — never the whole payload. The base's prompt builder already cuts the payload,
 * and this listener cuts again, so a large request body cannot make a model call unbounded.
 *
 * <p><b>What it never does.</b> It never blocks the publishing thread (the judgement runs on the
 * facade's bounded pool), never throws (a broken model is a skipped judgement), and never changes
 * the original event: the verdict is a separate event on the same bus.
 */
final class IncidentTriage implements InterceptorEventListener {

  /** The longest value of one attribute that reaches the model. */
  static final int MAX_ATTRIBUTE_CHARS = 160;

  private final String pluginName;
  private final String configuredTypes;
  private final boolean allEvents;
  private final com.github.cc11001100.weavergirl.api.ai.decision.RuleSet ruleSet;

  /**
   * Creates a listener.
   *
   * @param pluginName the publishing plugin name, for the verdict event
   * @param eventTypes a comma-separated type list; empty or "all" judges every event
   * @param ruleSet a deterministic rule pack to judge before the model, or null
   */
  IncidentTriage(String pluginName, String eventTypes) {
    this(pluginName, eventTypes, null);
  }

  /**
   * Creates a listener with a rule pack in front of the shared pipeline.
   *
   * @param pluginName the publishing plugin name, for the verdict event
   * @param eventTypes a comma-separated type list; empty or "all" judges every event
   * @param ruleSet a deterministic rule pack, or null
   */
  IncidentTriage(
      String pluginName,
      String eventTypes,
      com.github.cc11001100.weavergirl.api.ai.decision.RuleSet ruleSet) {
    this.pluginName = pluginName;
    String types = eventTypes == null ? "" : eventTypes.trim();
    this.allEvents = types.isEmpty() || "all".equalsIgnoreCase(types) || "*".equals(types);
    this.configuredTypes = types;
    this.ruleSet = ruleSet;
  }

  /** The configured type list, for a startup log line. */
  String eventTypes() {
    return allEvents ? "all events" : configuredTypes;
  }

  @Override
  public void onEvent(InterceptorEvent event) {
    if (event == null || !wants(event)) {
      return;
    }
    // Never judge our own verdict: a triage of a triage would double the model cost and can loop.
    if (com.github.cc11001100.weavergirl.api.ai.AiSupport.DECISION_EVENT_TYPE.equals(event.getType())) {
      return;
    }
    Subject subject = subjectOf(event);
    if (ruleSet != null) {
      Decision deterministic = AiSupport.judge(pluginName, ruleSet, subject);
      if (deterministic != null) {
        // A rule pack that decides keeps the model off the path: deterministic and free of cost.
        AiSupport.publishDecision(pluginName, subject.getId(), deterministic);
        return;
      }
    }
    AiServices.evaluateAsync(
        pluginName,
        subject,
        new AiServices.DecisionCallback() {
          @Override
          public void onDecision(Decision decision) {
            AiSupport.publishDecision(pluginName, subject.getId(), decision);
          }

          @Override
          public void onFailure(String error) {
            // No verdict is not an incident: publishing a "could not judge" event for every
            // dropped model call would flood the bus the triage reads from.
          }
        });
  }

  /**
   * Whether this event is one triage judges.
   *
   * @param event the published event
   * @return true when the type is configured, or ends in {@code -error}, or all events are on
   */
  boolean wants(InterceptorEvent event) {
    String type = event.getType();
    if (type == null || type.isEmpty()) {
      return false;
    }
    if (allEvents) {
      return true;
    }
    if (type.endsWith("-error") || type.equals("error") || type.equals("exception")) {
      return true;
    }
    for (String candidate : configuredTypes.split(",")) {
      if (type.equals(candidate.trim())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Builds the subject the pipeline judges.
   *
   * @param event the incident
   * @return the subject
   */
  static Subject subjectOf(InterceptorEvent event) {
    StringBuilder description = new StringBuilder(96);
    description.append("event ").append(event.getType());
    if (event.getPlugin() != null) {
      description.append(" from plugin ").append(event.getPlugin());
    }
    if (event.getClassName() != null) {
      description.append(" at ").append(event.getClassName());
      if (event.getMethodName() != null) {
        description.append('#').append(event.getMethodName());
      }
    }
    if (event.getDurationMs() > 0) {
      description.append(" took ").append(event.getDurationMs()).append("ms");
    }
    // The most discriminating attribute is the one a feature chose to attach (a sink kind, a SQL
    // statement, an error class). Carry a few, each bounded, so the model has evidence but the
    // request stays small.
    String payload = null;
    java.util.Map<String, String> attributes = event.getAttributes();
    for (java.util.Map.Entry<String, String> entry : attributes.entrySet()) {
      if ("traceId".equals(entry.getKey()) || "spanId".equals(entry.getKey())) {
        continue;
      }
      String value = entry.getValue();
      if (value == null || value.isEmpty()) {
        continue;
      }
      if (
          "sql".equalsIgnoreCase(entry.getKey())
          || "argument".equalsIgnoreCase(entry.getKey())
          || "message".equalsIgnoreCase(entry.getKey())
          || "detail".equalsIgnoreCase(entry.getKey())
          || "exception".equalsIgnoreCase(entry.getKey())
          || "sink".equalsIgnoreCase(entry.getKey())) {
        payload = entry.getKey() + '=' + abbreviate(value);
        break;
      }
    }
    Subject.Builder builder =
        Subject.builder()
            .id(event.getType()
                + '/'
                + (event.getClassName() == null ? "-" : event.getClassName())
                + '/'
                + (event.getMethodName() == null ? "-" : event.getMethodName()))
            .category(event.getType())
            .description(description.toString());
    if (payload != null) {
      builder.payload(payload);
    }
    builder.signal("plugin", event.getPlugin() == null ? "" : event.getPlugin());
    builder.signal("durationMs", event.getDurationMs());
    if (event.getClassName() != null) {
      builder.signal("className", event.getClassName());
    }
    if (event.getMethodName() != null) {
      builder.signal("methodName", event.getMethodName());
    }
    return builder.build();
  }

  /** Cuts one attribute value so a large application value cannot make the request unbounded. */
  private static String abbreviate(String value) {
    if (value.length() <= MAX_ATTRIBUTE_CHARS) {
      return value;
    }
    return value.substring(0, MAX_ATTRIBUTE_CHARS) + "...";
  }
}
