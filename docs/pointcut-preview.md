# Pointcut preview — what an expression would weave, without loading a class

`PluginContext.previewPointcut(expression, classNames, classLoader)` answers the question an
operator asks before a pointcut goes live, and an assistant asks before it proposes one:

> Which of these classes would this expression weave, and which methods of each?

The answer comes from **the same code the transform path runs** (`SelfWeavePlanner.preview`), over
**class files**, not over loaded classes. Nothing is defined, initialised or class-loaded to produce
it. That is the whole point: the decision that a registration will make must be reproducible before
the registration, on the same bytes the JVM would hand the transformer.

## API

```java
PointcutPreviewResult previewPointcut(String expression, List<String> classNames, ClassLoader loader)
```

The default implementation (`PluginContext`'s) returns
`PointcutPreviewResult.unsupported(expression)`; `weaver-girl-core` overrides it with
`PointcutPreviewService`. The result carries:

| accessor | meaning |
| --- | --- |
| `expression()` | the expression as given |
| `error()` | non-null when the expression could not be used at all |
| `matchedClasses()` | the dotted names at least one plan selects, derived from `matchedMethods` |
| `matchedMethods()` | `MethodMatch(className, method, descriptor, mode, wildcard)` |
| `notes()` | `ClassNote(className, status, reason)`, one per class that was not simply selected |
| `wouldWeave()` | `error() == null && !matchedMethods().isEmpty()` |
| `isRuntimeOnly()` | the expression cannot be decided statically at all (see below) |

`ClassNote.Status`:

- `EXCLUDED` — the engine never rewrites this class (its own namespace, a JDK namespace, a
  configured exclusion).
- `UNREADABLE` — the class file could not be read from the loader.
- `NO_MATCH` — the file was read and the expression does not select it.
- `UNDECIDABLE` — the file selects the class, but the selection cannot be honoured at weave time
  from the file alone: a runtime-only condition, a `@within`/`@target`/`@this` clause (which needs
  the loaded type), or a signature matcher the engine defers to the retransform path. The class is
  planned again once it is loaded.

A note is also added when **other registered definitions** also select the same class: the preview
evaluates one expression in an otherwise empty registry, so the answer names the competing
registrations instead of pretending the class will carry only the previewed rules.

## HTTP endpoint

```
GET  /pointcuts/preview?expression=<expr>&classes=a.b.C,c.d.E
POST /pointcuts/preview      {"expression": "...", "classes": ["a.b.C", "c.d.E"]}
```

Response:

```json
{
  "expression": "within(\"com.example.api.*\")",
  "error": null,
  "matchedClasses": ["com.example.api.OrderService"],
  "matchedMethods": [
    {"className": "com.example.api.OrderService", "method": "place",
     "descriptor": "(J)V", "mode": "STANDARD", "wildcard": false}
  ],
  "wouldWeave": true,
  "runtimeOnly": false,
  "notes": [
    {"className": "com.example.api.Legacy", "status": "NO_MATCH",
     "reason": "the expression does not select this class"}
  ]
}
```

`405` for any method other than GET/POST, `400` for a missing expression, a missing class list, a
list over the cap (512), or an expression the parser rejects — that last case carries the parser's
own message, so a syntax error is an error, never an empty match.

## What the preview does *not* claim

- It reads only the classes you name. It is not a whole-classpath scan; the caller decides the
  candidate set (the endpoint caps it at 512).
- `@within`, `@target`, `@this` and runtime conditions (`args`, `target`, `this`, `@args`,
  `@target`, `@this`, `if`, `cflow`, `withincode`) are reported as `UNDECIDABLE` rather than
  guessed: deciding them from a class file would be a different matcher, and a different matcher
  drifts.
- A class it reads is never defined. There is a test for exactly that: a class whose static
  initializer throws still throws when it is finally loaded, because the preview never triggered it.

## Why "class-wide" is a definition-path question

`within`, `subclassOf`, `implementing`, `@within`, `bean` and a bare `getField`/`setField` select a
class but say nothing about its methods. On the **retransform** path the planner has the loaded
class and emits one plan per real method. On the **definition** path — a class loaded after install,
which is when a plugin's targets are usually first seen — the planner only has the class file. The
method table is read from the transform callback's bytes (`ClassFileMetadata.methodsOf(byte[])`), so
the same expansion applies to a class the class path cannot serve (a library's generated type,
defined from an array).

`-Dweavergirl.weave.definitionPathClassWide=false` turns that expansion off.
`scripts/verify-pointcut-preview.sh` runs `DefinitionPathWildcardTest` with it off and requires a
**failure**, then with it on and requires a pass — that is how the gate proves the expansion is
load-bearing rather than the test being green for another reason.

## Verification

```
bash scripts/verify-pointcut-preview.sh          # full gate: tests, source scan, disabled-expansion run
bash scripts/verify-pointcut-preview.sh --fast   # tests and source scan only
```

The gate reads the surefire reports back class by class (a `-Dtest=` pattern that matches nothing
still exits 0), scans the preview path for any use of a loaded class, and runs the negative
expansion check described above.
