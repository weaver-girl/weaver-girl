package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Cross-process taint digests: capture from a request scope, restore onto an inbound value. */
class TaintSummariesTest {

  @BeforeEach
  void setUp() {
    Taint.openScope();
  }

  @AfterEach
  void tearDown() {
    Taint.closeScope();
  }

  @Test
  void aRequestScopeCompilesToItsLabels() {
    Taint.tag("q", "http.parameter:q");
    Taint.tag("sid", "http.cookie:sid");
    String digest = TaintSummaries.captureCurrentScope();

    // Order is not part of the contract: the scope's mark table is an IdentityHashMap, so a
    // digest is a *set* of labels, not a sequence. A consumer compares by membership.
    assertEquals(
        new java.util.HashSet<>(Arrays.asList("http.parameter:q", "http.cookie:sid")),
        new java.util.HashSet<>(TaintSummaries.decode(digest)),
        "capture keeps every label text");
  }

  @Test
  void aReceiverRestoresTheDigestOntoItsOwnValue() {
    Taint.tag("q", "http.parameter:q");
    String digest = TaintSummaries.captureCurrentScope();

    // A mark produced in one request scope is the flow the digest carries; restore adds it in this
    // (still the same scope) process, which is the shape a receiver has on arrival.
    String inbound = "local-id";
    assertEquals(1, TaintSummaries.restore(digest, inbound));
    assertTrue(Taint.hasSource(inbound, "http.parameter:q"));
    assertTrue(Taint.isTainted(inbound));
  }

  @Test
  void restoringTwiceDoesNotDuplicateTheMark() {
    Taint.tag("q", "http.parameter:q");
    String digest = TaintSummaries.captureCurrentScope();
    String inbound = "v";

    assertEquals(1, TaintSummaries.restore(digest, inbound));
    assertEquals(0, TaintSummaries.restore(digest, inbound), "a second restore applies nothing new");
    assertEquals(1, Taint.ranges(inbound).size());
  }

  @Test
  void captureOfAValueCarriesOnlyThatValuesFlow() {
    Taint.tag("a", "http.parameter:a");
    Taint.tag("b", "http.parameter:b");

    String digest = TaintSummaries.captureOf("a");
    assertEquals(
        Arrays.asList("http.parameter:a"),
        TaintSummaries.decode(digest),
        "a forwarded value carries its own flow, not the whole request");
  }

  @Test
  void anUnmarkedValueOrRequestAnswersAnEmptyDigest() {
    assertEquals("", TaintSummaries.captureCurrentScope());
    assertEquals("", TaintSummaries.captureOf(null));
    assertEquals("", TaintSummaries.captureOf("clean"));
  }

  @Test
  void aMalformedDigestMarksNothing() {
    String inbound = "v";
    assertEquals(0, TaintSummaries.restore("", inbound));
    assertEquals(0, TaintSummaries.restore(null, inbound));
    assertEquals(0, TaintSummaries.restore("; ; ;", inbound));
    assertFalse(Taint.isTainted(inbound));
  }

  @Test
  void aLabelWithTheSeparatorRoundTrips() {
    String label = "http.parameter:a;b";
    Taint.tag("v", label);
    String digest = TaintSummaries.captureCurrentScope();

    // The separator inside the label is percent-encoded, so it decodes back to one label.
    List<String> decoded = TaintSummaries.decode(digest);
    assertEquals(1, decoded.size());
    assertEquals(label, decoded.get(0));

    String inbound = "other";
    assertEquals(1, TaintSummaries.restore(digest, inbound));
    assertTrue(Taint.hasSource(inbound, label));
  }

  @Test
  void aLabelWithPercentRoundTrips() {
    String label = "http.parameter:100%";
    Taint.tag("v", label);
    String digest = TaintSummaries.captureCurrentScope();
    assertEquals(label, TaintSummaries.decode(digest).get(0));
  }

  @Test
  void aDigestIsCappedSoAHeaderStaysWithinServerLimits() {
    for (int i = 0; i < TaintSummaries.MAX_LABELS * 4; i++) {
      Taint.tag("value-" + i, "http.parameter:p" + i);
    }
    String digest = TaintSummaries.captureCurrentScope();
    List<String> labels = TaintSummaries.decode(digest);

    assertEquals(
        TaintSummaries.MAX_LABELS,
        labels.size(),
        "a digest must not grow past the header budget");
    assertTrue(
        digest.length() < 3000,
        "the capped digest must stay well under a typical 8 KiB header limit: " + digest.length());
  }

  @Test
  void restoreDoesNotMarkACleanValueFromAnEmptyDigestBatch() {
    String inbound = "v";
    TaintSummaries.restore(TaintSummaries.captureCurrentScope(), inbound);
    assertFalse(Taint.isTainted(inbound), "an empty in-scope digest leaves the value clean");
  }
}
