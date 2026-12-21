---
title: Scripted Tools (TypeScript)
---

# Scripted Tools (TypeScript)

A **scripted tool** is a custom Trailblaze tool authored in TypeScript that drops into a
**trailmap** (a directory of Trailblaze configuration that groups a target app with the
tools that drive it) with no Kotlin code, no Gradle build, and no per-tool YAML
descriptor. You declare the tool's inputs (and optional structured result) as TypeScript
interfaces, write the handler against the typed `ctx.tools.<name>(args)` composition
surface, and the framework takes care of the rest — schema extraction, IDE typings, MCP
registration, dispatch.

This page is the per-tool reference. **If you're starting from zero, read
[Your First Trailmap](your-first-trailmap.md) first** — it walks an empty directory all
the way to a passing run, and that walkthrough is the natural lead-in to the material
on this page. Come back here for the per-tool authoring details once your workspace is
running.

### Vocabulary cheat sheet

You'll see these terms throughout the page; here's the cheat sheet so you can read
straight through without context-switching:

| Term | What it means |
|---|---|
| **target** | An app under test (iOS Contacts, your team's web checkout flow). |
| **trailmap** | A directory that groups one target with the tools, system prompt, and trails that drive it (`trails/config/trailmaps/<id>/`). |
| **trail** | A `.yaml` test file (`blaze.yaml` + optional `<device>.trail.yaml` recording) that exercises a target. |
| **`trailblaze` CLI** | The single binary you run. On first invocation it boots a local **daemon** that holds the device session and dispatches tools. Restart the daemon when you change a trailmap; everything else (typings, schema extraction, test runs) flows through the CLI. |
| **driver** | The framework's adapter for one platform — `ios-host` for iOS Simulator, `playwright-native` for browsers, etc. A target picks which drivers it supports under `platforms.<p>.drivers:`. |
| **host vs on-device** | "Host" is the developer machine running the daemon and CLI. "On-device" is the emulator / simulator / browser the trailmap drives. The `requiresHost: true` spec flag keeps an in-process tool host-only (skips on-device registration); it does not change the runtime. |
| **QuickJS** | The embedded JavaScript engine the daemon uses to dispatch `.ts` tools in-process (no subprocess fork, no Node `node_modules`). Tools needing full Node-compatible APIs select the Bun subprocess via `runtime: subprocess` in their descriptor. |
| **MCP** | Model Context Protocol — the wire protocol the daemon uses to advertise tools to the agent. Scripted tools register through this automatically; you never touch the protocol directly. |

See [Getting Started](getting_started.md) for install + first-device pairing.

The worked references throughout this page are the two example trailmaps in the OSS tree:

- **[`examples/ios-contacts/`](https://github.com/block/trailblaze/tree/main/examples/ios-contacts)**
  — drives Apple's built-in iOS Contacts app through 9 scripted tools (search, open,
  create, delete, verify, plus a composition example). See
  [`README`](https://github.com/block/trailblaze/blob/main/examples/ios-contacts/README.md)
  for the workspace-level walkthrough.
- **[`examples/wikipedia/`](https://github.com/block/trailblaze/tree/main/examples/wikipedia)**
  — drives live `en.wikipedia.org` through Playwright Native with 9 scripted tools
  (search, articles, language switching, banner dismissal, structure verification, plus
  a composition example). See
  [`README`](https://github.com/block/trailblaze/blob/main/examples/wikipedia/README.md)
  for the workspace-level walkthrough.

Both trailmaps ship the canonical shape this page documents: one `.ts` per tool, no
sibling YAML, typed inputs, TSDoc-as-description, composition via `ctx.tools`.

## The shape

A scripted tool is a single `.ts` file containing a `trailblaze.tool<I, O>(spec, handler)`
export. The export name IS the tool name the LLM will see. Everything the framework needs
— the tool's input schema, its result shape, its description, its platform/driver gates —
is derived from the `.ts` file itself: the type parameters, the spec object, and the TSDoc
above the binding.

The example below imports a few helpers (`SELECTORS`, `articleUrl`, `nonEmptyString`)
from `./wikipedia_shared` — that's a sibling module **you write**, not a framework
import. Every trailmap that has more than one tool ends up wanting a `*_shared.ts`
helper to keep selectors and constants out of individual tool bodies; see
[Shared helpers](#shared-helpers) below for what goes in it. The framework treats it as
a plain TypeScript module — it has no `trailblaze.tool(...)` export, so it doesn't
register as a tool.

```ts
// examples/wikipedia/trails/config/trailmaps/wikipedia/tools/wikipedia_web_openArticle.ts
import { trailblaze } from "@trailblaze/scripting";
import { SELECTORS, articleUrl, nonEmptyString } from "./wikipedia_shared";  // ← author-written helpers

export interface OpenArticleArgs {
  /** Title of the Wikipedia article to open. Defaults to "Wikipedia". */
  title?: string;
}

/**
 * Open a Wikipedia article by title and verify its heading is visible.
 */
export const wikipedia_web_openArticle = trailblaze.tool<OpenArticleArgs>(
  { supportedPlatforms: ["web"] },
  async (input, ctx) => {
    const title = nonEmptyString(input.title, "Wikipedia");

    await ctx.tools.web_navigate({ action: "GOTO", url: articleUrl(title) });
    await ctx.tools.web_verifyElementVisible({ ref: SELECTORS.firstHeading });

    return `Opened "${title}".`;
  },
);
```

That's the whole tool. There is no `wikipedia_web_openArticle.yaml`, no `inputSchema:`
block to maintain in two places, no `name:` to keep in sync. The export name is
`wikipedia_web_openArticle`; the framework registers a tool by exactly that name.

Read the full file:
[`wikipedia_web_openArticle.ts`](https://github.com/block/trailblaze/blob/main/examples/wikipedia/trails/config/trailmaps/wikipedia/tools/wikipedia_web_openArticle.ts).

### What the framework derives from this one file

| From | Becomes |
|---|---|
| The export name (`wikipedia_web_openArticle`) | The tool's dispatchable identifier; an entry on `ctx.tools` for sibling tools to compose; the name you use in `trailmap.yaml` (`exports:`, `excluded_tools:`). |
| The TSDoc above `export const` | The tool's LLM-facing description (and IDE hover text on `ctx.tools.wikipedia_web_openArticle(...)`). |
| The `<I, O>` type parameters | The tool's input JSON Schema and (when O is given) typed result shape. Per-field TSDoc on each interface property becomes that field's JSON Schema `description`. |
| The spec object (`{ supportedPlatforms, requiresHost, ... }`) | Registration gates and metadata hints carried into the runtime tool descriptor. |
| The handler body | The runtime behavior. |

### Three overloads, simplest-to-richest

The most common form is **#1 (typed input, string return)** — that's what every UI-driving
tool in the worked examples uses. The others trade pieces away or add structured returns
when the tool's contract calls for them.

```ts
// 1. Typed input, string return — the workhorse for "drive UI, report what happened".
//    This is what 90%+ of scripted tools end up looking like.
export const search = trailblaze.tool<SearchArgs>(
  { supportedPlatforms: ["web"] },
  async (input, ctx) => { /* ... */ return `Searched for "${input.query}".`; },
);

// 2. Typed input AND typed result — when the tool returns structured data callers
//    consume programmatically (rare; usually you want a human-readable string).
export const getAppMetadata = trailblaze.tool<EmptyInput, AppMetadata>(
  async (_, ctx) => ({ version: "1.0.3", buildNumber: 142 }),
);

// 3. No input, string return — the trivial smoke-test form. Defaults to
//    TInput = {}, TResult = string.
export const ping = trailblaze.tool(async () => "pong");
```

The spec object is also optional — pass it as the first positional argument when the tool
needs gating (`supportedPlatforms`, `requiresHost`, etc.); omit it for a bare-handler
shape:

```ts
// Bare-handler — no spec.
trailblaze.tool<Args>(async (input, ctx) => { ... });

// With spec.
trailblaze.tool<Args>(
  { supportedPlatforms: ["ios"] },
  async (input, ctx) => { ... },
);
```

The analyzer requires **named type references** for the `<I, O>` slots — inline
primitives like `<{q: string}, string>` are rejected. Declare an interface (or import
`EmptyInput` for the no-input case) and pass its name.

## Wiring a tool into a trailmap

A trailmap is the unit that groups a target with the tools that drive it. Layout:

```
my-workspace/trails/config/
├── trailblaze.yaml                          # workspace anchor
└── trailmaps/
    └── wikipedia/
        ├── trailmap.yaml                    # target manifest (display_name, platforms)
        ├── wikipedia-system-prompt.md       # optional LLM tool-selection guidance
        └── tools/
            ├── wikipedia_shared.ts          # shared helpers (selectors, label constants)
            ├── wikipedia_web_openArticle.ts # one tool per file
            ├── wikipedia_web_searchAndOpenFirstResult.ts
            └── ...
```

The trailmap manifest doesn't need to list the tools. The loader walks `tools/` for
every `.ts` that exports a `trailblaze.tool(...)` declaration and puts each one on the
target; its own `supportedPlatforms` / `supportedDrivers` scope it to platforms and drivers. To
keep a tool off — a typed demo or a work-in-progress draft — name it under
`platforms.<p>.excluded_tools:`:

```yaml
# examples/wikipedia/trails/config/trailmaps/wikipedia/trailmap.yaml (excerpt)
id: wikipedia
target:
  display_name: Wikipedia (en)
  system_prompt_file: wikipedia-system-prompt.md
  platforms:
    web:
      drivers: [playwright-native, playwright-electron]
      tool_sets:
        - web_core
        - web_verification
        - memory
      excluded_tools:
        - wikipedia_typed_demo
        - wikipedia_conditional_action_demo
```

Files in `tools/` that are imported as helpers (`wikipedia_shared.ts`) but don't export a
tool are ignored by the loader. `target.tools:` and `platforms.<p>.tools:` still work,
but listing a tool there is redundant. Sharing a tool with other trailmaps stays
explicit: list it under `exports:`. See
[Trailmaps → Per-file scripted tools](trailmaps.md#per-file-scripted-tools) for the
exclusion rules.

See [Trailmaps](trailmaps.md) for the full manifest schema (dependencies, defaults,
toolsets, waypoints).

## Typed inputs

The input interface is the source of truth for the parameter schema. Per-field TSDoc
becomes per-field JSON Schema `description`. The analyzer also picks up JSDoc tags like
`@default` and turns them into schema defaults — the runtime fills missing fields from
those defaults before the handler sees `input`:

```ts
export interface SearchAndOpenFirstResultArgs {
  /** Query to type into the search box. */
  query?: string;
  /** Heading text to assert on the opened article. Defaults to `query`. */
  expectedHeading?: string;
  /** Submit the search and verify the article. Default true; false only types the query. */
  openFirstResult?: boolean;
}
```

The runtime validates `args` against the derived schema before the handler runs. If the
agent sends a malformed payload (wrong type, missing required field), the dispatch fails
fast with a `ValidationError` envelope that names the offending fields — the LLM can
self-correct on the next round without crashing inside the handler.

For typed structured returns, declare a second type parameter. Both type parameters
must be **named type references** — the analyzer rejects inline type literals (e.g.
`<{title: string}, ArticleMetadata>`) in the `<I, O>` slots, so declare an interface
for the input even when it has one field:

```ts
export interface DescribeArticleArgs {
  title: string;
}

export interface ArticleMetadata {
  title: string;
  lengthBytes: number;
}

export const wikipedia_web_describeArticle = trailblaze.tool<DescribeArticleArgs, ArticleMetadata>(
  { supportedPlatforms: ["web"] },
  async (input, ctx) => {
    // ... read the page ...
    return { title: input.title, lengthBytes: 12345 };
  },
);
```

Arrays as **interface fields** flow through the analyzer normally
(`filters: string[]`). Arrays as the **top-level type parameter** need a named alias
(`type ItemList = Item[]`) — the analyzer requires a named root type for the `<I, O>`
slots.

For the no-input case, import `EmptyInput`:

```ts
import { trailblaze, type EmptyInput } from "@trailblaze/scripting";

export const wikipedia_web_openMainPage = trailblaze.tool<EmptyInput>(
  { supportedPlatforms: ["web"] },
  async (_, ctx) => { /* ... */ return "Opened main page."; },
);
```

## The spec object

The spec carries the framework hints that used to live under `_meta: { trailblaze/... }`
in the legacy YAML descriptor. Every field is optional:

| Field | Purpose |
|---|---|
| `description?: string` | Optional LLM-facing description. When set, takes precedence over the TSDoc above the `export const` (and a YAML sidecar's `description:`, if any, still takes precedence over both — see [Where the description comes from](#where-the-description-comes-from)). Use when you want a tighter agent-facing string than the TSDoc and don't want to maintain a sidecar YAML. |
| `supportedPlatforms?: ("web" \| "android" \| "ios" \| "desktop")[]` | Registration gate. Tool is only registered for sessions whose platform matches. Empty/omitted = all platforms. |
| `requiresHost?: boolean` | Hide an in-process tool from on-device Android. Only needed when an Android tool calls a host-only tool like `exec`. Not a runtime selector. |
| `supportedDrivers?: string[]` | Registration gate, finer-grained than `supportedPlatforms`. Use when a tool depends on driver-specific capabilities (e.g. `"playwright-native"` only). |
| `requiredClassifiers?: string[]` | Registration gate on the session device's classifier. The tool registers only when the device's classifiers include every listed segment — `["rig"]` registers on a device classified `android-phone-rig`, not on `android-phone`. Use for tools that need hardware or infrastructure only some devices have. A tool listing with no connected device still shows the tool. Empty/omitted = any device. |
| `runtime?: "inProcess" \| "subprocess"` | Where the handler runs; the same values as a descriptor's `runtime:`, which wins when both are set. `"inProcess"` (embedded QuickJS) is the default. Must be a string literal: an unreadable or unknown value fails the build rather than silently running in-process. For `"subprocess"`, still set `runtime: subprocess` in a descriptor YAML as well: the in-process APK packagers decide what to bundle from the descriptor and don't read the spec. |
| `sensitiveArgNames?: (keyof TInput)[]` | Argument names whose values are masked in the tool-execution log — see [Keeping a credential out of the session log](#keeping-a-credential-out-of-the-session-log) for exactly what that covers. Not a registration gate. |

### Keeping a credential out of the session log

Every tool call is written to the session log, and that log ships as a CI artifact. So a
tool that takes a password, a session token, or a fetched auth payload leaks it by
default. Name those arguments in `sensitiveArgNames` and the framework replaces each
value with `<redacted>` at the log-encode boundary:

```ts
interface SignInInput {
  email: string;
  password: string;
}

export const signIn = trailblaze.tool<SignInInput, { ok: boolean }>(
  { sensitiveArgNames: ["password"] },
  async ({ email, password }, ctx) => {
    // `password` is the real value here — masking is log-only.
    return { ok: await authenticate(email, password) };
  },
);
```

The names are typed against your input interface, so it stays the single source of truth.
Renaming `password` without updating the list, or misspelling it, is a compile error
rather than a silently-unmasked credential:

```
error TS2820: Type '"passwrod"' is not assignable to type 'keyof SignInInput'.
  Did you mean '"password"'?
```

Six more things worth knowing:

- **The value stays masked where you pass it on.** Typing the password with `inputText`,
  sending it as a broadcast extra or filling it into a web form doesn't put it back in the
  log: once a call declares a value secret, every log written for the session afterwards,
  and the web network capture, masks it too. That reaches values of 8 characters or more;
  a shorter one (a passcode) is masked only in the declaring call's own entry.
- **An argument named like a credential is masked even undeclared.** `password` (and any
  name ending in it), `secret`, `apiKey`, `accessToken`, `sessionToken`, `cookie(s)` and
  similar are treated as declared. A `{{memory}}` token in one is kept, so recordings
  replay. Declare anything else, including passcodes and PINs.
- **Masking is log-only.** Your handler, and the wire encoding that reaches it, still get
  the real value. Only the persisted payload is masked.
- **Names are top-level input keys.** A secret nested inside an object argument isn't
  reached; lift it to a top-level field if it needs masking.
- **A recording made from a masked log carries the placeholder, not the secret.** That's
  intended: re-supply secret material at authoring time (a `{{memory}}` token, say) rather
  than round-tripping it through logs.
- **What's covered is the tool-execution log.** A tool invoked directly over MCP —
  including `trailblaze tool <name> --args …` — has its arguments recorded by the MCP
  request log and the daemon log *before* this masking applies, so those two surfaces
  still carry the real value. Anything your handler writes to stderr is copied into the
  daemon log verbatim too. Replaying a trail doesn't traverse either path. This gap
  predates the declaration and applies equally to Kotlin tools; closing it is tracked
  separately.

The same declaration is available on a YAML descriptor as a top-level
`sensitiveArgNames: [password]` shortcut, and to a Kotlin class-backed tool by
implementing `SensitiveArgsTrailblazeTool` — all three lower to the same
`_meta.trailblaze/sensitiveArgNames` key the runtimes read, and when more than one applies
to a tool their names are **unioned**, never overridden.

Because the cost of getting this wrong is a credential in a shipped artifact, every
ambiguity resolves toward masking. A malformed declaration fails the descriptor at load
time; if one somehow reaches a runtime anyway (a hand-written bundle, an external MCP
server's advertisement — neither passes through descriptor validation), that tool's log
masks **every** argument rather than none.

### Passing a credential to `android_adbShell`

`sensitiveArgNames` masks a whole named value, which is the wrong shape for a shell
command: the credential is one element of `command`, and masking `command` would blank the
entire argv, leaving a log that can't say what ran. So write the command exactly as you
would run it, and list the values that must never be logged in `secrets`:

```ts
await ctx.tools.android_adbShell({
  command: ["su", "root", "service", "call", "com.vendor.deviceauth", "1", "s16", sessionToken],
  secrets: [sessionToken],
});
```

`secrets` changes nothing about what runs. It is a logging declaration: every occurrence
of a listed value is replaced with `<redacted>` and everything around it stays readable.
The log shows the argv with just that one element masked —
`["su", "root", "service", "call", "com.vendor.deviceauth", "1", "s16", "<redacted>"]` —
and `"secrets": ["<redacted>"]`. The device receives the real token.

Three things this covers that argument masking alone does not:

- **The tool's output.** A verify-style read-back (`... get <key>`) returns the value that
  was just written, and a tool's success message is its stdout. Any listed value appearing
  in that output is masked before it becomes the result — and a value need not appear in
  `command` at all for this to apply.
- **Error text.** Every failure path of this tool quotes the command it tried to run, and
  a transport that fails mid-dispatch often quotes it back too. Those are masked as well.
- **The transport's own command log.** Both adb transports log the command line they are
  about to run — before the tool sees any result to scrub — and on the on-device transport
  that line is a base64-packed copy of the whole command. Those logs are captured CI
  artifacts. The value is registered for the duration of the dispatch so both of them mask
  it, including a payload that only carries it once decoded.

Masking is by literal value, in every form the value can reach a log in: as written, and
as shell-escaping rewrote it (a secret holding a `'` arrives quote-doubled). Where two
secrets overlap the longer one is masked first, so neither leaves a remainder behind.

Output masking has a consequence worth designing around: **you cannot read a credential
back and compare it to itself.** A read-back call that lists the same value in `secrets`
gets `<redacted>` as its result, so a `result.includes(token)` check returns false and
reports the write as failed even though it succeeded. Issue the read-back with no
`secrets` — the write is the call that needs masking, and the comparison then runs
against the real returned value. Better still, verify with a command whose output is a
status rather than the secret.

One gap remains, and it is the one [listed above](#keeping-a-credential-out-of-the-session-log):
a direct MCP invocation (`trailblaze tool android_adbShell --args …`) has its arguments
recorded by the MCP request log before any of this masking runs, because that record is
written at the protocol boundary rather than by the tool. Pass a credential from inside a
scripted tool, not on an MCP command line.

Masking is by value, so keep the values distinctive. A one-character or common-word
"secret" (`"1"`, `"true"`) would mask every innocent occurrence of it in that call's
output too. Over-masking is the safe direction to fail, but it makes a log harder to read.

### Where the description comes from

Three places can supply the LLM-facing description for a scripted tool. The framework
resolves them in this order, with the first one that's set winning:

1. **A YAML sidecar's `description:` field** (legacy / per-tool YAML shape).
2. **The spec's `description?:` field** (when set on the `trailblaze.tool(...)` spec).
3. **The TSDoc above the `export const`** (the default, and what every typed example in
   this page uses).

The TSDoc default keeps the IDE-hover text and the LLM-facing description identical by
construction, which is what you want for almost every tool. Reach for spec
`description` when you specifically want to keep implementation notes in TSDoc and ship
a different agent-facing string.

A tool whose spec is `{ supportedPlatforms: ["web"] }` is the
canonical shape for a UI-driving web tool. Mobile UI tools use
`{ supportedPlatforms: ["ios"] }` or `["android"]`. Cross-platform
helpers omit `supportedPlatforms` entirely.

## Composing other tools via `ctx.tools.<name>(args)`

The second argument to every handler is the `ToolContext`. Its `tools` namespace is a
typed Proxy that exposes every tool reachable from this trailmap:

- **Framework primitives** brought in by the trailmap's `platforms.<p>.tool_sets:`
  declarations (e.g. `web_core` → `web_navigate`, `web_click`, `web_type`).
- **Sibling scripted tools** in this trailmap's own `tools/` folder.
- **Transitively-inherited scripted tools** that this trailmap's `dependencies:` publish
  via their own `exports:` field.

Calls are typed by the per-trailmap `trailblaze-client.d.ts` (regenerated on every
`trailblaze check` and on every daemon-aware command):

```ts
// Compose framework primitives:
await ctx.tools.web_type({ ref: SELECTORS.searchInput, text: query });
await ctx.tools.web_click({ ref: SELECTORS.searchSubmit });
await ctx.tools.web_verifyElementVisible({ ref: SELECTORS.firstHeading });

// Compose your own sibling scripted tools (cross-tool composition):
await ctx.tools.contacts_ios_searchContacts({
  query: "Albert Einstein",
  openFirstResult: true,
});
```

The proxy throws on failure — if the inner call fails, `ctx.tools.<name>(...)` throws an
`Error` you can `try`/`catch`. An unknown name is a `tsc` compile error (the typed
surface deliberately omits a generic `callTool` so authors can't bypass type-checking).

The three bullets above describe the **typed** surface — what the generated
`trailblaze-client.d.ts` will let you write. Dispatch at runtime resolves against the
wider global tool registry, so a framework tool that exists on the classpath but is in no
toolset (a hidden selector tool) is dispatchable even though it won't
autocomplete. Prefer listing what you use so the types match what runs.

### Worked composition example

[`contacts_ios_searchAndVerify`](https://github.com/block/trailblaze/blob/main/examples/ios-contacts/trails/config/trailmaps/contacts/tools/contacts_ios_searchAndVerify.ts)
is the canonical composition demo — it doesn't dispatch any iOS primitive directly,
just delegates to two sibling scripted tools and assembles their behaviors into one
higher-level workflow:

```ts
export const contacts_ios_searchAndVerify = trailblaze.tool<SearchAndVerifyArgs>(
  { supportedPlatforms: ["ios"] },
  async (input, ctx) => {
    const query = nonEmptyString(input?.query, "John Appleseed");
    const expectedName = nonEmptyString(input?.expectedName, query);
    const requireFields = filterNonEmptyStrings(input?.requireFields);

    await ctx.tools.contacts_ios_searchContacts({
      query,
      rowText: expectedName,
      openFirstResult: true,
    });

    await ctx.tools.contacts_ios_verifyContactStructure({
      name: expectedName,
      requireFields,
    });

    return requireFields.length > 0
      ? `Searched for "${query}", opened "${expectedName}", and verified fields [${requireFields.join(", ")}].`
      : `Searched for "${query}", opened "${expectedName}", and verified detail screen.`;
  },
);
```

The agent sees one tool-call worth of latency — the whole composition runs inside one
QuickJS invocation. Each sub-tool's selector knowledge, retry behavior, and assertion
shape stays in one place; the wrapper just chooses which primitives to run.

## Calling Kotlin helpers via `ctx.host.<name>(args)`

Some helpers a script needs can only run in Kotlin: reading a sensitive value from agent memory,
calling an internal RPC client, or reading the host's environment. Expose these as **host
functions** instead of hidden tools. A tool call is a step: it's written to the session log and
report (arguments and result included), and it drops the cached screen. A host function call is
neither. The LLM can't see it, and recordings can't capture it.

```ts
const account = await ctx.host.myapp_resolveAccount({ key: "defaults/admin" });
await ctx.tools.inputText({ text: account.email });
```

Calls are typed by the same generated `trailblaze-client.d.ts`. A host function resolves to its
typed result object, not JSON text, and throws an `Error` carrying the function's message on
failure.

**Writing one.** A host function is a `@Serializable` Kotlin class whose properties are its
arguments. It implements `TrailblazeHostFunction<R>` and names itself and its result type with
`@TrailblazeHostFunctionClass`:

```kotlin
@Serializable
@TrailblazeHostFunctionClass(name = "myapp_resolveAccount", result = Account::class)
internal data class ResolveAccount(val key: String) : TrailblazeHostFunction<Account> {
  override suspend fun invoke(context: TrailblazeToolExecutionContext): Account =
    AccountStore.load(key) ?: throw TrailblazeHostFunctionException("No account '$key'.")
}
```

Register it with `trails/config/trailmaps/<trailmap>/host/<name>.host.yaml`:

```yaml
id: myapp_resolveAccount
class: com.example.myapp.ResolveAccount
```

Scripts in that trailmap, and in every trailmap that depends on it, get a typed binding. The
function runs on the JVM that runs the script: the host daemon, or the device when a trail runs
entirely inside a test APK. Argument keys the class doesn't declare fail the call, at any level
of nesting. A host call counts against the same recursion cap as a tool call. Never put a secret
in an exception message, because the script sees it.

Make something a tool only when a trail or the LLM must call it, or its calls must show up as
steps. `os` and `arch` are reserved: they are values on `ctx.host` (see below), so no host function
can use either name.

## Branching on the host computer via `ctx.host.os`

A tool that runs on the host can read which computer that is. `ctx.host.os` is `"macos"`,
`"windows"` or `"linux"`, and `ctx.host.arch` is `"arm64"` or `"x64"` (`null` for any other
architecture). Both are `null` when the tool runs on an Android device, where there is no host
computer. The SDK exports both lists as `TRAILBLAZE_HOST_OS` and `TRAILBLAZE_HOST_ARCH`, so a typo
such as `ctx.host.os === "windwos"` fails type-checking. Use them for what
differs between hosts, such as file paths:

```ts
const sep = ctx.host.os === "windows" ? "\\" : "/";
```

Command names don't need them. `exec` resolves a bare name the way a Windows command prompt does,
so `["adb", "devices"]` runs `adb.exe` and `["sdkmanager", "--list"]` runs `sdkmanager.bat`,
and the same `argv` works on every host. A bare name that isn't on `PATH` fails rather than
running a file from the working directory. A batch file runs through cmd.exe, which would
reinterpret `%`, `!`, `&`, `|`, `<`, `>`, `^` and quotes in its path or arguments, so `exec` refuses such a
call; write `["cmd", "/c", ...]` when you want cmd.exe's reading. Commands also inherit the host's
environment variables.

## Reading what ran via `ctx.history`

`ctx.history` is the session's record of tool calls, written as they happen. A call is in it from
the moment it starts and has its outcome the moment it returns, so a read never misses a call
that has already finished. A trailhead's `teardown` uses it to see what the trail did:

```ts
async teardown(args, ctx, trailRun) {
  const calls = await ctx.history.toolCalls("trail");
  const added = calls.filter((c) => c.name === "myapp_addItem" && c.outcome?.success);
  for (const c of added) await deleteItem(ctx, c.args.itemId as string);
  return { reusable: false, reason: `removed ${added.length} items` };
}
```

- **`toolCalls(section?)`** lists the calls the trail, the AI and the trailhead made, in the order
  they started. Each has `name`, `args`, `rawArgs`, `outcome` (`{ success, message }`, or `null`
  while running), `startedAt` / `endedAt` (epoch ms), `device` (the device binding in a
  multi-device session), `calls`: the calls it made, nested the same way, and `memory`: the
  memory changes it committed, each `{ op: "set", key, value }` or `{ op: "delete", key, value: null }`.
- **`section`** is `"trailhead"` (the setup), `"trail"` (everything after it) or `"teardown"`, for
  the current run; each starts the moment the previous one ends. A section that hasn't started has
  no calls.
- **`formatToolCalls(calls)`** prints them as indented text, for a log line or a report:

  ```
  ✓ myapp_addItem(itemId: "item-1")  2.2s
    ✓ tapOnElement(text: "Add")  0.7s
    = newItemId ← "item-1"
  ✗ assertVisible(text: "item-1")  1.8s  Element not found
  ```

  A memory change prints after the calls the call made, as `= key ← "value"` or `= key deleted`.

- **`args` are what the tool received; `rawArgs` are as written.** A step written as
  `{ id: "{{newItemId}}" }` has `args` `{ id: "item-1" }` and `rawArgs` `{ id: "{{newItemId}}" }`,
  resolved when the call started. Sensitive values stay tokens such as `{{password}}` in both,
  declared sensitive args are masked, and a secret a nested call received already resolved goes
  back to its token.
  `message` has known secret values masked, including one the call replaced while it ran, and is
  capped in length. A tool whose result is a credential (a Kotlin tool implementing
  `SecretResultTrailblazeTool`) succeeds with `message` `"<redacted>"`.
- **`memory` is what a call changed, recorded when it returned.** It compares memory before and
  after the call, so a key set and set back reads as unchanged, and reads never appear. A change a
  nested call made is on that call, not on the one it ran inside; a call that puts back a key a
  nested call changed records that. A scripted tool's `ctx.memory`
  writes commit when it returns successfully, so a failed scripted tool has no changes even if it
  called `ctx.memory.set` first; a Kotlin tool's writes stick, failed or not. Changes a device
  call sends back to the host are on that call. A sensitive key's value is its token, such as
  `{{password}}`, a secret inside another value is masked the same way, and a value is capped in
  length like `message`.
- **Nesting assumes a tool runs its calls one at a time.** Of two calls a tool starts at once
  (`Promise.all`), one can land under the other.
- **Where it works:** `trailblaze run`, the daemon, and trails running inside an Android test APK.
  When the host drives an Android device, a tool that runs on the device appears as one call; the
  calls it makes inside itself are not in the host's record.
- **Limits:** a session keeps its latest 10,000 calls, dropping the oldest finished ones first, and its latest 1,000 sections, dropping the oldest finished run first.
  Steps replayed one at a time over MCP each run as their own run, so there `toolCalls("trail")`
  holds only the latest step; read `toolCalls()` for the whole session.
- **In a test**, stub the read with `client.stubHost("trailblaze.history.toolCalls", { value: [...] })`.
  The value is the host's flat list: each call also has an `id` and the `parentId` of the call it
  ran inside (`null` for a top-level one), which the SDK nests into `calls`.

## Undoing a device change via `ctx.session.addCleanup`

A tool that changes the device (radios, location, a fingerprint, a PIN) reads the current state
and adds the tool call that puts it back before making the change, so a tool that fails halfway is
still undone. Where this runs in the trail, next to the trailhead's setup and teardown, is in
[Trail lifecycle](trail-lifecycle.md).

```ts
const before = await ctx.tools.android_adbShell({ command: ["sh", "-c", READ_RADIOS] });
await ctx.session!.addCleanup((tools) => tools.android_adbShell({ command: ["sh", "-c", restoreRadios(before)] }));
```

- **The builder runs now; its arguments are fixed at this call.** Only the calls it returns run
  at the trail's end, so in the example `restoreRadios(before)` is evaluated here, and changing
  `before` afterwards changes nothing.
- **`tools.<tool>(args)` describes a call; it doesn't run it.** `tools` has the same typed methods as
  `ctx.tools`, so a wrong tool name or argument fails `trailblaze check`. Return one call or a
  list: `(tools) => [tools.a(...), tools.b(...)]` runs them in the order written.
- **Build the cleanup from what this run did.** The builder runs right away, with the values in
  hand now, and Trailblaze stores the calls it returns. They restore what this run saw, whichever
  path it took; nothing has to predict it. The builder can't run tools, so keep it to returning calls.
- **The calls run when the trail ends**: after its last step, before the trailhead's teardown,
  whether the trail passed, failed or was cancelled. Separate `addCleanup`s run newest first. A
  session that runs no trail (MCP, interactive) runs them when the session ends. Each one logs as
  a step and stays out of recordings; a failed one is logged and never changes the verdict. Each
  gets 20s, then is cancelled and the rest run. One still running 5s after that is stuck where
  cancellation can't reach it (adb gone), so the rest are logged as not run rather than started
  beside it.
- **Teardown and reuse see the restored device.** The trailhead's teardown, and its reuse decision,
  run after the undos, so a teardown that needs the network gets it back first. So a trailhead's
  own setup shouldn't add a cleanup for a change its trails depend on: the undo runs at the end of
  the first trail, and a reused trailhead skips setup, so later trails would start without it. Undo
  that change in the trailhead's teardown instead.
- **It works in every runtime**, including on the device: the calls are data, not a closure in
  your tool. A call added more than once on the same device, in one list or across
  several, runs once, at the last point it would have run, so the original state is still restored last.
- **Make an undo set a state, not toggle one** (`svc wifi enable`, not "press the Wi-Fi tile").
  Since a repeated call runs once, two toggles registered with the same args would undo only one
  change.
- A cleanup with several steps is a tool of its own, or an action of the same tool
  (`(tools) => tools.my_tool({ action: "reset" })`).
- **In a test**, `addCleanup` calls the hidden `trailblaze_registerCleanup` tool once: with
  `{ tool, args }` for one call, or `{ calls: [{ tool, args }, ...] }` for a list; stub or assert
  on that call.

## Checking pixels via `ctx.screen.image`

`await ctx.screen.image({ bounds })` returns one rectangle of the screen as RGBA pixels, captured
fresh, for checks the accessibility tree can't answer ("the pane draws dark", "the badge is red").
Throws on a screen that is black everywhere, so a check never passes on pixels that weren't there.

The SDK exports the building blocks `assertRegionColor` is made of, so a pixel check of your own
writes only its rule:

- **Colours**: `parseHex("#006AFF")` and `rgbHex` convert to and from `0xRRGGBB`; `colorCounts(image)`
  counts pixels per colour; `rgbToLab` and `deltaE2000` measure how different two colours look,
  where about 2 is the smallest difference a person notices; `topColorShares` and `percent` format
  evidence.
- **The harness**: `checkRegion(ctx, input, rule, { toolName })` resolves `input.selector` to exactly
  one element, reads its rectangle, applies your `RegionRule` (one image in, a `RuleVerdict` out),
  re-reads until it passes or `input.timeoutMs` runs out, and saves a named screenshot with the
  numbers. "Can't check" (no match, several, an unreadable screen, or a rule returning
  `cantCheckVerdict(...)`) always fails. A failure is a `ToolError` whose `data.code` is a
  `RegionFailureCode`.

```ts
import { checkRegion, percent, RegionOutcome, trailblaze, type TrailblazeNodeSelector } from "@trailblaze/scripting";

interface AssertMostlyBlackInput {
  /** The element whose rectangle is checked. It must match exactly one element. */
  selector: TrailblazeNodeSelector;
  /** Names the evidence screenshot. */
  name?: string;
  /** Keep re-reading until this many milliseconds pass. Default 10000. */
  timeoutMs?: number;
}

export const assertMostlyBlack = trailblaze.tool<AssertMostlyBlackInput>({ surfaceToLlm: false }, (input, ctx) =>
  checkRegion(ctx, input, (image) => {
    const share = image.count((r, g, b) => r < 16 && g < 16 && b < 16) / (image.width * image.height);
    return {
      outcome: share >= 0.9 ? RegionOutcome.Passed : RegionOutcome.Failed,
      detail: `${percent(share)} near black (needs ≥ 90%)`,
      measured: { nearBlackPercent: share * 100 },
      thresholds: { minNearBlackPercent: 90 },
    };
  }, { toolName: "assertMostlyBlack" }),
);
```

Declare the input's `selector`, `name` and `timeoutMs` in your tool's own file, as above, rather
than `extends RegionCheckInput`: the tool-definition extractor reads only that file and fails on an
input type imported from the SDK. Passing the input to `checkRegion` still type-checks it.

## Worked examples

### Wikipedia: a typed web tool with conditional UI

[`wikipedia_web_searchAndOpenFirstResult.ts`](https://github.com/block/trailblaze/blob/main/examples/wikipedia/trails/config/trailmaps/wikipedia/tools/wikipedia_web_searchAndOpenFirstResult.ts)
covers the common shape of an action tool that types into a form, optionally submits,
and verifies the destination. `nonEmptyString`, `ensureOn`, and `isWikipediaHostname`
below come from the trailmap's `wikipedia_shared.ts` helper module — typical helpers
for a shared module — see [Shared helpers](#shared-helpers).

```ts
export interface SearchAndOpenFirstResultArgs {
  /** Query to type into the search box. */
  query?: string;
  /** Heading text to assert on the opened article. Defaults to `query`. */
  expectedHeading?: string;
  /** Submit the search and verify the article. Default true; false only types the query. */
  openFirstResult?: boolean;
}

/**
 * Search Wikipedia from the header search box, submit, and verify the
 * resulting article's heading.
 */
export const wikipedia_web_searchAndOpenFirstResult = trailblaze.tool<SearchAndOpenFirstResultArgs>(
  { supportedPlatforms: ["web"] },
  async (input, ctx) => {
    const query = nonEmptyString(input.query, "Trailblazer");
    const expectedHeading = nonEmptyString(input.expectedHeading, query);
    const openFirstResult = input.openFirstResult !== false;

    await ensureOn(ctx, isWikipediaHostname, WIKIPEDIA_MAIN_PAGE);

    await ctx.tools.web_type({ ref: SELECTORS.searchInput, text: query });

    if (!openFirstResult) {
      return `Typed "${query}" into Wikipedia search and stopped (no submit).`;
    }

    await ctx.tools.web_click({ ref: SELECTORS.searchSubmit });
    await ctx.tools.web_verifyElementVisible({ ref: SELECTORS.firstHeading });
    await ctx.tools.web_verifyElementVisible({ ref: `heading "${expectedHeading}"` });

    return `Searched for "${query}" and verified result heading "${expectedHeading}".`;
  },
);
```

### iOS Contacts: a typed mobile tool with structured branching

[`contacts_ios_verifyContactStructure.ts`](https://github.com/block/trailblaze/blob/main/examples/ios-contacts/trails/config/trailmaps/contacts/tools/contacts_ios_verifyContactStructure.ts)
illustrates a verification tool whose contract depends on which fields the caller
demands:

```ts
export interface VerifyContactStructureArgs {
  /** Contact name to assert in the navbar / heading. */
  name?: string;
  /**
   * Optional list of additional field labels the contact must surface — common
   * values: "phone", "mobile", "email", "home", "work". Empty list (the
   * default) skips the field-presence assertions.
   */
  requireFields?: string[];
}

/**
 * Verify the currently-open iOS contact detail screen conforms to an expected
 * shape — name heading visible, plus an optional list of required field
 * labels ("phone", "email", "home", etc.)...
 */
export const contacts_ios_verifyContactStructure = trailblaze.tool<VerifyContactStructureArgs>(
  { supportedPlatforms: ["ios"] },
  async (input, ctx) => {
    const name = nonEmptyString(input?.name, DEFAULT_NAME);
    const requireFields = filterNonEmptyStrings(input?.requireFields);

    await ctx.tools.assertVisibleWithAccessibilityText({ accessibilityText: name });

    if (requireFields.length === 0) {
      return `Verified contact "${name}" detail screen rendered.`;
    }

    const missing: string[] = [];
    for (const field of requireFields) {
      if (!(await textIsVisible(ctx, field))) {
        missing.push(field);
      }
    }
    if (missing.length > 0) {
      throw new Error(
        `contacts_ios_verifyContactStructure: contact "${name}" missing fields: ${missing.join(", ")}.`,
      );
    }
    return `Verified contact "${name}" with fields [${requireFields.join(", ")}].`;
  },
);
```

### Failing with a typed payload: `ToolError`

`throw new Error(message)` is the default failure surface and stays fine for most
tools: the message becomes the step's error text. When downstream consumers need to
*parse* the failure — route it, count it, key triage off it — throw the SDK's
`ToolError` instead and attach a JSON payload via `data`:

```ts
import { ToolError } from "@trailblaze/scripting";

throw new ToolError(`example_tool: staging account ${email} is locked out.`, {
  data: { schema: "example-repo/tool-error/v1", code: "account-state" },
});
```

The message renders everywhere the plain-`Error` message does; the `data` payload
additionally rides the error envelope (`structuredContent`) into the session log and
the report row (`failure_code` is lifted from a top-level string `code`). Trailblaze
never interprets the payload — your repo owns its schema, so include a `schema`
discriminator. A plain `Error`, or a `ToolError` without `data`, produces the same
text-only failure as before.

### Shared helpers

Every trailmap with more than one tool ends up wanting a shared helper module — a
single place to keep label constants, selector definitions, and small validators. Both
example trailmaps follow the same convention:

- iOS Contacts:
  [`contacts_ios_shared.ts`](https://github.com/block/trailblaze/blob/main/examples/ios-contacts/trails/config/trailmaps/contacts/tools/contacts_ios_shared.ts)
  — exports a `LABELS` frozen object with every accessibility label, plus
  `ensureContactsRoot`, `textIsVisible`, `nonEmptyString`, `filterNonEmptyStrings`.
- Wikipedia:
  [`wikipedia_shared.ts`](https://github.com/block/trailblaze/blob/main/examples/wikipedia/trails/config/trailmaps/wikipedia/tools/wikipedia_shared.ts)
  — exports a `SELECTORS` frozen object with every CSS/ARIA selector, plus
  `ensureOn`, `elementIsVisible`, `articleUrl`, and friends.

Helpers take `ctx: ToolContext` directly (no `client` argument) and live in
`*_shared.ts` so the trailmap loader skips them at registration time (they have no
`trailblaze.tool(...)` export).

## Tool descriptions: what the LLM actually sees

The TSDoc on each exported `const` is what the LLM reads to learn what your tool does
(unless you've set a higher-precedence source — see
[Where the description comes from](#where-the-description-comes-from)). Two non-obvious
rules:

- **Don't write "USE THIS TOOL FOR X."** The LLM picks tools by matching the prompt
  against the description's prose. Telling it to "use" the tool reduces the description
  to a single keyword and loses the surrounding context. Describe what the tool *does*
  and include the task patterns it matches — "Search Wikipedia for X / look up Y on
  Wikipedia / find articles about Z" — not "USE THIS WHEN SEARCHING."
- **Match real user phrasing.** If a trail says "open Albert Einstein's contact" but the
  tool description only mentions "navigate to a contact's detail screen," the LLM may
  not connect them. Include the synonyms (open, view, navigate to, look up) that real
  prompts will use.

The same care applies to per-field TSDoc. A `defaults to "John"` note in the field's
docstring becomes the LLM's hint that the field is optional and what the implicit
default looks like.

Per-target **system prompts** complement tool descriptions for the cases where the
agent needs a nudge to prefer your scripted tool over an inline expansion to raw
primitives. Set the path on `target.system_prompt_file:` in `trailmap.yaml` — examples:
[`wikipedia-system-prompt.md`](https://github.com/block/trailblaze/blob/main/examples/wikipedia/trails/config/trailmaps/wikipedia/wikipedia-system-prompt.md),
[`contacts-ios-system-prompt.md`](https://github.com/block/trailblaze/blob/main/examples/ios-contacts/trails/config/trailmaps/contacts/contacts-ios-system-prompt.md).

## Sharing a memory key — `memoryKeys`

A key that several tools share is declared once in a trailmap's or toolset's `memory:` block
(see [Trailmaps — Declaring memory keys](trailmaps.md#declaring-memory-keys)). Reference it
through `memoryKeys`, grouped by the trailmap the key belongs to, rather than repeating the string:

```ts
import { memoryKeys } from "@trailblaze/scripting";

const appearance = ctx.memory.get(memoryKeys.myapp.appearance); // the key "appearance"
```

Typing `memoryKeys.` lists the trailmaps in reach, then each one's keys, with the declaration on
hover. A toolset's keys sit under the trailmap that ships it. The trailmap only says whose key it
is: memory stays one flat namespace, and `memoryKeys.myapp.appearance` is just `"appearance"`.

A key nobody in reach declares is a compile error, so a typo can't fail silently at run time. The
value is the name unchanged, so it costs nothing at run time. `ctx.memory` still takes any string,
so a key nobody declared keeps working.

## IDE typings — `trailblaze check`

Trailblaze emits per-trailmap typings so `ctx.tools.<name>(args)` autocompletes in your
editor with no hand-authored config — no `bun install`, no `node_modules`. After cloning
(or after editing a `trailmap.yaml`), run:

```bash
trailblaze check
```

It vendors the SDK, emits each trailmap's `tools/trailblaze-client.d.ts` (exhaustive types
for every tool that trailmap can dispatch) and a framework-managed `tools/tsconfig.json`,
then type-checks your `tools/*.ts`. Hover any `ctx.tools.<name>` call afterward and the IDE
shows the typed signature and TSDoc; a wrong name or arg shape is a `tsc` error.

You usually don't even run it by hand: the daemon fires the same codegen on every
device-aware command, and the committed workspace `package.json` re-runs it on
`npm install` / `bun install`. **For the workspace layout (what you write vs. what's
generated), what each generated file is for, and which ones to commit, see
[Scripted Tools — Project Layout & Generated Files](scripted-tools-project-layout.md).**

## Matching selectors yourself — `@trailblaze/scripting/matcher`

Most tools let the framework resolve selectors for them (`ctx.tools.tapOn({ ... })`). A tool
that captures a view hierarchy and then decides *which* node to act on can run the same
resolver the framework uses:

```ts
import { resolve, resolveText } from "@trailblaze/scripting/matcher";
import type { TrailblazeNode, TrailblazeNodeSelector } from "@trailblaze/scripting/matcher";

const ADD_ITEM: TrailblazeNodeSelector = { androidAccessibility: { textRegex: "Add item" } };

// `root` is the view-hierarchy root your tool captured. Not exported: every exported symbol in
// a tool file is registered as a tool, so keep helpers module-private.
function addItemLabel(root: TrailblazeNode): string | null {
  const result = resolve(root, ADD_ITEM);
  return result.kind === "singleMatch" ? resolveText(result.node.driverDetail) : null;
}
```

The subpath carries the resolver (`resolve`, `resolveToCenter`), the per-driver node-detail
types and their accessors (`resolveText`, `isInteractive`, `hasIdentifiableProperties`), the
tree/bounds helpers (`aggregate`, `findFirst`, `hitTest`, `boundsContains`, …), and the
selector-grammar types. It is a TypeScript port of Kotlin's
`TrailblazeNodeSelectorResolver`, kept in parity with it.

**Always import it as `@trailblaze/scripting/matcher`, never by a relative path into the SDK
source tree.** A relative import only resolves at the exact directory depth it was written
at, so the moment the trailmap is vendored into another repo — where trailmaps sit at
`trailblaze-config/trailmaps/<id>/tools/` rather than `trails/config/trailmaps/<id>/tools/`
— the same import points above that repo's root and `trailblaze check` fails with
`Cannot find module`. The package specifier is depth-independent: `trailblaze check`
re-derives the `paths` mapping for the trailmap's actual location every time it runs.

## Testing your tool

Pair every `.ts` tool with a sibling `<name>.test.ts` file and tests run through the
mock client + mock context from `@trailblaze/scripting/testing` — no daemon, no device,
no MCP roundtrip:

```bash
trailblaze check                  # materialize + tsc + bun test + trail validation
trailblaze check --no-typecheck   # the same, without tsc
trailblaze check --tests-only     # materialize + bun test, nothing else
```

The mock helpers satisfy the handler signature:

- **`createMockClient()`** — returns a client whose `tools` proxy records every
  `ctx.tools.<name>(args)` call into `client.calls`. Tests assert call order + arg
  shapes against that array. `client.stub(toolName, { textContent, errorMessage })`
  registers a canned response — a non-empty `errorMessage` makes the call throw with
  production's wording, which exercises `try/catch` recovery branches.
  `client.stubSequence(toolName, [response, ...])` answers calls in order, the last one
  repeating, for a tool that re-reads a screen until it changes.
- **`client.stubHost(name, { value } | { error })`** sets what `ctx.host.<name>(...)` resolves
  to or rejects with. Calls are recorded in `client.hostCalls`. A host call with no stub
  rejects, so a test never silently runs against an `undefined` credential.
- **`createMockContext({ platform, sessionId?, target?, memory? })`** — returns a
  context with a no-op logger and sensible test defaults.

Worked composition test from iOS Contacts —
[`contacts_ios_searchAndVerify.test.ts`](https://github.com/block/trailblaze/blob/main/examples/ios-contacts/trails/config/trailmaps/contacts/tools/contacts_ios_searchAndVerify.test.ts):

```ts
import { describe, expect, test } from "bun:test";
import { createMockClient, createMockContext } from "@trailblaze/scripting/testing";

import { contacts_ios_searchAndVerify } from "./contacts_ios_searchAndVerify";

describe("contacts_ios_searchAndVerify", () => {
  test("dispatches searchContacts then verifyContactStructure with the forwarded args", async () => {
    const client = createMockClient();
    const ctx = createMockContext({ platform: "ios" });

    await contacts_ios_searchAndVerify(
      { query: "Apple Inc.", requireFields: ["phone", "email"] },
      ctx,
      client,
    );

    // Two cross-tool dispatches, in order. Neither sub-tool is unrolled —
    // each sub-tool has its own dedicated test file.
    expect(client.calls.map((c) => c.tool)).toEqual([
      "contacts_ios_searchContacts",
      "contacts_ios_verifyContactStructure",
    ]);
    expect(client.calls[0]?.args).toMatchObject({
      query: "Apple Inc.",
      rowText: "Apple Inc.",
      openFirstResult: true,
    });
  });
});
```

Other patterns worth copying live in the same `tools/` directory:

- [`contacts_ios_searchContacts.test.ts`](https://github.com/block/trailblaze/blob/main/examples/ios-contacts/trails/config/trailmaps/contacts/tools/contacts_ios_searchContacts.test.ts)
  — single-tool sequence asserting call order + arg shapes + the "No Results"
  conditional branch.
- [`contacts_ios_verifyContactStructure.test.ts`](https://github.com/block/trailblaze/blob/main/examples/ios-contacts/trails/config/trailmaps/contacts/tools/contacts_ios_verifyContactStructure.test.ts)
  — per-field probe loop + `client.stub` for fault injection.

**Preconditions.** `bun` on PATH (install from https://bun.sh) and a one-time
`trailblaze check` so `tools/tsconfig.json` exists; the CLI's pre-flight surfaces a
directed error pointing back to `trailblaze check` if the file is missing.

## Runtime: QuickJS in-process by default

`.ts` files dispatch through the daemon's in-process QuickJS runtime — no subprocess
fork, sub-millisecond invocation, no `node_modules` resolution. The SDK ships curated
runtime globals (`URL`, `fetch`, `AbortController`, `console`); Node-flavored built-ins
(`node:fs`, `node:child_process`, `node:os`) are not present.

If your tool needs full Node-compatible APIs — `node:fs`, persistent state, native
modules — select the **host subprocess** runtime by setting `runtime: subprocess` in the
tool's descriptor. The framework spawns a Bun subprocess for that tool's invocations,
where the Node surface exists; the rest of your trailmap stays in-process. Set it in a
`<name>.yaml` descriptor: the spec's `runtime` field selects it too, but the in-process APK
packagers read only the descriptor, so without one they'd bundle the tool for the device:

```yaml
# myapp_writeArtifact.yaml
script: ./myapp_writeArtifact.ts
name: myapp_writeArtifact
description: Write a text artifact on the host.
runtime: subprocess      # host Bun process with Node APIs; host-only
```

```ts
// myapp_writeArtifact.ts
export const myapp_writeArtifact = trailblaze.tool<WriteArtifactArgs>(async (input) => {
  const fs = await import("node:fs/promises");
  await fs.writeFile(input.path, input.body);
  return `Wrote ${input.path}.`;
});
```

**Host-only rules**

- `runtime: subprocess`: host-only. Don't add `requiresHost`.
- `requiresHost: true`: still runs in QuickJS, but only on the host. Use it when an Android
  tool calls a host-only tool like `exec`. It doesn't give the tool Node APIs.
- iOS, web, and desktop tools need neither. They always run on the host.

#### A subprocess tool needs `// @ts-nocheck`

The framework-emitted `tools/tsconfig.json` describes the **on-device** program: `lib: ["ES2022"]`,
no `@types/node`. That's deliberate — a stray `node:fs` in an in-process tool has to fail the
typecheck, because it would fail on the device. But the tsconfig covers every non-test file under
`tools/`, and it excludes only `**/*.test.ts`, so your subprocess tool lands in that same program and
its Node imports have nowhere to resolve:

```
myapp_writeArtifact.ts(3,21): error TS2307: Cannot find module 'node:fs' or its corresponding type declarations.
myapp_writeArtifact.ts(9,5): error TS2591: Cannot find name 'process'. Do you need to install type definitions for node? Try `npm i --save-dev @types/node` and then add 'node' to the types field in your tsconfig.
```

Opt that one file out with a `// @ts-nocheck` **line comment**, anywhere in the comments above your
first statement. A block comment doesn't work — `/* @ts-nocheck */` suppresses nothing:

```ts
// @ts-nocheck
// Host-only: runs in a Bun subprocess (`runtime: subprocess`), so it uses Node built-ins.
// The framework-emitted tsconfig describes the Node-free on-device program, which this file
// is not part of. Bun executes it; nothing typechecks it.
import * as fs from "node:fs";
```

It's per file, not per directory, so **each** host tool you add needs its own. That's the trade for
keeping the guarantee that matters: an in-process tool that reaches for `node:*` still fails, because
only the files you marked are exempt.

**Be clear about what you gave up.** `@ts-nocheck` suppresses *every* diagnostic in the file, not
just the unresolvable Node imports, and nothing downstream makes up the difference — `bun run` and
`bun test` execute TypeScript, they don't typecheck it. There is no second pass that catches a bad
handler return type or a misused `ctx`; an exempt file's type errors surface when the code path runs.
So keep host tools thin, and cover them with unit tests, which at least *execute* the code. Tests
aren't typechecked either — `**/*.test.ts` is excluded from the emitted program — so the exemption
costs you the same thing on both sides of the file.

If you want a real typecheck for host tools, run a **separate** `tsc` pass over them with `"types":
["node"]`, as your own script outside the emitted program. Don't get there by dropping a
`tsconfig.json` into `host/`: a nested config does silence the errors, but it creates a second
program that nothing else knows about — and tooling that discovers tool directories by the presence
of `tools/tsconfig.json` can read a nested one as "this directory manages its own TypeScript" and
skip the parent, quietly dropping your on-device tools from the check they're there for.

Composition with other tools still works (the proxy routes through the same daemon), so a
host-only tool can call into in-process tools and vice versa. See
[`sampleapp_writeArtifact`](https://github.com/block/trailblaze/blob/main/examples/android-sample-app/trails/config/trailmaps/sampleapp/tools/sampleapp_writeArtifact.yaml)
for a worked example.

For HTTP specifically, you usually don't need a subprocess at all — the in-process
runtime ships a real `fetch`. See
[Scripted Tools — Network Requests](scripted-tools-network-requests.md) for when `fetch`
is enough (almost always) and when a subprocess tool is worth its host-only restriction
and per-call overhead.

## When you still need a sibling YAML

The canonical shape is `.ts`-only. A sibling `<name>.yaml` is still supported in a
handful of escape-hatch cases:

- **Legacy `export async function` tools.** Trailmaps authored before the typed surface
  landed pair each `.ts` with a full descriptor YAML (`name:`, `description:`,
  `inputSchema:`). They keep working unchanged; see
  [Scripted Tools — Legacy Reference](scripted_tools.md) for the schema. Migrate when
  convenient.
- **Multi-tool files.** A `.ts` that exports multiple `trailblaze.tool(...)`
  declarations needs at most one YAML per export to register multiple names against the
  same source file. Most authors keep one tool per file and don't hit this.
- **Build-time bundler interop.** Trailmaps consumed by the Gradle plugin's
  `bundleTrailblazeTrailmap` task (rare — used today by the bundled `clock` trailmap)
  currently need a full descriptor YAML alongside the typed `.ts`. The daemon-time path
  reads the analyzer directly and doesn't need the YAML; the build-time bundler will
  catch up in a follow-up.

If you don't recognize yourself in those three cases, you don't need a YAML — write the
`.ts` and you're done.

## Common errors

| Error | What's wrong |
|---|---|
| `Tool not registered: foo (registered tools: alpha, beta)` | The tool wasn't in the runtime registry when the dispatch fired. Either an `excluded_tools:` entry in `trailmap.yaml` names it, its `supportedPlatforms` doesn't include the session's platform, or the daemon hasn't been restarted since you added the file. Re-run `trailblaze check` and restart the daemon. |
| `ValidationError: tool 'foo' received invalid arguments — /query: must be string` | The agent sent a payload that doesn't match the interface. Often a sign the TSDoc on a field needs sharper guidance, or that a field marked required should be optional. The LLM self-corrects on the next round. |
| `esbuild failed (exit 1) bundling scripted-tool source /path/to/foo.ts` | Syntax error or unresolved import in your `.ts`. The full esbuild stderr follows in the same message. |
| `Tool '<id>' declares a 'tools:' body. YAML-composed tools are no longer supported...` | A `*.tool.yaml` / `*.trailhead.yaml` composes other tool calls in a `tools:` list. Port it to a `.ts` tool (each listed call becomes an `await ctx.tools.<name>({ ... })` line) in the trailmap's `tools/` folder. See [Trailmaps → Tool flavors](trailmaps.md#tool-flavors-which-kind-do-i-write). |
| `Scripted tool 'X' must export a function with that exact name. Found: undefined.` | The export name doesn't match the tool name the runtime is resolving (a `target.tools:` entry or a YAML descriptor's `name:`). Either rename the export or fix that entry. |
| `ctx.tools.<X>` is a `tsc` error in the IDE | The per-trailmap `trailblaze-client.d.ts` is stale or missing. Run `trailblaze check` — the codegen rewrites bindings against the current registry. |

## Where to go next

- **[Your First Trailmap](your-first-trailmap.md)** — workspace-level walkthrough from
  empty directory to running tool.
- **[Trailmaps](trailmaps.md)** — manifest schema, dependencies + defaults, tool
  flavors, discovery + precedence.
- **[Scripted Tools — Project Layout & Generated Files](scripted-tools-project-layout.md)** —
  workspace layout (source vs. generated), what each generated file is for, what to commit,
  and the fresh-clone bootstrap.
- **[Scripted Tools — Network Requests](scripted-tools-network-requests.md)** — making
  HTTP calls from a tool: in-process `fetch` (the default, available on host and
  on-device) vs. a subprocess tool (host-only) for what `fetch` can't reach.
- **[`examples/ios-contacts/README`](https://github.com/block/trailblaze/blob/main/examples/ios-contacts/README.md)**
  / **[`examples/wikipedia/README`](https://github.com/block/trailblaze/blob/main/examples/wikipedia/README.md)**
  — the worked references this page draws from, with their own quick-starts and CI
  notes.
- **[Publishing a Trailmap](publishing-a-trailmap.md)** — when you want to share your
  trailmap with other teams as a vendored bundle or an npm package.
- **[`@trailblaze/scripting` Authoring Vision](devlog/2026-04-22-scripting-sdk-authoring-vision.md)**
  — the conceptual background on why scripted tools exist and how they fit into the
  agent loop.
