package com.github.cc11001100.weavergirl.api.exporter;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ExporterRegistryTest {

  @AfterEach
  void cleanup() {
    ExporterRegistry.shutdownAll();
  }

  @Test
  void registersActivatesExportsAndReportsHealth() {
    AtomicInteger exports = new AtomicInteger();
    AtomicInteger flushes = new AtomicInteger();
    DataExporter exporter =
        new DataExporter() {
          public String name() { return "test-exporter"; }
          public void init(Map<String, String> config) { assertEquals("v", config.get("k")); }
          public void export(InterceptorEvent event) { exports.incrementAndGet(); }
          public void flush() { flushes.incrementAndGet(); }
          public void shutdown() {}
          public boolean isHealthy() { return true; }
        };
    ExporterRegistry.register(null);
    ExporterRegistry.register(exporter);
    assertSame(exporter, ExporterRegistry.get("test-exporter"));
    assertTrue(ExporterRegistry.getExporterNames().contains("test-exporter"));
    assertFalse(ExporterRegistry.activate("missing"));
    assertTrue(ExporterRegistry.activate("test-exporter"));
    assertTrue(ExporterRegistry.activate("test-exporter"));
    assertEquals(java.util.Collections.singletonList("test-exporter"), ExporterRegistry.getActiveExporterNames());
    ExporterRegistry.initExporter("test-exporter", java.util.Collections.singletonMap("k", "v"));
    ExporterRegistry.initExporter("test-exporter", null);
    ExporterRegistry.exportEvent(null);
    ExporterRegistry.exportEvent(null);
    ExporterRegistry.flushAll();
    assertEquals(0, exports.get());
    assertEquals(1, flushes.get());
    assertEquals(Boolean.TRUE, ExporterRegistry.getHealthStatus().get("test-exporter"));
    ExporterRegistry.deactivate("test-exporter");
    assertTrue(ExporterRegistry.getActiveExporterNames().isEmpty());
    ExporterRegistry.unregister("test-exporter");
    assertNull(ExporterRegistry.get(null));
  }

  /**
   * The instance-based unregister only removes the object it was handed. A later instance registered
   * under the same name survives, its active state survives, and a null or name-less exporter is
   * rejected — all the branches a name-based removal never reaches.
   */
  @Test
  void unregisterByInstanceRemovesOnlyThatExactInstance() {
    DataExporter original =
        new DataExporter() {
          public String name() { return "dup"; }
          public void export(InterceptorEvent event) {}
        };
    DataExporter replacement =
        new DataExporter() {
          public String name() { return "dup"; }
          public void export(InterceptorEvent event) {}
        };

    assertFalse(ExporterRegistry.unregister((DataExporter) null), "null exporter is rejected");
    DataExporter nameless =
        new DataExporter() {
          public String name() { return null; }
          public void export(InterceptorEvent event) {}
        };
    assertFalse(ExporterRegistry.unregister(nameless), "an exporter with no name is rejected");

    ExporterRegistry.register(original);
    ExporterRegistry.activate("dup");
    assertTrue(ExporterRegistry.unregister(original), "the exact registered instance is removed");
    assertNull(ExporterRegistry.get("dup"));
    assertTrue(ExporterRegistry.getActiveExporterNames().isEmpty(), "deactivation follows removal");

    // Re-register under the same name, then try to unregister a *different* instance.
    ExporterRegistry.register(replacement);
    ExporterRegistry.activate("dup");
    assertFalse(
        ExporterRegistry.unregister(original),
        "an older instance must not remove the current one");
    assertSame(replacement, ExporterRegistry.get("dup"));
    assertTrue(ExporterRegistry.getActiveExporterNames().contains("dup"));

    // A second unregister of an already-gone instance is a no-op.
    assertFalse(ExporterRegistry.unregister(original));
  }

  @Test
  void exporterFailuresDoNotEscapeAndShutdownClearsState() {
    DataExporter bad =
        new DataExporter() {
          public String name() { return "bad"; }
          public void export(InterceptorEvent event) { throw new RuntimeException(); }
          public void flush() { throw new RuntimeException(); }
          public void shutdown() { throw new RuntimeException(); }
          public boolean isHealthy() { return false; }
        };
    ExporterRegistry.register(bad);
    assertTrue(ExporterRegistry.activate("bad"));
    ExporterRegistry.exportEvent(
        InterceptorEvent.builder().type("x").className("C").methodName("m").build());
    ExporterRegistry.flushAll();
    assertEquals(Boolean.FALSE, ExporterRegistry.getHealthStatus().get("bad"));
    ExporterRegistry.shutdownAll();
    assertTrue(ExporterRegistry.getExporterNames().isEmpty());
  }
}
