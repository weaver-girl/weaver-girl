# Pointcut capability matrix

Reviewed 2026-12-01. The question: do we support the pointcut vocabulary of the known
aspect-oriented projects, so a hook written for AspectJ / Spring AOP / instrumentor style can be
expressed here?

AspectJ is the reference vocabulary (Spring AOP is mostly an AspectJ subset; the java-agent
instrumentors match per-plugin rather than via a pointcut language). Rows marked **added 2026-12-01**
were missing before this review.

## Supported

| Pointcut | Meaning | Status |
|---|---|---|
| `execution(ret Class.method(params))` | method body; `ret` matched (`*` = any); a concrete `params` list narrows to that signature, `(..)` means any | supported (`ret` + `params` filtering added 2026-12-01) |
| `call(ret Class.method(params))` | call site — alias of execution here (no call-site weaving) | supported (documented alias) |
| `within(pkg..)` | class in a package subtree | supported (`..` and `*`) |

| `handler(Exception)` | catch block | **added 2026-12-12**: a `handler(E)` expression registers a `AdviceMode.CATCH` definition whose `CatchPointcut` carries `E`; the woven method's exception exit dispatches to the configured advice's `onException`. See the note below on its method-exit semantics |
| `@annotation(Ann)` | annotated method | supported |
| `@within(Ann)` | class annotated | supported |
| `@target(Ann)` | target annotated (runtime) | supported |
| `@args(Ann, i)` | argument annotated (runtime) | supported |
| `@this(Ann)` | receiving type annotated (runtime) | **added 2026-12-01** |
| `get(field)` | field read (CFIELD_GET, needs a FieldInterceptor) | **added 2026-12-01** |
| `set(field)` | field write (CFIELD_SET, needs a FieldInterceptor) | **added 2026-12-01** |
| `this(typePattern)` | receiving object type (runtime) | **added 2026-12-01** |
| `target(typePattern)` | invoked object type (runtime) | **added 2026-12-01** |
| `args(typePattern, ..)` | runtime argument types | **added 2026-12-01** |
| `cflow(expr)` | control flow | supported |
| `cflowbelow(expr)` | control flow below | **added 2026-12-01**; call-stack tracking fixed 2026-12-02 (used alone it previously never matched) |
| `withincode(Class.method)` | inside a named method | **added 2026-12-01**; same tracking fix 2026-12-02 |
| `if(condition)` | runtime boolean | supported (lightweight condition language) |
| `&&`, `||`, `!`, `( )` | composition | supported |
| `subclassOf(Class)`, `implementing(Interface)` | type hierarchy | supported |
| `*`, `..`, regex | wildcards | supported; `interceptClassPattern()` is a Java regex, the expression forms use AspectJ `..`/`*` |

## Differences from AspectJ (deliberate, documented)

- **`call(...)`** is an alias of `execution(...)`: this framework weaves the target method body, not
  call sites. A plugin that needs call-site semantics uses an `ARGUMENT_REWRITE`/`@Around` hook.
- **`cflow` vs `cflowbelow`** both evaluate the same *caller-excluding* check here (the existing
  `cflow` implementation predates this review and its behaviour is pinned by a test), so the two
  names differ in spelling only. AspectJ's `cflow` includes the matching join point; to get that
  behaviour use `withincode(...)`, which includes the enclosing frame.
- **`get(...)`/`set(...)`** are expressed through the annotation/`FieldPointcut` API rather than the
  expression string. `execution`/`withincode`/`args`/`target`/`this` cover the method vocabulary.
- **Return type in `execution(...)`** now participates in matching: `execution(String X.m(..))` narrows
  the woven methods to those returning `String` (the transformer adds `returns(...)` from the
  expression), while `execution(* X.m(..))` matches any return type. `ReturnTypeWeavingTest` proves a
  same-named `int` method is not woven.
- **`bean(...)`** (AspectJ's Spring-specific bean pointcut) is not applicable — there is no bean
  container here; use `@within`/`within` for Spring beans.

> **Read "supported" as "syntax accepted, semantics as stated here" — not "identical to AspectJ".**
> The designators above parse and match, but `call` (execution alias), `handler` (
> method-<em>exit</em> exception dispatch, not per-catch-block entry — see below), `bean` (class-name
> match), `get`/`set` (accessor-method weaving), and `if()` (unknown conditions evaluate to true) each
> carry a documented difference. A plugin that needs the exact AspectJ semantics must use the
> annotation/`FieldPointcut` API or an `@Around` hook.
>
> **`handler(E)` note (2026-12-12).** It fires when a matched method exits by throwing `E` (or a
> subclass); the engine weaves the enclosing method and dispatches at its exception exit because the
> JVM offers no per-catch-block hook. So a throw the method catches *internally* is not reported by
> `handler(E)` (it never exits the method) — use the `CATCH` instruction probe for true handler-entry
> reporting. A `handler(E)` with no exception type is skipped (no selectivity).

## Not covered, and why

- **AspectJ-internal pointcuts** (`initialization`, `preinitialization`, `staticinitialization`,
  `withincode` on a nested anonymous body, `@withincode`): `@OnConstructor` and `@OnStaticInit`
  cover the practical cases through the annotation API.
- **Full AspectJ `if()` language**: the condition evaluator handles `args.length` comparisons and a
  small set of forms; complex conditions are the job of an `@Around` hook, which has the invocation.

## Verdict

The **method-level aspect vocabulary** is a superset of what AspectJ and Spring AOP express via
pointcut strings: every method-join-point designator the two expose (execution, within,
@annotation, @within, @target, @args, args, target, this, cflow, cflowbelow, withincode, handler,
if, composition, type hierarchy, wildcards) is here. The gaps are the field-initialization and
bean-container corners, which are covered by the annotation API or are not applicable to a
name-matched hook base. The matrix above is the honest statement — not an unqualified "superset".

## Matching semantics verified end to end (2026-12-01)

- `execution(String X.m(..))` weaves only `String`-returning `m`; a same-named `int` method is not
  woven (`ReturnTypeWeavingTest`).
- `execution(* X.m(int))` produces a SIGNATURE matcher, not a name-only one; `(..)` stays name-only
  (`WildcardRuntimePointcutTest`).
- Bare `java.lang` type names in a parameter list (`String`, `Integer`, ...) are expanded to their
  fully-qualified form so the transformer's binary-name match finds them; other bare names are left
  as-is and fail to match rather than being guessed.

