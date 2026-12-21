// Public entry point for `@trailblaze/scripting`. Authors write:
//
//   import { trailblaze } from "@trailblaze/scripting";
//
//   trailblaze.tool("myTool", { description: "..." }, async (args, ctx) => {
//     // ctx is TrailblazeContext | undefined
//     return { content: [{ type: "text", text: "hello" }] };
//   });
//
//   await trailblaze.run();

import type { RunOptions } from "./run.js";
import type {
  TrailblazeToolHandler,
  TrailblazeToolSpec,
  TrailblazeTrailheadSpec,
  TrailblazeTypedToolSpec,
  TrailheadSpec,
} from "./tool.js";
export { z } from "zod";

export {
  fromMeta,
  type TrailblazeContext,
  type TrailblazeDevice,
  TRAILBLAZE_HOST_ARCH,
  TRAILBLAZE_HOST_OS,
  type TrailblazeHostArch,
  type TrailblazeHostOs,
  type TrailblazeHostPlatform,
  type TrailblazeLogger,
  type TrailblazeLogLevel,
  type TrailblazeMemory,
  type TrailblazeTarget,
} from "./context.js";
export type { TrailblazeCleanupCalls, TrailblazeToolCall, TrailblazeToolSession } from "./session-undo.js";
export {
  memoryKeys,
  type TrailblazeMemoryKey,
  type TrailblazeMemoryKeyArg,
  type TrailblazeMemoryKeysByTrailmap,
} from "./memory-keys.js";
export type {
  SessionEvents,
  SessionEventsCountResult,
  SessionEventsMark,
  SessionEventsQueryOptions,
  SessionEventsQueryResult,
  SessionEventsScan,
  SessionEventsSince,
} from "./session-events.js";
export type { HistorySection, MemoryChange, ToolCall, ToolHistory } from "./history.js";
export { formatToolCalls } from "./history.js";
export type {
  PixelBox,
  PixelPredicate,
  Rgba,
  ScreenImage,
  ScreenImageOptions,
  TrailblazeScreen,
} from "./screen-image.js";
export {
  colorCounts,
  deltaE2000,
  parseHex,
  percent,
  rgbHex,
  rgbToLab,
  topColorShares,
  type ColorShare,
  type Lab,
  type Rgb,
} from "./color.js";
export {
  cantCheckVerdict,
  checkRegion,
  RegionDefaults,
  RegionFailureCode,
  RegionOutcome,
  type RegionCheckInput,
  type RegionCheckOptions,
  type RegionRule,
  type RuleVerdict,
} from "./region-check.js";
export type {
  SurveyRunFinding,
  SurveyRunOptions,
  SurveyRunResult,
  TrailblazeSurveyMap,
  TrailblazeSurveys,
} from "./session-surveys.js";
export type {
  EventMatch,
  EventMatchValue,
  TeardownResult,
  SessionEvent,
  TrailEvents,
  TrailEventsQueryOptions,
  PreviousRun,
  TrailOutcome,
  TrailRun,
} from "./trailhead.js";
export type {
  TrailblazeCallToolResult,
  TrailblazeClient,
  TrailblazeHostFunctionMap,
  TrailblazeHostMethods,
  TrailblazeToolEntry,
  TrailblazeToolMap,
} from "./client.js";
export type { EmptyInput, ToolContext, TrailblazeHost, TypedToolDefinition } from "./tool.js";
export { ToolError } from "./tool-error.js";
// `ctx.tools.ios_simctl` that throws on a non-zero exit or a timeout.
export { simctlOrThrow } from "./ios-simctl.js";
export type { IosSimctlTools } from "./ios-simctl.js";
export {
  captureViewHierarchy,
  ConditionalActionFailedError,
  runConditionalActions,
  type ConditionalAction,
  type ViewHierarchy,
} from "./conditional-action.js";

// Selector-grammar types generated from Kotlin sealed-class sources by
// `:trailblaze-models:generateSelectorsTs`. The `selectors` factory namespace gives
// authors scoped IDE autocomplete (`selectors.androidAccessibility({ textRegex: "Submit" })`)
// equivalent to the literal `{ androidAccessibility: { textRegex: "Submit" } }` shape;
// both forms produce identical `TrailblazeNodeSelector` values. See the file header in
// `generated/selectors.ts` for the regeneration command and CI gate.
export {
  selectors,
  type Bounds,
  type DriverNodeMatchAndroidAccessibility,
  type DriverNodeMatchAndroidMaestro,
  type DriverNodeMatchCompose,
  type DriverNodeMatchIosAxe,
  type DriverNodeMatchIosMaestro,
  type DriverNodeMatchWeb,
  type MatchDescriptor,
  type TrailblazeNodeSelector,
} from "./generated/selectors.js";

// Side-effect import — pulls in the vendored built-in-tool bindings so authors get
// autocomplete / type-checking on framework tools (`tapOnElementBySelector`, `inputText`,
// etc.) the moment they import anything from `@trailblaze/scripting`. The imported file is
// pure declaration merging on `TrailblazeToolMap`; no runtime values are added.
import "./built-in-tools.js";
// Named result types for the installed-apps built-ins — generated from the Kotlin
// @Serializable classes by `:trailblaze-common:generateDtoTs` (BuiltInToolResultTsBindings),
// re-exported the same way as the selector-grammar types above, so a consumer can
// `import type { InstalledApp } from "@trailblaze/scripting"` instead of re-deriving the shape
// from the tool map entry.
export type {
  InstalledApp,
  IosKeychainItem,
  IosKeychainResult,
  IosSimctlResult,
  ListInstalledAppsDetailedResult,
  ListInstalledAppsResult,
  SystemSettingsResult,
} from "./generated/built-in-tool-results.js";
export type { IosKeychainArgs, IosSimctlArgs } from "./built-in-tools.js";
export type {
  RunOptions,
  TrailblazeToolHandler,
  TrailblazeToolSpec,
  TrailblazeTrailheadSpec,
  TrailblazeTypedToolSpec,
  TrailheadSpec,
};

/**
 * Namespace bundle authors import as `trailblaze`, plus the flat `tool` / `run` entry points.
 * Sourced from the FULL profile (`./sub-process.js`) so IDE/typecheck consumers of
 * `@trailblaze/scripting` get the complete authoring surface (typed + imperative `tool`, real
 * `run`). The slim in-process profile (`./in-process.js`) is a separate subpath the bundler
 * aliases to for default-runtime tools — it is not the package main.
 *
 * Test-only helpers (e.g., `_clearPendingTools` in `./tool.js`) are deliberately NOT
 * re-exported here. The SDK's public surface is `tool`, `run`, `fromMeta`, and the type
 * exports above; tests that need internals import from the module's relative path directly.
 */
export { trailblaze, run, tool, trailhead, deviceClassifier } from "./sub-process.js";
export type { DeviceClassifier, DeviceClassifierInput } from "./device-classifier.js";
