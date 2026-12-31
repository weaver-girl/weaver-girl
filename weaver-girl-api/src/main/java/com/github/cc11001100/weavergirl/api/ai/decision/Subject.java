package com.github.cc11001100.weavergirl.api.ai.decision;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One thing that can be judged.
 *
 * <p>A feature describes its subject as plain text (what the finding, the hook or the slow call is)
 * plus optional structured signals — the numbers a deterministic rule scores on. The decision base
 * does not know what an "IAST finding" or a "hook" is; it judges whatever the feature hands it.
 * That is what lets the same base serve triage, hook generation, span governance and a sampling
 * policy without any of them knowing about the others.
 *
 * <p>Immutable and cheap to build; a judgement keyed on it can be cached by {@link
 * CachingDecisionEngine} because every field it could read is part of the subject.
 *
 * @since 1.2.0
 */
public final class Subject {

  private final String id;
  private final String category;
  private final String description;
  private final String payload;
  private final Map<String, Object> signals;

  private Subject(Builder builder) {
    this.id = builder.id;
    this.category = builder.category;
    this.description = builder.description;
    this.payload = builder.payload;
    this.signals =
        builder.signals == null
            ? java.util.Collections.<String, Object>emptyMap()
            : java.util.Collections.unmodifiableMap(
                new LinkedHashMap<>(builder.signals));
  }

  /**
   * Starts a subject.
   *
   * @return a builder
   */
  public static Builder builder() {
    return new Builder();
  }

  /** @return a stable identifier for this subject, for caching and correlation */
  public String getId() {
    return id;
  }

  /**
   * A feature-defined class of subject, for example a vulnerability kind or a hook kind; a
   * deterministic rule keys on it.
   *
   * @return the category, or null when the feature does not name one
   */
  public String getCategory() {
    return category;
  }

  /** @return the plain-text description the model reads */
  public String getDescription() {
    return description;
  }

  /**
   * The value the judgement looks at — a finding's payload, a slow call's SQL, a candidate
   * pointcut. May contain application data, so a caller decides what goes to a model.
   *
   * @return the payload, or null
   */
  public String getPayload() {
    return payload;
  }

  /** @return the structured signals, in insertion order; never null, possibly empty */
  public Map<String, Object> getSignals() {
    return signals;
  }

  /** Fluent builder for {@link Subject}. */
  public static final class Builder {
    private String id;
    private String category;
    private String description;
    private String payload;
    private Map<String, Object> signals;

    /**
     * Sets the identifier.
     *
     * @param value the id
     * @return this builder
     */
    public Builder id(String value) {
      this.id = value;
      return this;
    }

    /**
     * Sets the category.
     *
     * @param value the category
     * @return this builder
     */
    public Builder category(String value) {
      this.category = value;
      return this;
    }

    /**
     * Sets the description.
     *
     * @param value the description
     * @return this builder
     */
    public Builder description(String value) {
      this.description = value;
      return this;
    }

    /**
     * Sets the payload.
     *
     * @param value the payload
     * @return this builder
     */
    public Builder payload(String value) {
      this.payload = value;
      return this;
    }

    /**
     * Sets the signals.
     *
     * @param value the signals; copied
     * @return this builder
     */
    public Builder signals(Map<String, Object> value) {
      this.signals = value;
      return this;
    }

    /**
     * Adds one signal without disturbing the others.
     *
     * @param key the signal name
     * @param value the signal value
     * @return this builder
     */
    public Builder signal(String key, Object value) {
      if (signals == null) {
        signals = new LinkedHashMap<>();
      }
      signals.put(key, value);
      return this;
    }

    /**
     * Builds the subject.
     *
     * @return the subject
     */
    public Subject build() {
      return new Subject(this);
    }
  }
}
