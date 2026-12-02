package com.github.cc11001100.weavergirl.core.plugin;

import com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * What the loader knows about the jars it has opened: which are loaded (and with what content), which
 * the last directory scan saw, and the loader each scan entry belongs to.
 *
 * <p>Split out of {@code PluginLoader} so the jar bookkeeping has one home. The <em>lifecycle</em>
 * decisions — unloading plugins, withdrawing their exports, closing a dead loader — stay in
 * {@code PluginLoader}, which reads this registry and acts on it; this class only records state.
 *
 * @since 1.0.0
 */
final class PluginJarRegistry {

  /** What one loaded jar contributed, and the content it had when it was loaded. */
  static final class LoadedJar {
    final List<WeaverPlugin> plugins = new CopyOnWriteArrayList<>();
    volatile long fingerprint;

    LoadedJar(long fingerprint) {
      this.fingerprint = fingerprint;
    }
  }

  /**
   * Jars already loaded, by canonical path. A directory is scanned again when it changes: a jar whose
   * content is unchanged must not be loaded a second time, one whose content changed is loaded again,
   * and one that has disappeared takes its plugins with it.
   */
  private final ConcurrentHashMap<String, LoadedJar> loadedJars = new ConcurrentHashMap<>();

  /**
   * The jars the last directory scan opened, so a plugin's metadata is still reachable once its jar has
   * been loaded. A plugin's exports are read from here when its dependencies are wired.
   */
  private volatile List<PluginJarScanner.PluginJar> scannedJars = Collections.emptyList();

  /** Record the jars the latest directory scan opened. */
  void recordScan(List<PluginJarScanner.PluginJar> jars) {
    scannedJars = jars == null ? Collections.<PluginJarScanner.PluginJar>emptyList() : jars;
  }

  /** The canonical path of {@code file}, which is the key jars are remembered under. */
  static String canonical(File file) {
    try {
      return file.getCanonicalPath();
    } catch (java.io.IOException e) {
      return file.getAbsolutePath();
    }
  }

  /**
   * A fingerprint of the jar's content. A jar rewritten within the same second still gets a different
   * value, so an unchanged jar is skipped and a changed one reloaded.
   */
  static long fingerprint(File file) {
    java.util.zip.CRC32 crc = new java.util.zip.CRC32();
    byte[] buffer = new byte[8192];
    try (java.io.InputStream in = new java.io.FileInputStream(file)) {
      int read;
      while ((read = in.read(buffer)) != -1) {
        crc.update(buffer, 0, read);
      }
    } catch (java.io.IOException e) {
      // Unreadable now, but it may be readable on the next scan. A fingerprint nothing else can produce
      // keeps the jar from being remembered as loaded.
      return System.nanoTime();
    }
    return crc.getValue();
  }

  /** Whether the jar at {@code path} is already loaded with exactly this content. */
  boolean isUnchanged(String path, long fingerprint) {
    LoadedJar loaded = loadedJars.get(path);
    return loaded != null && loaded.fingerprint == fingerprint;
  }

  /** The record for {@code path}, or {@code null} when it is not loaded. */
  LoadedJar get(String path) {
    return loadedJars.get(path);
  }

  /** Remember that {@code path} has just been opened with this content. */
  LoadedJar commitScan(String path, long fingerprint) {
    LoadedJar loaded = new LoadedJar(fingerprint);
    loadedJars.put(path, loaded);
    return loaded;
  }

  /** Drop the record for {@code path}, returning what it contributed, or {@code null} if unknown. */
  LoadedJar removeJar(String path) {
    return loadedJars.remove(path);
  }

  /** Every canonical path currently remembered as loaded. */
  List<String> loadedPaths() {
    return new ArrayList<>(loadedJars.keySet());
  }

  /** Drop {@code plugin} from every loaded jar's contributor list (called when it is unloaded). */
  void removePluginFromJars(WeaverPlugin plugin) {
    for (LoadedJar loaded : loadedJars.values()) {
      loaded.plugins.remove(plugin);
    }
  }

  /** The metadata of the jar {@code plugin} was loaded from, or {@code null} when it declared none. */
  com.github.cc11001100.weavergirl.api.plugin.PluginMetadata metadataFor(WeaverPlugin plugin) {
    for (PluginJarScanner.PluginJar jar : scannedJars) {
      if (jar.classLoader == plugin.getClass().getClassLoader()) {
        return jar.metadata;
      }
    }
    return null;
  }

  /**
   * Forget the scan record of a jar whose loader is gone, so the loader is not pinned by the metadata.
   */
  void forgetScannedJar(ClassLoader loader) {
    if (loader == null) {
      return;
    }
    List<PluginJarScanner.PluginJar> remaining = new ArrayList<>();
    for (PluginJarScanner.PluginJar jar : scannedJars) {
      if (jar.classLoader != loader) {
        remaining.add(jar);
      }
    }
    scannedJars = remaining;
  }
}
