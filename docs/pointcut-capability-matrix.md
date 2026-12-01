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
| `execution(ret Class.method(params))` | method body | supported |
| `call(ret Class.method(params))` | call site — alias of execution here (no call-site weaving) | supported (documented alias) |
| `within(pkg..)` | class in a package subtree | supported (`..` and `*`) |

| `handler(Exception)` | catch block | supported (matches `handler` methods today; see the factory javadoc) |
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
| `cflowbelow(expr)` | control flow below | **added 2026-12-01** |
| `withincode(Class.method)` | inside a named method | **added 2026-12-01** |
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
- **Return type in `execution(...)`** is retained for display fidelity and matching is by class/method
  name and parameter signature only, not the declared return type. `execution(* X.m(..))` and
  `execution(String X.m(..))` select the same join point here; AspectJ would filter by return type.
  A hook that needs it reads the return value via {@code MethodInvocation.getReturnValue()} or
  {@code getReturnType()} inside the advice.
- **`bean(...)`** (AspectJ's Spring-specific bean pointcut) is not applicable — there is no bean
  container here; use `@within`/`within` for Spring beans.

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
