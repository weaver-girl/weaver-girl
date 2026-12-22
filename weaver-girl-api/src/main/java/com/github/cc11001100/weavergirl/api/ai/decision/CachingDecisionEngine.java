package com.github.cc11001100.weavergirl.api.ai.decision;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A decorator that remembers decisions per subject fingerprint.
 *
 * <p>AI judgement — especially a model call — is the expensive part of an AI feature. The same
 * subject (the same finding, the same slow call, the same hook candidate) is usually judged the
 * same way, and a scanner or an agent sees it again and again. This keeps a bounded,
 * time-limited cache in front of any {@link DecisionEngine} so repeated subjects cost nothing
 * after the first judgement.
 *
 * <p>It is deliberately generic: it knows a subject's fingerprint, not what the subject means.
 *
 * <p>Entries expire after {@code ttlMs}; the least recently used is evicted when {@code
 * maxEntries} is reached. Failures are not cached: a throwing delegate propagates and nothing is
 * stored, so a transient model outage does not pin a bad answer.
 *
 * <p>Thread-safe. The cache is guarded by {@code this}; a judgement is not a hot path compared
 * with the call it avoids, so contention is bounded by the model call itself.
 *
 * @since 1.2.0
 */
public final class CachingDecisionEngine implements DecisionEngine {

  private final DecisionEngine delegate;
  private final int maxEntries;
  private final long ttlMs;
  private final Map<String, Cached> cache;

  /**
   * Decorates an engine with a cache.
   *
   * @param delegate the engine to consult on a miss; must not be null
   * @param maxEntries the maximum cached judgements; 0 or negative means 1024
   * @param ttlMs how long a judgement stays valid; 0 or negative means ten minutes
   */
  public CachingDecisionEngine(DecisionEngine delegate, int maxEntries, long ttlMs) {
    if (delegate == null) {
      throw new IllegalArgumentException("delegate");
    }
    this.delegate = delegate;
    this.maxEntries = maxEntries > 0 ? maxEntries : 1024;
    this.ttlMs = ttlMs > 0 ? ttlMs : 600_000L;
    // Access-order LRU: a hit moves the entry to the end, so the eldest is the least recently
    // used one.
    this.cache =
        new LinkedHashMap<String, Cached>(16, 0.75f, true) {
          private static final long serialVersionUID = 1L;

          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
            return size() > CachingDecisionEngine.this.maxEntries;
          }
        };
  }

  @Override
  public String name() {
    return delegate.name();
  }

  /**
   * The wrapped engine. An uninstall/cache boundary needs the delegate to rebuild or withdraw the
   * composition by identity, without reaching into this decorator's field.
   *
   * @return the engine this cache fronts
   */
  public DecisionEngine delegate() {
    return delegate;
  }

  @Override
  public boolean available() {
    return delegate.available();
  }

  @Override
  public Decision evaluate(Subject subject) throws DecisionException {
    String key = fingerprint(subject);
    long now = System.currentTimeMillis();
    synchronized (this) {
      Cached hit = cache.get(key);
      if (hit != null) {
        if (hit.expiresAt > now) {
          return hit.decision;
        }
        cache.remove(key);
      }
    }
    Decision decision = delegate.evaluate(subject);
    if (decision != null) {
      synchronized (this) {
        cache.put(key, new Cached(decision, now + ttlMs));
      }
    }
    return decision;
  }

  /**
   * A stable key for a subject. It lists every field a rule may score on, so two subjects only
   * collide when they would be judged identically. Signals keep their insertion order because it
   * is part of the feature's intent.
   *
   * @param subject the subject to fingerprint
   * @return the key
   */
  static String fingerprint(Subject subject) {
    StringBuilder out = new StringBuilder(64);
    out.append(subject.getId())
        .append('\u0001')
        .append(subject.getCategory())
        .append('\u0001')
        .append(subject.getDescription())
        .append('\u0001')
        .append(subject.getPayload())
        .append('\u0001');
    for (Map.Entry<String, Object> entry : subject.getSignals().entrySet()) {
      out.append(entry.getKey()).append('=').append(entry.getValue()).append('\u0002');
    }
    return out.toString();
  }

  /** A cached judgement and when it stops being valid. */
  private static final class Cached {
    private final Decision decision;
    private final long expiresAt;

    Cached(Decision decision, long expiresAt) {
      this.decision = decision;
      this.expiresAt = expiresAt;
    }
  }
}
