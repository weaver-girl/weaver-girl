package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.kafka.KafkaPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import java.time.Duration;
import java.util.Collections;
import java.util.Properties;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

/**
 * The Kafka plugin, exercised against the real {@code KafkaProducer}/{@code KafkaConsumer} classes.
 *
 * <p>There is no broker in this JVM, so the assertions are chosen to be true without one:
 *
 * <ul>
 *   <li>a {@code poll()} on a subscribed consumer with a short timeout returns (empty) — that is a
 *       real body running and a real {@code slow-kafka} published at threshold 0;
 *   <li>a {@code send()} on a producer that has been closed throws — that is a real body failing and
 *       a real {@code kafka-error} published through {@code onException}, which is the half of the
 *       advice a threshold-0-only test never reaches.
 * </ul>
 *
 * <p>The negative control repeats the poll above a threshold it cannot reach and requires no
 * {@code slow-kafka}. Both producer and consumer are closed in {@code finally}, and every delay is
 * short, so a misconfigured consumer cannot hang the suite.
 */
class KafkaPluginEndToEndTest extends HarnessSupport {

  private static final String PRODUCER = "org.apache.kafka.clients.producer.KafkaProducer";
  private static final String CONSUMER = "org.apache.kafka.clients.consumer.KafkaConsumer";

  @Test
  void aRealPollPublishesSlowKafka() throws Exception {
    try (PluginTestHarness harness =
        harness().config("kafka", "slowThreshold", "0").install(new KafkaPlugin())) {
      assertTrue(harness.isActive("kafka"), "KafkaProducer must activate the plugin");
      harness.weave(Class.forName(CONSUMER));

      KafkaConsumer<String, String> consumer = newConsumer();
      try {
        consumer.subscribe(Collections.singletonList("harness-topic"));
        ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(20));
        assertEquals(0, records.count());
      } finally {
        consumer.close(Duration.ofMillis(100));
      }

      InterceptorEvent poll = eventOfMethod("kafka", "slow-kafka", "poll");
      assertNotNull(poll, "a real poll() must publish slow-kafka\n" + record());
      assertEquals("KafkaConsumer", poll.getClassName());
    }
  }

  @Test
  void aPollBelowTheThresholdPublishesNothing() throws Exception {
    try (PluginTestHarness harness =
        harness().config("kafka", "slowThreshold", "100000").install(new KafkaPlugin())) {
      harness.weave(Class.forName(CONSUMER));

      KafkaConsumer<String, String> consumer = newConsumer();
      try {
        consumer.subscribe(Collections.singletonList("harness-topic"));
        assertEquals(0, consumer.poll(Duration.ofMillis(20)).count());
      } finally {
        consumer.close(Duration.ofMillis(100));
      }

      assertNull(
          event("kafka", "slow-kafka"),
          "a poll under the threshold must not publish slow-kafka\n" + record());
    }
  }

  @Test
  void aSendOnAClosedProducerPublishesKafkaError() throws Exception {
    try (PluginTestHarness harness =
        harness().config("kafka", "slowThreshold", "0").install(new KafkaPlugin())) {
      harness.weave(Class.forName(PRODUCER));

      KafkaProducer<String, String> producer = newProducer();
      producer.close();
      try {
        assertThrows(
            IllegalStateException.class,
            () -> producer.send(new ProducerRecord<String, String>("harness-topic", "k", "v")),
            "a send() on a closed producer must throw");
      } finally {
        // close() is idempotent; call it once more so a failed throw cannot leak the producer.
        producer.close(Duration.ofMillis(100));
      }

      InterceptorEvent error = eventOfMethod("kafka", "kafka-error", "send");
      assertNotNull(error, "a failing send() must publish kafka-error\n" + record());
      assertEquals("KafkaProducer", error.getClassName());
    }
  }

  /** A producer that never reaches the broker: the send path is what is under test, not delivery. */
  private static KafkaProducer<String, String> newProducer() {
    Properties properties = new Properties();
    properties.put("bootstrap.servers", "127.0.0.1:1");
    properties.put("max.block.ms", "0");
    properties.put("delivery.timeout.ms", "1000");
    properties.put("request.timeout.ms", "500");
    properties.put("linger.ms", "0");
    properties.put("key.serializer", StringSerializer.class.getName());
    properties.put("value.serializer", StringSerializer.class.getName());
    return new KafkaProducer<String, String>(properties);
  }

  /** A consumer against no broker: the poll body runs and returns empty, which is all the test needs. */
  private static KafkaConsumer<String, String> newConsumer() {
    Properties properties = new Properties();
    properties.put("bootstrap.servers", "127.0.0.1:1");
    properties.put("group.id", "harness");
    properties.put("default.api.timeout.ms", "100");
    properties.put("request.timeout.ms", "100");
    properties.put("key.deserializer", StringDeserializer.class.getName());
    properties.put("value.deserializer", StringDeserializer.class.getName());
    return new KafkaConsumer<String, String>(properties);
  }
}
