package xyz.block.trailblaze.logs.server.endpoints

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable

/**
 * Response from the status endpoint.
 */
@Serializable
data class CliStatusResponse(
  /** Whether the daemon is running */
  val running: Boolean,
  /** Server port */
  val port: Int,
  /** Number of connected devices */
  val connectedDevices: Int,
  /** Current active session ID, if any */
  val activeSessionId: String? = null,
  /** Uptime in seconds */
  val uptimeSeconds: Long,
  /** Build version of the running daemon (e.g., "v20260413.171351.abc1234 (Internal)") */
  val version: String? = null,
  /**
   * Absolute path to the `trails/config/trailblaze.yaml` workspace anchor the daemon
   * resolved at startup, or `null` if the daemon is running in a scratch workspace
   * (no anchor found via walk-up). The CLI uses this to detect workspace mismatch —
   * when a user runs `trailblaze` from cwd B against a daemon started in cwd A, the
   * daemon still serves cwd A's targets/tools. Comparing this against the cwd-resolved
   * anchor lets the launcher print a prominent warning instead of silently returning
   * stale data.
   */
  val workspaceAnchor: String? = null,
  /**
   * Hex SHA-256 over every non-excluded file under the daemon's resolved
   * `<configDir>/`, captured in-memory at daemon startup
   * (`WorkspaceContentHasher.lastCapturedHash`). Covers `trailmap.yaml`, tool YAMLs,
   * scripted JS/TS, `trailblaze.yaml` itself, toolsets, providers — anything the
   * daemon would read at session start. `null` if the daemon's running scratch
   * (no workspace) or bootstrap hasn't run.
   *
   * The CLI recomputes the same hash for the cwd-resolved workspace at every
   * invocation and warns if they differ — that's the "you edited a workspace file
   * while the daemon was running" drift case the anchor check alone can't catch.
   * Distinct from the daemon's `.bundle.hash` (which only covers manifest files for
   * compile-cache invalidation) — see `WorkspaceContentHasher` kdoc for why both
   * exist.
   */
  val workspaceContentHash: String? = null,
  /**
   * Where each of the daemon's live targets was loaded from: target id → (manifest id of its
   * trailmap and of each dependency → canonical directory, or null for a copy bundled with the CLI).
   * See `ServedTrailmaps.of`. A command whose target the caller's workspace has its own copy of
   * refuses rather than run against the daemon's. `null` from a daemon that predates the field.
   */
  val servedTrailmaps: Map<String, Map<String, String?>>? = null,
  /**
   * Number of active workloads owned by this daemon: trail runs plus attached Companion sessions.
   * Filled in server-side — the desktop app's status provider doesn't set it. External tooling
   * checks this before stopping the daemon so a rebuild or version swap cannot silently kill work.
   */
  val activeRuns: Int = 0,
  /**
   * One human-readable line per in-flight run (trail name, state, age, session, latest
   * progress), matching [activeRuns]. Lets the surfaces that decline to stop a busy daemon
   * tell the developer exactly who is using it.
   */
  val activeRunSummaries: List<String> = emptyList(),
  /**
   * Per-request features this daemon build honors, from [CliDaemonCapabilities]. Stamped
   * server-side (see `ServerEndpoints`) so it describes the running daemon's build rather than
   * whichever app supplied the status.
   *
   * Empty means an older daemon that predates the set — NOT a daemon with no features. The daemon
   * decodes requests with `ignoreUnknownKeys`, so a field it predates is dropped silently and the
   * run falls back to whatever the daemon's own environment says. For a field that only affects
   * logging that is a fine trade; for one that decides WHICH DEVICES a trail drives it is a wrong
   * result reported as a pass, so callers of such fields check here first and refuse to delegate.
   */
  val capabilities: Set<String> = emptySet(),
  /**
   * The daemon's own process id. The launcher's pidfile is not a reliable source for it — a
   * daemon the CLI auto-started from inside a JVM never wrote one — and `trailblaze stop` needs
   * the real pid to confirm the process ended after the port closed.
   */
  val pid: Long? = null,
  /**
   * Always false on a response the daemon itself produced — a daemon that answered is by
   * definition responsive.
   *
   * The field exists so `trailblaze status --json` has one schema for both outcomes: when the port
   * is held but nothing answers `/ping`, the launcher synthesizes `{"running":false,…,
   * "unresponsive":true}` locally, and a script reading the JSON can tell "no daemon" from "a
   * wedged daemon you need to stop" without parsing human text. Declared here so the two
   * producers cannot drift into different key names.
   */
  val unresponsive: Boolean = false,
)

/**
 * Names of per-request features a daemon build honors, advertised on
 * [CliStatusResponse.capabilities].
 *
 * A capability earns a name here when a request field can be dropped SILENTLY by an older daemon
 * and the result would still look like a pass. Fields whose loss is self-announcing (a trace level,
 * a workspace anchor) don't need one — the existing version check and the run's own output cover
 * them.
 */
object CliDaemonCapabilities {
  /**
   * The daemon reads [CliRunRequest.deviceBindings] and [CliRunRequest.deviceConfiguration] — i.e.
   * `trailblaze run --bind` / `--configuration` select this run's device set. A daemon without this
   * would fall back to its startup `TRAILBLAZE_DEVICE_BINDINGS`, driving the devices some earlier
   * lane bound and passing.
   */
  const val PER_RUN_DEVICE_BINDINGS = "run.device-bindings"

  /**
   * The daemon's `session` tool reads the SAVE action's `configuration` argument and synthesizes a
   * multi-device cast from a named-device roster — i.e. `trailblaze session save --configuration`
   * names the saved configuration. A daemon without this drops the argument silently and saves the
   * session without a cast, keyed by the launch device's classifier — a wrong file reported as a
   * pass.
   */
  const val SESSION_SAVE_CONFIGURATION = "session.save-configuration"

  /**
   * The daemon reads [CliRunRequest.snapshotBaselineRef] and
   * [CliRunRequest.snapshotBaselineThresholdPercent] — i.e. `trailblaze run --snapshot-baseline`
   * compares this run's snapshots against a previous run's. A daemon without this drops both and
   * runs the trail with no comparison at all, reporting the green of a check that never ran.
   */
  const val SNAPSHOT_BASELINE = "run.snapshot-baseline"

  /** The daemon honors the run-scoped locale/variant device classifier override. */
  const val DEVICE_CLASSIFIER = "run.device-classifier"

  /**
   * A web run honors the classifier override (it picks the recording leg and labels the session)
   * and opens its browser in `TRAILBLAZE_WEB_LOCALE` when the trail declares no `locale:`. A daemon
   * without this replays a Spanish web lane's English leg in an English browser and passes, so a
   * locale lane checks for it before running.
   */
  const val WEB_LOCALE = "run.web-locale"

  const val PLAYWRIGHT_BROWSER_CHECK = "run.playwright-browser-check"

  /** The daemon exposes Trail Runner's Companion authoring routes. */
  const val COMPANION = "companion"

  /**
   * The daemon refuses to run a target from another copy of a trailmap the caller's workspace has,
   * reading [CliRunRequest.callerWorkspaceDir] for a run. A daemon without this drops that field and
   * runs whatever copy it loaded — a bundled one, say — so a trail passes on code nobody is editing.
   */
  const val WORKSPACE_TRAILMAPS = "workspace-trailmaps"

  /**
   * The daemon reads [CliRunRequest.trailheadReuse], so `trailblaze loop --reuse-trailhead` asks
   * for reuse, and refuses it for the pass after a failed one even with the daemon's
   * `TRAILBLAZE_TRAILHEAD_REUSE` on. A daemon without this drops the field: the loop's reuse
   * silently never happens, or with that env var on, a pass after a failure reuses a setup from
   * before it.
   */
  const val TRAILHEAD_REUSE = "run.trailhead-reuse"

  const val VERIFIED_DEVICE_CLEANUP = "run.verified-device-cleanup"

  /** Every capability this build honors. */
  val ALL: Set<String> = setOf(
    PER_RUN_DEVICE_BINDINGS,
    SESSION_SAVE_CONFIGURATION,
    SNAPSHOT_BASELINE,
    DEVICE_CLASSIFIER,
    WEB_LOCALE,
    COMPANION,
    WORKSPACE_TRAILMAPS,
    TRAILHEAD_REUSE,
    VERIFIED_DEVICE_CLEANUP,
  )
}

/**
 * Endpoint to get daemon status.
 * GET [CliEndpoints.STATUS]
 */
object CliStatusEndpoint {

  fun register(
    routing: Routing,
    statusProvider: suspend () -> CliStatusResponse,
  ) = with(routing) {
    get(CliEndpoints.STATUS) {
      try {
        val status = statusProvider()
        call.respond(HttpStatusCode.OK, status)
      } catch (e: Exception) {
        call.respond(
          HttpStatusCode.InternalServerError,
          CliStatusResponse(
            running = false,
            port = 0,
            connectedDevices = 0,
            uptimeSeconds = 0,
          )
        )
      }
    }
  }
}
