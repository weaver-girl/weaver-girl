# Third-party plugin — the smallest complete example

A weaver-girl plugin built **outside** the reactor, the way somebody who has never seen this
repository would build one. One application class, one plugin class, two files under
`META-INF/`, no `<parent>` and no weaver-girl jar on the application's class path.

| File | What it is |
|---|---|
| `src/main/java/com/example/clock/Clock.java` | The application class. It knows nothing about the plugin. |
| `src/main/java/com/example/clock/ClockDemo.java` | Calls `Clock.now()` three times. |
| `src/main/java/com/example/clock/ClockPlugin.java` | The plugin: an `after` callback that logs each call. |
| `src/main/resources/META-INF/services/com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin` | What `ServiceLoader` reads to find the plugin. |
| `src/main/resources/META-INF/weavergirl-capabilities` | `clock-plugin` — how the agent decides to load the jar at all. |
| `src/main/resources/META-INF/weaver-girl-plugin.properties` | Version, API version, minimum agent version. |
| `src/test/java/com/example/clock/ClockPluginHarnessTest.java` | In-process: the callback fires. |
| `src/test/java/com/example/clock/DistDiscoveryTest.java` | Real `-javaagent` process: the jar is discovered and isolated. |

## Run it

```bash
./run.sh
```

`run.sh` builds the plugin with the Maven wrapper from this repository, unpacks the agent
distribution in `weaver-girl-agent/target/`, copies the plugin jar into its `plugins/` directory,
and starts the demo under `-javaagent`. The output interleaves like this, and that interleaving is
the whole point:

```
[main] INFO weavergirl.plugin.clock-plugin - [clock-plugin] now() returned 1798263469016
ClockDemo: now() = 1798263469016
[main] INFO weavergirl.plugin.clock-plugin - [clock-plugin] now() returned 1798263469016
ClockDemo: now() = 1798263469016
[main] INFO weavergirl.plugin.clock-plugin - [clock-plugin] now() returned 1798263469016
ClockDemo: now() = 1798263469016
ClockDemo: done
```

The plugin's line comes **before** the value it printed, because the callback runs on the method's
exit path — the hook fired, and `ClockDemo` never mentions the plugin.

Use `AGENT_ZIP=/path/to/weaver-girl-agent-<version>-dist.zip ./run.sh` to run against a released
distribution instead of the locally built one.

## Build and test

```bash
../../mvnw -f pom.xml verify
```

Tests, in the order they run:

1. `ClockPluginHarnessTest` — attaches the weaving agent to the test JVM, installs the plugin
   through the agent's lifecycle, weaves `Clock`, and asserts three ticks. Skips (does not fail)
   when a JVM forbids self-attachment.
2. `DistDiscoveryTest` — unpacks the agent distribution, copies the built jar into its `plugins/`
   directory, starts a real JVM with `-javaagent`, and asserts:
   - `Plugin clock-plugin loaded successfully` in the agent's log;
   - one `[clock-plugin] now() returned …` line per call, three in all;
   - beside the 142 shipped jars with `enabledPlugins=clock-plugin,method-timing`, the load
     summary reads `2 succeeded, 0 inactive, 0 failed) out of 2 discovered` — a parser that
     dropped the comma-separated tail would keep one, and a loader that ignored markers would
     keep all 143;
   - in a directory holding only this jar, the load summary reads `1 succeeded, 0 inactive,
     0 failed) out of 1 discovered` — which only holds if the loader read
     `META-INF/weavergirl-capabilities` from the jar.
   - Both runs put only `Clock` and `ClockDemo` on the application class path, so the plugin can
     only have come out of the jar in `plugins/`.

   Both cases skip (do not fail) when `weaver-girl-agent/target/*-dist.zip` does not exist, because
   this example builds from released artifacts and cannot build the agent itself.

## Why it is laid out this way

- **`weaver-girl-api` is `provided`.** The agent carries the contract classes and loads them
  parent-first, so a plugin jar that bundles its own copy breaks the single-copy invariant.
  `PluginVerifier` refuses such a jar at load time.
- **`weaver-girl-testkit` is `test`.** It is a harness, not something the plugin ships.
- **The coordinates are JitPack's** (`com.github.weaver-girl.weaver-girl:…:v1.1.0`), because the
  released artifacts live there today. Swap them for the Central coordinates once publishing moves.
- **The demo runs off a stripped class directory, not `target/classes` and not the plugin jar.**
  A deployment never puts a plugin jar on the application's class path, and `target/classes` as a
  whole would carry `ClockPlugin` plus its `META-INF/services` entry — the agent's bootstrap would
  then find the plugin through SPI on its own loader, load it twice and prove nothing about the jar
  in `plugins/`. `run.sh` and `DistDiscoveryTest` therefore copy `Clock.class` and `ClockDemo.class`
  into a fresh directory and put only that on the class path.
- **The metadata file is filtered.** `plugin.version=${project.version}` becomes `1.0.0` through
  resource filtering — the agent reads that number, so an unfiltered placeholder would be wrong
  metadata rather than a cosmetic problem. The `plugin-jar-for-tests` execution packages a
  classifier'd copy before the test phase so the distribution test has bytes to copy.

## Where to go next

- [`docs/plugin-developer-guide.md`](../../docs/plugin-developer-guide.md) — the full plugin contract
  (field and catch builders, `lib/` dependency directories, hot reload).
- [`docs/plugin-catalogue.md`](../../docs/plugin-catalogue.md) — every built-in plugin with the
  libraries it instruments, its configuration keys and its evidence level.
- [weaver-girl-plugin-template](https://github.com/weaver-girl/weaver-girl-plugin-template) — a
  starter project, if you would rather not start from these seven files.
