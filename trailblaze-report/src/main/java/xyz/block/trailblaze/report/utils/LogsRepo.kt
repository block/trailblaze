package xyz.block.trailblaze.report.utils

import kotlin.math.abs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonElement
import xyz.block.trailblaze.logs.client.SessionStartRecords
import xyz.block.trailblaze.api.ImageFormatDetector
import xyz.block.trailblaze.api.TrailblazeImageFormat
import xyz.block.trailblaze.logs.TrailblazeLogsDataProvider
import xyz.block.trailblaze.logs.client.withVisibleStrings
import xyz.block.trailblaze.logs.client.TrailblazeDeviceClockOffsets
import xyz.block.trailblaze.logs.client.TrailblazeCompactJsonInstance
import xyz.block.trailblaze.logs.client.TrailblazeJsonInstance
import xyz.block.trailblaze.logs.client.TrailblazeLog
import xyz.block.trailblaze.logs.client.TrailblazeLogger
import xyz.block.trailblaze.logs.client.TrailblazeScreenStateLog
import xyz.block.trailblaze.logs.client.deviceClockOffsets
import xyz.block.trailblaze.logs.client.normalizedTimestamp
import xyz.block.trailblaze.logs.client.normalizedToHostClock
import xyz.block.trailblaze.logs.model.HasScreenshot
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.logs.model.SessionInfo
import xyz.block.trailblaze.logs.model.SessionStatus
import xyz.block.trailblaze.logs.model.TrailblazeClockDomain
import xyz.block.trailblaze.logs.model.isInProgress
import xyz.block.trailblaze.report.SkippedTrails
import xyz.block.trailblaze.report.strings.CaptureVideoFrames
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.logs.model.SessionFiles

private typealias TrailblazeSessionId = SessionId

const val DEFAULT_TIMEOUT = 120000L

class LogsRepo(
  val logsDir: File,
  /**
   * Whether we should monitor the filesystem for changes, or just do a single read.
   *
   * Single read is good for analyzing files on disk that won't change.
   */
  private val watchFileSystem: Boolean = true,
  /**
   * When true, all write operations are no-ops. Reads and reactive flows still work normally,
   * so existing sessions (e.g. fixture sessions) remain visible. Use this with [--no-logging]
   * to prevent test runs from polluting the session list.
   */
  val readOnly: Boolean = false,
  /**
   * Cost enrichment function called on every log write and read. Recalculates LLM request
   * costs using the host's pricing config, ensuring on-device logs get accurate pricing
   * regardless of what pricing data was available on the device.
   *
   * Defaults to identity (no enrichment) for backward compatibility.
   *
   * Internal (not private) so `SessionLogSnapshot.capture` can parse with the same enrichment
   * this repo applies.
   */
  internal val costEnricher: (TrailblazeLog) -> TrailblazeLog = { it },
  /**
   * Already-parsed logs to seed the single-read cache with, keyed by session. Only consulted
   * when [watchFileSystem] is false: sessions present in this map skip the init-time disk
   * parse and are cached as-given. Lets a caller that has already parsed a session (e.g. a
   * report snapshot — see `SessionLogSnapshot`) hand the parse to a scoped repo instead of
   * every repo re-reading the same files. Sessions not in the map parse from disk as before.
   */
  private val preParsedLogs: Map<SessionId, List<TrailblazeLog>> = emptyMap(),
  /**
   * Session-wide device→host clock offsets to seed alongside [preParsedLogs], for the same reason
   * the logs are seeded: those logs arrive already normalized, and normalizing spends the evidence
   * an offset is derived from. Without this the report's session view loses the offset the
   * snapshot already measured.
   */
  preDerivedClockOffsetsMs: Map<SessionId, Long> = emptyMap(),
  /**
   * When false, single-read mode skips the init-time parse of every session. The caller is then
   * responsible for reading the sessions it wants ([getLogsForSession], [getSessionInfoDirect]),
   * both of which read from disk on demand.
   *
   * A one-shot command that walks sessions one at a time should set this. Priming parses AND
   * retains every session's full log set — view hierarchies plus the cumulative LLM transcript,
   * which grows quadratically with step count — and doing that across a large logs directory is
   * the heap exhaustion [getSessionInfoSummary] documents. It also happens before the command has
   * resolved which session it was asked about, so naming one session still pays for all of them.
   */
  private val primeSessionCache: Boolean = true,
) : TrailblazeLogsDataProvider {

  // Create a dedicated coroutine scope for background file operations
  private val fileOperationScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

  // Reactive StateFlows for sessions and logs
  private val _sessionsFlow = MutableStateFlow<List<SessionId>>(emptyList())
  val sessionsFlow: StateFlow<List<SessionId>> = _sessionsFlow.asStateFlow()

  // ConcurrentHashMap so reads are lock-free and create-if-absent is atomic via computeIfAbsent.
  // Accessed from the UI (collectAsState), the two init collectors, and external callers
  // (awaitLog, DeviceApiEndpoint), all on separate coroutines.
  private val _sessionLogsFlows = ConcurrentHashMap<SessionId, MutableStateFlow<List<TrailblazeLog>>>()

  /**
   * Last clock offset logged per session — see [logClockOffsetChange]. Declared above [init],
   * which reads sessions during construction and would otherwise find this null.
   */
  private val lastLoggedClockOffset = ConcurrentHashMap<SessionId, String>()

  /**
   * The offsets [getLogsForSession] last derived, per session. Normalizing CONSUMES the evidence —
   * a shifted log is marked `clock: host` — so a reader handed the normalized list can no longer
   * derive them, and the device-log panel still needs them to place logcat lines stamped by the
   * device. Kept here (seeded from [preDerivedClockOffsetsMs]) and republished on
   * [SessionInfo.deviceClockOffsetMs].
   */
  private val sessionWideClockOffsetMs = ConcurrentHashMap<SessionId, Long>(preDerivedClockOffsetsMs)

  // Reactive StateFlow for SessionInfo objects (auto-updates when sessions or their logs change)
  private val _sessionInfoFlow = MutableStateFlow<List<SessionInfo>>(emptyList())
  val sessionInfoFlow: StateFlow<List<SessionInfo>> = _sessionInfoFlow.asStateFlow()

  // Filtered flows for common use cases

  /**
   * Flow of only active/in-progress sessions (status is Started).
   * Automatically updates when sessions start or complete.
   */
  val activeSessionsFlow: StateFlow<List<SessionInfo>> = sessionInfoFlow
    .map { sessions -> sessions.filter { it.latestStatus.isInProgress } }
    .stateIn(fileOperationScope, SharingStarted.Eagerly, emptyList())

  /**
   * Flow of count of active sessions.
   */
  val activeSessionCountFlow: StateFlow<Int> = activeSessionsFlow
    .map { it.size }
    .stateIn(fileOperationScope, SharingStarted.Eagerly, 0)

  // Track jobs watching individual session logs for SessionInfo updates. ConcurrentHashMap so
  // the sessionsFlow collector can snapshot keys concurrently with the activeSessionsFlow
  // collector mutating it. Only the activeSessionsFlow collector writes (single writer).
  private val sessionInfoWatcherJobs = ConcurrentHashMap<SessionId, Job>()

  init {
    // Ensure the logs directory exists
    logsDir.mkdirs()

    // Initialize with current sessions
    _sessionsFlow.value = getSessionIds()

    if (watchFileSystem) {
      // Start watching session list immediately for reactive updates
      startWatchingSessionList()

      // (A) Keep the SessionInfo flow populated/refreshed from the current session-ID list.
      // This is what the UI session list renders and what activeSessionsFlow is derived from.
      // Removed sessions are pruned here implicitly (they drop out of sessionsFlow.value);
      // their cached log flows are cleared by the session-list watcher.
      fileOperationScope.launch {
        sessionsFlow.collect { rebuildSessionInfo() }
      }

      // (B) Manage per-session log watchers off the *active* (in-progress) set rather than
      // the raw session-ID list.
      //
      // Why activeSessionsFlow and not sessionsFlow: a freshly-started session's directory
      // is created before its first log is written, so the sessionsFlow emission that
      // announces it resolves to a null status and the session is dropped from the active
      // set (see scheduleSessionInfoRetry). It only becomes known-in-progress once that
      // retry patches _sessionInfoFlow — an event sessionsFlow never re-emits for, because
      // the session-ID set didn't change. Keying watcher startup on sessionsFlow therefore
      // left newly-started sessions with no per-session watcher: getSessionLogsFlow() stayed
      // frozen at its initial snapshot, so the live Timeline never advanced and the status
      // never flipped to Ended (leaving the device "busy" and Cancel a no-op). activeSessions-
      // Flow re-emits on the retry patch, so the watcher starts as soon as the session is
      // known to be running.
      fileOperationScope.launch {
        activeSessionsFlow.collect { activeSessions ->
          val activeSessionIds = activeSessions.map { it.sessionId }.toSet()

          // Start a watcher + SessionInfo-refresh job for any session that became active
          // and isn't being watched yet. The refresh job is what propagates a running
          // session's log changes (including its eventual Ended transition) into the UI.
          // This collector is the single writer of sessionInfoWatcherJobs; the maps are
          // ConcurrentHashMaps and the create-if-absent work is atomic (computeIfAbsent inside
          // ensureWatchingSession), so no extra lock is needed here.
          activeSessionIds.forEach { sessionId ->
            if (!sessionInfoWatcherJobs.containsKey(sessionId)) {
              ensureWatchingSession(sessionId)
              sessionInfoWatcherJobs[sessionId] = fileOperationScope.launch {
                getSessionLogsFlow(sessionId).collect { rebuildSessionInfo() }
              }
              Console.log("[LogsRepo] Started watching active session: $sessionId")
            }
          }

          // Stop watching sessions that are no longer active (completed or removed), and drop
          // their parsed-log cache: an ended session's flow gets no further updates and the
          // parsed logs (view hierarchies + cumulative LLM transcripts) are the largest retained
          // objects on the heap. getSessionLogsFlow transparently re-reads from disk on next
          // access, so evicting is behavior-neutral for readers.
          val noLongerActive = (sessionInfoWatcherJobs.keys - activeSessionIds).toList()
          noLongerActive.forEach { sessionId ->
            sessionInfoWatcherJobs.remove(sessionId)?.cancel()
            fileWatcherByTrailblazeSession.remove(sessionId)?.stopWatching()
            _sessionLogsFlows.remove(sessionId)
          }
        }
      }

      // (C) Periodic re-evaluation. Everything above is filesystem-event driven, so a session
      // whose process wedged and stopped writing logs never re-emits - it stays frozen at
      // Started in sessionInfoFlow forever, and the abandonment heuristic (which only runs
      // inside rebuildSessionInfo) never gets a chance to flip it to Ended. This tick gives
      // quiet sessions that chance, which in turn lets downstream collectors (e.g. the device
      // manager's session-ended cleanup) release the device a couple of minutes after a wedge.
      fileOperationScope.launch {
        while (isActive) {
          delay(30_000)
          rebuildSessionInfo()
        }
      }
    } else if (primeSessionCache) {
      // Single read mode: read all session logs once and cache them.
      // This avoids redundant disk I/O in the main loop and makes the report
      // resilient to transient I/O failures after initialization.
      _sessionInfoFlow.value = _sessionsFlow.value.mapNotNull { sessionId ->
        val logs = preParsedLogs[sessionId] ?: getLogsForSession(sessionId)
        // Cache the logs so getCachedLogsForSession/getSessionLogsFlow can reuse them
        _sessionLogsFlows[sessionId] = MutableStateFlow(logs)
        buildSessionInfo(logs)
      }
      Console.log("[LogsRepo] Initialized in single-read mode with ${_sessionsFlow.value.size} sessions")
    }
  }

  /**
   * Rebuilds [_sessionInfoFlow] from the current session-ID list. Watched (in-progress)
   * sessions use the cached/reactive path; the rest reuse their existing cached info or fall
   * back to a direct disk read. update{} keeps the read-compute-write atomic so concurrent log
   * events from multiple in-progress sessions don't clobber each other.
   */
  private fun rebuildSessionInfo() {
    _sessionInfoFlow.update { currentInfo ->
      val cachedInfoById = currentInfo.associateBy { it.sessionId }
      val watched = sessionInfoWatcherJobs.keys.toSet()
      sessionsFlow.value.mapNotNull { sid ->
        when {
          sid in watched -> getSessionInfo(sid)
          else -> cachedInfoById[sid] ?: getSessionInfoDirect(sid)
        }
      }
    }
  }

  /**
   * A map of trailblaze session IDs to their corresponding file watcher services.
   */
  private val fileWatcherByTrailblazeSession = ConcurrentHashMap<TrailblazeSessionId, FileWatchService>()

  /**
   * File watcher for the logs directory to monitor session creation/deletion.
   */
  private var sessionListWatcher: FileWatchService? = null

  fun getSessionDirs(): List<File> =
    logsDir.listFiles()
      ?.filter { it.isDirectory && it.name !in NON_SESSION_DIR_NAMES }
      ?.sortedByDescending { it.name }
      ?: emptyList()

  fun getSessionIds(): List<SessionId> = getSessionDirs().map { SessionId(it.name) }

  /**
   * Stops all file watchers and cleans up resources.
   * Call this when you're done with the LogsRepo to allow the JVM to exit cleanly.
   */
  fun close() {
    Console.log("[LogsRepo] Cleaning up resources...")

    // Cancel the coroutine scope first to stop all background operations
    // This prevents concurrent modifications while we clean up
    fileOperationScope.cancel()

    // Stop session list watcher
    sessionListWatcher?.stopWatching()
    sessionListWatcher = null

    // Stop all session watchers - copy values first to avoid ConcurrentModificationException
    val watchersToStop = fileWatcherByTrailblazeSession.values.toList()
    watchersToStop.forEach { it.stopWatching() }
    fileWatcherByTrailblazeSession.clear()

    // Cancel all session info watcher jobs - copy values first to avoid ConcurrentModificationException
    val jobsToCancel = sessionInfoWatcherJobs.values.toList()
    jobsToCancel.forEach { it.cancel() }
    sessionInfoWatcherJobs.clear()

    Console.log("[LogsRepo] Cleanup complete")
  }


  /**
   * Reads log files from disk for the given session.
   *
   * Log filenames use two conventions:
   * - Numbered: `001_TrailblazeSessionStatusChangeLog.json` (from on-device logging)
   * - Hex-hashed: `a1b2c3d4_TrailblazeSessionStatusChangeLog.json`
   *
   * We filter to JSON files whose name starts with a hex character to match both conventions
   * while excluding non-log files like `recording.trail.yaml`.
   *
   * WARNING: This performs disk I/O on every call. Prefer using [getCachedLogsForSession]
   * or [getSessionLogsFlow] for cached/reactive access to avoid repeated disk reads.
   */
  private fun readLogFilesFromDisk(sessionId: SessionId): List<File> = File(logsDir, sessionId.value)
    .listFiles()
    ?.filter { isTrailblazeLogFile(it) }
    ?: emptyList()

  /**
   * Returns a list of logs for the given session ID with caching via the reactive flow.
   * If the session ID is null or the session directory does not exist, an empty list is returned.
   * Creates and populates the flow cache if it doesn't exist yet.
   */
  fun getCachedLogsForSession(sessionId: SessionId?): List<TrailblazeLog> {
    if (sessionId == null) return emptyList()

    // Return from cache if already populated (avoids disk check when volume may be unavailable)
    _sessionLogsFlows[sessionId]?.let { return it.value }

    val sessionDir = File(logsDir, sessionId.value)
    if (!sessionDir.exists()) return emptyList()

    // Get or create the flow (which will read from disk and cache if needed)
    return getSessionLogsFlow(sessionId).value
  }

  /**
   * Returns a list of logs for the given session ID, on ONE timeline and in chronological order.
   * If the session ID is null or the session directory does not exist, an empty list is returned.
   *
   * Device-stamped logs are normalized onto the host clock before sorting, because every consumer
   * of this method treats the result as chronological — the report's log list and storyboard, the
   * CLI's terminal state, the desktop session view — and a device whose clock lags the host's by
   * a second interleaves its logs a second early otherwise. Normalizing here rather than in each
   * consumer is what keeps them agreeing with the recording generator about which step a tool
   * belongs to. It is idempotent, so a consumer that normalizes again is unaffected.
   */
  fun getLogsForSession(sessionId: SessionId?): List<TrailblazeLog> {
    if (sessionId != null) {
      val jsonFiles = readLogFilesFromDisk(sessionId)
      val logs: List<TrailblazeLog> = jsonFiles.mapNotNull {
        parseTrailblazeLogFromFile(it)
      }
      val offsets = logs.deviceClockOffsets()
      if (offsets != null) {
        sessionWideClockOffsetMs[sessionId] = offsets.sessionWideOffsetMs
      } else {
        sessionWideClockOffsetMs.remove(sessionId)
      }
      logClockOffsetChange(sessionId, offsets, logs)
      return logs.normalizedToHostClock(offsets).sortedBy { it.timestamp }
    }
    return emptyList()
  }

  /**
   * Logs a session's derived clock offset the first time it is seen, and again only when it
   * changes. A running session re-reads this list on every log file it writes, so logging
   * unconditionally would bury the daemon log — but never logging leaves a misplaced span with no
   * way to tell an absent offset from a wrong one.
   *
   * A session with device-stamped logs but NO ingestion anchor is reported too: that session reads
   * raw, which looks identical to a session that never needed normalizing until you know the
   * anchors are missing.
   */
  private fun logClockOffsetChange(
    sessionId: SessionId,
    offsets: TrailblazeDeviceClockOffsets?,
    logs: List<TrailblazeLog>,
  ) {
    val described = when {
      offsets != null -> "normalizing device-stamped logs by ${offsets.describe()}"
      logs.any { it.clock == TrailblazeClockDomain.DEVICE } ->
        "device-stamped logs with NO ingestion anchor — reading raw stamps"
      else -> return
    }
    if (lastLoggedClockOffset.put(sessionId, described) != described) {
      // The anchor count rides on the line but NOT on the dedup key: a live session anchors more
      // tools as it runs, and re-announcing offsets that never moved is what buries the log.
      val anchors = offsets?.let { " (min over ${it.anchorCount} ingestion anchors)" }.orEmpty()
      Console.log("[log-clock] ${sessionId.value}: $described$anchors")
    }
  }

  /** One log file decoded with this repo's cost enrichment — see the companion [parseTrailblazeLog]. */
  private fun parseTrailblazeLogFromFile(logFile: File): TrailblazeLog? =
    parseTrailblazeLog(logFile, costEnricher = costEnricher)

  fun deleteLogsForSession(sessionId: SessionId) {
    val sessionDir = File(logsDir, sessionId.value)
    if (sessionDir.exists()) {
      sessionDir.deleteRecursively()
    }
  }

  /**
   * Clears all logs in the logs directory.
   * This will delete all session directories and their contents.
   */
  fun clearLogs() {
    if (logsDir.exists()) {
      logsDir.listFiles().filter { it.isDirectory }.forEach {
        it.deleteRecursively()
      }
    }
  }

  /**
   * Sessions whose run passed `--no-logging`. A device cannot be told the flag, so the server's
   * upload routes check here and discard those sessions' uploads, and this repo writes nothing for
   * them. Never cleared: a device's upload queue can still be draining after its run ends.
   */
  private val loggingDisabledSessions = ConcurrentHashMap.newKeySet<SessionId>()

  fun disableLoggingFor(session: SessionId) {
    loggingDisabledSessions += session
  }

  fun isLoggingDisabledFor(session: SessionId): Boolean = session in loggingDisabledSessions

  private fun writesNothingFor(session: SessionId): Boolean = readOnly || isLoggingDisabledFor(session)

  /**
   * Returns the directory for the given session, creating it if it does not exist.
   * When nothing is written for the session ([readOnly], or logging disabled for it) the directory
   * is returned but NOT created.
   */
  fun getSessionDir(session: SessionId): File {
    val sessionDir = File(logsDir, session.value)
    if (!writesNothingFor(session)) {
      if (!logsDir.exists()) logsDir.mkdirs()
      if (!sessionDir.exists()) sessionDir.mkdirs()
    }
    return sessionDir
  }

  /**
   * Gets a StateFlow for logs of a specific session.
   * The flow will be updated reactively as new logs are written.
   */
  fun getSessionLogsFlow(sessionId: SessionId): StateFlow<List<TrailblazeLog>> {
    return _sessionLogsFlows.computeIfAbsent(sessionId) {
      // Read from disk to initialize the flow (only happens once per session).
      // File watching is NOT started here — only active sessions get watchers,
      // started explicitly via ensureWatchingSession().
      MutableStateFlow(getLogsForSession(sessionId))
    }
  }

  /**
   * Suspends for up to [timeout] (default 5 seconds) waiting for a log of type [T] matching [predicate]
   * to appear in the session logs.
   *
   * Usage: `awaitLog<TrailblazeLog.AgentDriverLog>(sessionId) { it.successful }`
   *
   * @param sessionId The session to watch logs for
   * @param timeout Maximum time to wait for the log (default 5 seconds)
   * @param skipExisting If true, only consider logs that arrive after this call (ignore existing logs)
   * @param predicate Returns true if the log matches
   * @return The matching log, or null if timeout is reached
   */
  suspend inline fun <reified T : TrailblazeLog> awaitLog(
    sessionId: SessionId,
    timeout: Duration = 30.seconds,
    skipExisting: Boolean = true,
    noinline predicate: (T) -> Boolean = { true }
  ): T? = awaitLog(sessionId, T::class, timeout, skipExisting, predicate)

  /**
   * Suspends for up to [timeout] (default 5 seconds) waiting for a log of type [T] matching [predicate]
   * to appear in the session logs.
   *
   * @param sessionId The session to watch logs for
   * @param expectedType The expected log type class
   * @param timeout Maximum time to wait for the log (default 5 seconds)
   * @param skipExisting If true, only consider logs that arrive after this call (ignore existing logs)
   * @param predicate Returns true if the log matches
   * @return The matching log, or null if timeout is reached
   */
  @Suppress("UNCHECKED_CAST")
  suspend fun <T : TrailblazeLog> awaitLog(
    sessionId: SessionId,
    expectedType: KClass<T>,
    timeout: Duration = 5.seconds,
    skipExisting: Boolean = true,
    predicate: (T) -> Boolean = { true }
  ): T? {
    val startIndex = if (skipExisting) getSessionLogsFlow(sessionId).value.size else 0
    ensureWatchingSession(sessionId)

    return withTimeoutOrNull(timeout) {
      getSessionLogsFlow(sessionId)
        .mapNotNull { logs ->
          logs.drop(startIndex)
            .asReversed()
            .firstOrNull { expectedType.isInstance(it) && predicate(it as T) } as? T
        }
        .first()
    }
  }

  /**
   * Ensures a file watcher is running for the given session so its flow gets reactive updates.
   * Creates the flow if it doesn't exist yet. No-op if a watcher is already active or if
   * file system watching is disabled.
   *
   * Public so callers (e.g. the frame-producer activity listener in `DeviceApiEndpoint`) can
   * explicitly request a watcher before subscribing to [getSessionLogsFlow]. Without this
   * guarantee, [getSessionLogsFlow] returns a cached, never-updated empty flow for any
   * session that hasn't had a watcher started another way — newly-created recording sessions
   * fall into this category. Review feedback on PR #3018 caught the cache-vs-watcher race.
   */
  fun ensureWatchingSession(sessionId: SessionId) {
    val flow = _sessionLogsFlows.computeIfAbsent(sessionId) {
      MutableStateFlow(getLogsForSession(sessionId))
    }
    startWatchingSessionForFlow(sessionId, flow)
  }

  /**
   * Starts watching the logs directory for session additions/removals.
   * Emits updates to sessionsFlow.
   */
  private fun startWatchingSessionList() {
    if (!watchFileSystem) {
      Console.log("[LogsRepo] File system watching disabled, skipping session list watcher")
      return
    }
    
    if (sessionListWatcher == null) {
      val watcher = FileWatchService(
        dirToWatch = logsDir,
        debounceDelayMs = 100L, // Faster for session list updates (especially status changes)
      )

      sessionListWatcher = watcher

      // Start watching first, then collect from the Flow
      sessionListWatcher?.startWatching()

      // Collect from the Flow and process events in a separate coroutine
      fileOperationScope.launch {
        try {
          watcher.fileChanges.collect { event ->
            val (changeType, fileChanged) = event
            Console.log("[LogsRepo] Session list event: $changeType ${fileChanged.name}")

            try {
              val currentSessionIds = getSessionIds()
              val previousSessionIds = _sessionsFlow.value

              // Only proceed if the session list actually changed
              if (currentSessionIds.toSet() == previousSessionIds.toSet()) {
                return@collect
              }

              val removedSessions = previousSessionIds.toSet() - currentSessionIds.toSet()
              val addedSessions = currentSessionIds.toSet() - previousSessionIds.toSet()

              // Clean up flows for removed sessions
              removedSessions.forEach { sessionId ->
                _sessionLogsFlows.remove(sessionId)
                lastLoggedClockOffset.remove(sessionId)
                sessionWideClockOffsetMs.remove(sessionId)
              }

              // Update the flow with new session list
              _sessionsFlow.value = currentSessionIds

              // For each newly detected session directory, schedule retries so the
              // session surfaces in _sessionInfoFlow once its first log is written.
              // Directory creation and the first log write are not atomic — the
              // sessionsFlow.collect handler may call getSessionInfoDirect before any
              // log files exist, getting null and silently dropping the session with
              // no retry path. scheduleSessionInfoRetry fixes that by polling until
              // info resolves or a generous deadline is reached.
              addedSessions.forEach { sessionId -> scheduleSessionInfoRetry(sessionId) }
            } catch (e: Exception) {
              Console.log("[LogsRepo] Error processing session list event: ${e.message}")
              e.printStackTrace()
            }
          }
        } catch (e: Exception) {
          Console.log("[LogsRepo] Flow collection ended for session list: ${e.message}")
        }
      }
    }
  }

  /**
   * Schedules a series of retries to surface a newly-detected session once its
   * first log file is written.
   *
   * There is an inherent race between the filesystem event that signals directory
   * creation and the daemon writing the first status log into that directory.
   * [sessionsFlow.collect] calls [getSessionInfoDirect] immediately on detection;
   * if no parseable log exists yet, it returns null and the session is silently
   * dropped from [_sessionInfoFlow] with no retry path.
   *
   * This function closes that gap by polling with exponential back-off.  Each
   * attempt reads log files directly from disk; on success it patches
   * [_sessionInfoFlow] immediately, replacing any stale entry.  The next
   * [sessionsFlow.collect] emission will then find the session already present
   * and re-evaluate it normally.
   *
   * Back-off schedule: 500 ms → 1 s → 2 s → 4 s → 8 s → 16 s (≈ 31.5 s total).
   * Fast local runs typically resolve on the first attempt; slower CI or
   * download scenarios resolve within a few retries.
   */
  private fun scheduleSessionInfoRetry(sessionId: SessionId) {
    fileOperationScope.launch {
      var delayMs = 500L
      repeat(6) {
        delay(delayMs)
        val info = getSessionInfoDirect(sessionId)
        if (info == null) {
          delayMs = minOf(delayMs * 2, 30_000L)
          return@repeat
        }
        // Rebuild _sessionInfoFlow in sessionsFlow order, replacing or inserting
        // the resolved info. update{} makes the read-compute-write atomic.
        // The guard on currentSessionIds prevents re-adding a session that was
        // deleted from the filesystem while this retry coroutine was in flight —
        // the retry may have read valid logs just before deletion, but sessionsFlow
        // will no longer list the session, so it should not appear in the UI.
        _sessionInfoFlow.update { current ->
          val currentSessionIds = sessionsFlow.value
          if (sessionId !in currentSessionIds) {
            // Session removed while retry was running; sessionsFlow.collect will
            // have already cleaned _sessionInfoFlow — leave it untouched.
            current
          } else {
            // Merge resolved info into the current snapshot, then project through
            // currentSessionIds to preserve order and exclude stale entries.
            val merged = current.associateBy { it.sessionId } + (sessionId to info)
            currentSessionIds.mapNotNull { sid -> merged[sid] }
          }
        }
        return@launch
      }
    }
  }

  /**
   * Starts watching a specific session and updates its StateFlow with new logs.
   */
  private fun startWatchingSessionForFlow(sessionId: SessionId, flow: MutableStateFlow<List<TrailblazeLog>>) {
    if (!watchFileSystem) {
      Console.log("[LogsRepo] File system watching disabled, skipping session watcher for: $sessionId")
      return
    }
    
    // computeIfAbsent makes "create + register + start" atomic per session, so concurrent
    // callers (the activeSessionsFlow collector, awaitLog, the DeviceApiEndpoint frame
    // producer) can't double-create a watcher or race the map.
    fileWatcherByTrailblazeSession.computeIfAbsent(sessionId) {
      val sessionDir = getSessionDir(sessionId)
      Console.log("[LogsRepo] Starting session watcher for flow: $sessionId")
      val fileWatchService = FileWatchService(
        dirToWatch = sessionDir,
        debounceDelayMs = 50L, // Faster for immediate UI updates (especially cancellation)
      )

      fileWatchService.startWatching()

      fileOperationScope.launch {
        try {
          fileWatchService.fileChanges.collect { event ->
            val (changeType, fileChanged) = event
            Console.log("[LogsRepo] Session event received: $changeType ${fileChanged.name} (session: $sessionId)")
            if (fileChanged.extension == "json") {
              try {
                // Read fresh from disk to update the flow (which serves as the cache)
                val logs = getLogsForSession(sessionId).sortedBy { it.timestamp }
                flow.value = logs
              } catch (e: Exception) {
                Console.log("[LogsRepo] Error processing session event for $sessionId: ${e.message}")
                e.printStackTrace()
              }
            }
          }
        } catch (e: Exception) {
          Console.log("[LogsRepo] Flow collection ended for session $sessionId: ${e.message}")
        }
      }

      fileWatchService
    }
  }

  override suspend fun getSessionIdsAsync(): List<SessionId> = getSessionIds()

  override suspend fun getLogsForSessionAsync(
    sessionId: SessionId?
  ): List<TrailblazeLog> = getCachedLogsForSession(sessionId)

  override suspend fun getSessionInfoAsync(sessionName: SessionId): SessionInfo? = getSessionInfo(sessionName)

  /**
   * Reads session info directly from disk without creating a file watcher.
   *
   * Use this for one-shot reads of completed/historical sessions where you don't
   * need reactive updates. This avoids the overhead of creating a [FileWatchService]
   * per session directory.
   *
   * @see getSessionInfo for the cached/reactive version
   */
  fun getSessionInfoDirect(sessionId: SessionId): SessionInfo? {
    val allLogs = getLogsForSession(sessionId)
    return buildSessionInfo(allLogs)
  }

  /**
   * [SessionInfo] from logs the caller has already read, so a reader that needs both the header
   * and the logs themselves parses the session once instead of twice. A session's full log set is
   * the largest thing this repo deserializes — view hierarchies plus the cumulative LLM
   * transcript — so the second parse is not free.
   */
  fun sessionInfoFrom(logs: List<TrailblazeLog>): SessionInfo? = buildSessionInfo(logs)

  /**
   * Summary-grade [SessionInfo]: parses ONLY the session-status-change logs (a handful of ~1KB
   * files) and derives last-activity from file mtimes instead of deserializing every log.
   *
   * This exists for the sessions-list poll, which calls it for EVERY session every few seconds:
   * [getSessionInfoDirect] parses each session's full log set (view hierarchies + the cumulative
   * LLM transcript, which grows quadratically with step count), and doing that per-poll across a
   * large logs dir exhausted the daemon heap. The status filename filter is reliable because
   * [saveLogToDisk] embeds the log class's simple name in every filename.
   */
  fun getSessionInfoSummary(sessionId: SessionId): SessionInfo? {
    val files = readLogFilesFromDisk(sessionId)
    val statusLogs = readSessionStatusLogs(files)
    if (statusLogs.isEmpty()) return null
    val lastActivityMs = files.maxOfOrNull { it.lastModified() } ?: 0L
    return buildSessionInfo(statusLogs, lastActivityMsOverride = lastActivityMs)
  }

  /**
   * [getSessionInfoDirect]'s answer at [getSessionInfoSummary]'s cost whenever the two agree: the
   * summary when every status log is stamped by the host clock, the full read otherwise.
   *
   * A device-stamped status log (an on-device run writes its own `Started`) can only be put on the
   * host timeline with offsets derived from the session's tool logs, which the summary never reads.
   * Compared raw against a host-stamped end or file times, a device clock that runs ahead makes a
   * cancelled session read as in progress and an abandoned one's duration negative.
   *
   * A session writes its first status log as it starts, so on a host-stamped session its oldest
   * file dates from its earliest status stamp. When the two disagree, the summary's answer cannot
   * be trusted and INFO takes the full read: files much newer than the stamp were copied (an
   * import, a farm download, an unzip all make every file "just now", so an abandoned session
   * would read as in progress), and a stamp much newer than the files is on another clock (an
   * older device log that carries no clock field, whose timeout would come out negative).
   */
  fun getSessionInfoAtLeastCost(sessionId: SessionId): SessionInfo? {
    val files = readLogFilesFromDisk(sessionId)
    val statusLogs = readSessionStatusLogs(files)
    if (statusLogs.any { it.clock == TrailblazeClockDomain.DEVICE }) return getSessionInfoDirect(sessionId)
    // On-device log files are named by time, not class, so none match the status-log filter.
    if (statusLogs.isEmpty()) return getSessionInfoDirect(sessionId)
    val oldestFileMs = files.minOf { it.lastModified() }
    val firstStampMs = statusLogs.minOf { it.timestamp.toEpochMilliseconds() }
    if (abs(oldestFileMs - firstStampMs) > FILE_TIME_AGREEMENT_MS) return getSessionInfoDirect(sessionId)
    val lastActivityMs = files.maxOf { it.lastModified() }
    return buildSessionInfo(statusLogs, lastActivityMsOverride = lastActivityMs)
  }

  /**
   * The end written for [sessionId], from its status logs only; null until one lands. Unlike
   * [getSessionInfoSummary], never the timeout it synthesizes for a session idle at Started.
   */
  fun persistedEndStatus(sessionId: SessionId): SessionStatus.Ended? =
    readSessionStatusLogs(readLogFilesFromDisk(sessionId))
      .filter { it.sessionStatus is SessionStatus.Ended }
      .maxByOrNull { it.timestamp }
      ?.sessionStatus as? SessionStatus.Ended

  /**
   * The steps [sessionId] has started, oldest first. Selected by filename like the status logs, so
   * polling a running session never deserializes its large driver logs.
   */
  fun objectiveStarts(sessionId: SessionId): List<TrailblazeLog.ObjectiveStartLog> =
    readLogFilesFromDisk(sessionId)
      .filter { it.name.contains("ObjectiveStartLog") }
      .mapNotNull { parseTrailblazeLogFromFile(it) }
      .filterIsInstance<TrailblazeLog.ObjectiveStartLog>()
      .sortedBy { it.timestamp }

  /**
   * When [sessionId]'s first and newest logs were written, in epoch millis, read from file times so
   * no log is parsed. Null when the session has no logs yet.
   *
   * For an end status whose writer never saw the session start — an interactive session is ended
   * by releasing its device, commands after it was minted. Ending at the newest log rather than at
   * now keeps the idle time before the release out of the session, and a reader that derives the
   * start as end minus duration still lands on the first log.
   */
  fun activityWindowMs(sessionId: SessionId): LongRange? {
    val writeTimes = readLogFilesFromDisk(sessionId).map { it.lastModified() }
    if (writeTimes.isEmpty()) return null
    return writeTimes.min()..writeTimes.max()
  }

  /**
   * The session-status logs among [logFiles], selected by filename so the large driver logs are
   * never deserialized. Every writer that puts log files in a session directory embeds the log
   * class's simple name: [saveLogToDisk] here, and the CI on-device log reshaper.
   */
  private fun readSessionStatusLogs(
    logFiles: List<File>,
  ): List<TrailblazeLog.TrailblazeSessionStatusChangeLog> = logFiles
    .filter { it.name.contains("TrailblazeSessionStatusChangeLog") }
    .mapNotNull { parseTrailblazeLogFromFile(it) }
    .filterIsInstance<TrailblazeLog.TrailblazeSessionStatusChangeLog>()

  fun getSessionInfo(sessionId: SessionId): SessionInfo? {
    // Use cached logs from the flow if available, otherwise read from disk
    val allLogs = getCachedLogsForSession(sessionId)
    return buildSessionInfo(allLogs)
  }

  // lastActivityMsOverride lets the summary path (status logs only) supply last-activity from file
  // mtimes; when null, last activity comes from the newest parsed log as before.
  private fun buildSessionInfo(allLogs: List<TrailblazeLog>, lastActivityMsOverride: Long? = null): SessionInfo? {
    if (allLogs.isEmpty()) {
      return null
    }

    // Republished from the read that normalized these logs, because that read is the last place the
    // offset was derivable — see [lastDeviceClockOffsets].
    val deviceClockOffsetMs = sessionWideClockOffsetMs[allLogs.first().session]

    // Filter for session status logs from the cached logs
    val sessionStatusLogs = allLogs
      .filterIsInstance<TrailblazeLog.TrailblazeSessionStatusChangeLog>()
      .sortedBy { it.timestamp }

    if (sessionStatusLogs.isEmpty()) {
      return null
    }

    val sessionStartedLog = sessionStatusLogs
      .firstOrNull { it.sessionStatus is SessionStatus.Started }

    val lastSessionStatusLog = sessionStatusLogs
      .maxByOrNull { it.timestamp }

    val startedStatus = sessionStartedLog?.sessionStatus as? SessionStatus.Started

    // Check if session is abandoned (in progress but >2 mins since last activity)
    if (sessionStartedLog != null && lastSessionStatusLog != null) {
      val lastStatus = lastSessionStatusLog.sessionStatus

      // Only check for abandonment if session is still in Started state
      if (lastStatus is SessionStatus.Started) {
        val currentTimeMs = Clock.System.now().toEpochMilliseconds()

        // Find the most recent activity: supplied by the summary path, else the newest parsed log
        val lastActivityMs = lastActivityMsOverride
          ?: allLogs.maxByOrNull { it.timestamp.toEpochMilliseconds() }?.timestamp?.toEpochMilliseconds()

        if (lastActivityMs != null) {
          val timeSinceLastActivity = currentTimeMs - lastActivityMs
          val twoMinutesMs = DEFAULT_TIMEOUT

          if (timeSinceLastActivity > twoMinutesMs) {
            // Session is abandoned - generate a fake end log
            val abandonedTimestamp = kotlinx.datetime.Instant.fromEpochMilliseconds(
              lastActivityMs + twoMinutesMs,
            )
            val durationMs =
              abandonedTimestamp.toEpochMilliseconds() - sessionStartedLog.timestamp.toEpochMilliseconds()

            val abandonedSessionStatus = SessionStatus.Ended.TimeoutReached(
              durationMs = durationMs,
              message = "Session was abandoned after ${timeSinceLastActivity.milliseconds.inWholeMinutes} minutes of inactivity",
            )

            return SessionInfo(
              sessionId = sessionStartedLog.session,
              timestamp = sessionStartedLog.timestamp,
              latestStatus = abandonedSessionStatus,
              testName = startedStatus?.testMethodName,
              testClass = startedStatus?.testClassName,
              trailblazeDeviceInfo = startedStatus?.trailblazeDeviceInfo,
              targetAppInfo = startedStatus?.targetAppInfo,
              trailblazeDeviceId = startedStatus?.trailblazeDeviceId,
              trailConfig = startedStatus?.trailConfig,
              durationMs = durationMs,
              // No log marks an abandonment; the deadline this status was synthesized at is the
              // only thing that does.
              endTimestamp = abandonedTimestamp,
              trailFilePath = startedStatus?.trailFilePath,
              trailSourceUrl = startedStatus?.trailSourceUrl,
              hasRecordedSteps = startedStatus?.hasRecordedSteps ?: false,
              selectedDeviceConfiguration = startedStatus?.selectedDeviceConfiguration,
              deviceClockOffsetMs = deviceClockOffsetMs,
            )
          }
        }
      }
    }

    if (lastSessionStatusLog == null) {
      return null
    }

    // Use the first log's timestamp as fallback when there's no Started log
    // (e.g., on-device instrumentation sessions that only emit Ended logs)
    val firstLog = allLogs.first()
    val referenceLog = sessionStartedLog ?: firstLog
    // The session's own counter first — it starts when the session is minted, which on a device
    // runner is before the pre-trail setup that the Started log comes after — and the log span only
    // for an end status that carries no duration. See [SessionInfo.durationMs].
    val durationMs = (lastSessionStatusLog.sessionStatus as? SessionStatus.Ended)?.durationMs?.takeIf { it > 0 }
      ?: (lastSessionStatusLog.timestamp.toEpochMilliseconds() - referenceLog.timestamp.toEpochMilliseconds())

    return SessionInfo(
      sessionId = referenceLog.session,
      timestamp = referenceLog.timestamp,
      latestStatus = lastSessionStatusLog.sessionStatus,
      testName = startedStatus?.testMethodName,
      testClass = startedStatus?.testClassName,
      trailblazeDeviceInfo = startedStatus?.trailblazeDeviceInfo,
      targetAppInfo = startedStatus?.targetAppInfo,
      trailblazeDeviceId = startedStatus?.trailblazeDeviceId,
      trailConfig = startedStatus?.trailConfig,
      durationMs = durationMs,
      endTimestamp = (lastSessionStatusLog.sessionStatus as? SessionStatus.Ended)
        ?.let { lastSessionStatusLog.timestamp },
      trailFilePath = startedStatus?.trailFilePath,
      trailSourceUrl = startedStatus?.trailSourceUrl,
      hasRecordedSteps = startedStatus?.hasRecordedSteps ?: false,
      selectedDeviceConfiguration = startedStatus?.selectedDeviceConfiguration,
      deviceClockOffsetMs = deviceClockOffsetMs,
    )
  }

  private val countBySession = mutableMapOf<SessionId, Int>()

  // Sessions where we detected existing logs on first write (restarted mid-session)
  // This enables session resuming/continuation
  private val sessionsNeedingTimestamp = mutableSetOf<SessionId>()

  private fun getNextLogCountForSession(sessionId: SessionId): Int = synchronized(countBySession) {
    // On first access, check if there are existing logs (indicates restart mid-session)
    if (sessionId !in countBySession) {
      val existingLogs = readLogFilesFromDisk(sessionId)
      if (existingLogs.isNotEmpty()) {
        sessionsNeedingTimestamp.add(sessionId)
      }
    }
    val newValue = (countBySession[sessionId] ?: 0) + 1
    countBySession[sessionId] = newValue
    newValue
  }

  /**
   * If the number has 3 or more digits, it will just use its natural width, so 1000 stays 1000 (4 digits).
   */
  private fun formatNumber(num: Int): String = String.format("%03d", num)

  /**
   * @return the file where the log was written
   */
  fun saveLogToDisk(logEvent: TrailblazeLog): File {
    if (writesNothingFor(logEvent.session)) return File(logsDir, "noop")
    // Every host session status log is written here, so a session's end evicts its start record.
    SessionStartRecords.observe(logEvent)
    // A terminal status is immutable: once any Ended.* is on disk for a session, later Ended.*
    // appends are dropped. Without this, cancelling a run lets the killed runner's async failure
    // land an Ended.Failed on top of the user's Ended.Cancelled, and the run reads as Failed.
    // The one exception, failing a succeeded end, is [failSucceededEnd].
    // Read disk (not the cached flow) — the cache can lag the just-written status.
    // Status logs only: deserializing the whole session here exhausted a 512 MB trail-driver heap
    // at session end, when the heap is already at its fullest.
    val endStatus = (logEvent as? TrailblazeLog.TrailblazeSessionStatusChangeLog)?.sessionStatus as? SessionStatus.Ended
    if (endStatus != null) {
      synchronized(terminalStatusLock) {
        val alreadyEnded = readSessionStatusLogs(readLogFilesFromDisk(logEvent.session))
          .any { it.sessionStatus is SessionStatus.Ended }
        if (alreadyEnded) {
          Console.log(
            "[LogsRepo] Ignoring ${endStatus::class.simpleName} for session " +
              "${logEvent.session.value}: a terminal status is already recorded (first Ended wins)",
          )
          return File(getSessionDir(logEvent.session), "noop")
        }
        val written = writeLogToDisk(logEvent)
        // A finalization failure that came before this end fails it now that it has landed.
        pendingEndFailures.remove(logEvent.session)?.let { failure ->
          failureReplacing(endStatus, failure)?.let { failed ->
            writeLogToDisk(failureLog(logEvent.session, failed, after = logEvent.timestamp))
          }
        }
        return written
      }
    }
    return writeLogToDisk(logEvent)
  }

  /** Makes each end-status check and the write it permits one step, so two ends can't both land. */
  private val terminalStatusLock = Any()

  /** Failures recorded by [failSucceededEnd] for sessions whose end had not landed yet. */
  private val pendingEndFailures = mutableMapOf<SessionId, EndFailure>()

  private data class EndFailure(
    val exceptionMessage: String,
    val exceptionStackTrace: String?,
    val failureKind: String?,
    val failurePayload: JsonElement?,
  )

  /**
   * Fails a session that ended succeeded, by writing a failure after that end: the one exception
   * to first Ended wins. A run finalizes its session's capture only after writing its end, and a
   * failed finalization fails the run. A self-healed success becomes a self-healed failure. Any
   * other end is kept, and nothing is written.
   *
   * An end still on its way (a device's) is failed when it lands. The failure is stamped just after
   * the session's latest status, which may carry a device's clock running ahead of this host's: the
   * latest status is the one every reader takes as the session's outcome.
   *
   * [failureKind] and [failurePayload] classify the failure as [SessionStatus.Ended.Failed]'s own
   * fields do, for a failure the framework recognizes (an app crash); null for an unclassified one.
   *
   * @return whether the failure was written now; false when it waits for the end, or never applies.
   */
  fun failSucceededEnd(
    sessionId: SessionId,
    exceptionMessage: String,
    exceptionStackTrace: String?,
    failureKind: String? = null,
    failurePayload: JsonElement? = null,
  ): Boolean {
    if (writesNothingFor(sessionId)) return false
    val failure = EndFailure(exceptionMessage, exceptionStackTrace, failureKind, failurePayload)
    synchronized(terminalStatusLock) {
      val statusLogs = readSessionStatusLogs(readLogFilesFromDisk(sessionId))
      val ends = statusLogs.map { it.sessionStatus }.filterIsInstance<SessionStatus.Ended>()
      if (ends.isEmpty()) {
        pendingEndFailures[sessionId] = failure
        return false
      }
      val failed = ends.singleOrNull()?.let { failureReplacing(it, failure) } ?: return false
      writeLogToDisk(failureLog(sessionId, failed, after = statusLogs.maxOf { it.timestamp }))
      return true
    }
  }

  private fun failureReplacing(end: SessionStatus.Ended, failure: EndFailure): SessionStatus.Ended? = when (end) {
    is SessionStatus.Ended.Succeeded -> SessionStatus.Ended.Failed(
      durationMs = end.durationMs,
      exceptionMessage = failure.exceptionMessage,
      exceptionStackTrace = failure.exceptionStackTrace,
      failureKind = failure.failureKind,
      failurePayload = failure.failurePayload,
    )
    is SessionStatus.Ended.SucceededWithSelfHeal -> SessionStatus.Ended.FailedWithSelfHeal(
      durationMs = end.durationMs,
      exceptionMessage = failure.exceptionMessage,
      exceptionStackTrace = failure.exceptionStackTrace,
      failureKind = failure.failureKind,
      failurePayload = failure.failurePayload,
    )
    else -> null
  }

  private fun failureLog(sessionId: SessionId, failed: SessionStatus.Ended, after: Instant) =
    TrailblazeLog.TrailblazeSessionStatusChangeLog(
      sessionStatus = failed,
      session = sessionId,
      timestamp = maxOf(Clock.System.now(), after + 1.milliseconds),
    )

  private fun writeLogToDisk(logEvent: TrailblazeLog): File {
    // Strings are normally filled in by the logging rule that emitted the log. This catches host
    // writers that skip the rule, and logs from a device runner that predates the field.
    @Suppress("NAME_SHADOWING")
    val logEvent = costEnricher(logEvent).withVisibleStrings()
    val logCount = getNextLogCountForSession(logEvent.session)
    // Only add timestamp if we restarted mid-session (to avoid filename collisions)
    val filename = if (logEvent.session in sessionsNeedingTimestamp) {
      val timestampMs = logEvent.timestamp.toEpochMilliseconds()
      "${formatNumber(logCount)}_${timestampMs}_${logEvent::class.java.simpleName}.json"
    } else {
      "${formatNumber(logCount)}_${logEvent::class.java.simpleName}.json"
    }
    val jsonLogFilename = File(
      getSessionDir(session = logEvent.session),
      filename,
    )
    jsonLogFilename.writeText(
      TrailblazeCompactJsonInstance.encodeToString<TrailblazeLog>(
        logEvent,
      ),
    )
    // Streamed to stdout because only `api`-source CI builds upload session logs at all, and stdout
    // also survives a hard kill: on every other build this is the sole record of capture size vs heap.
    val runtime = Runtime.getRuntime()
    Console.log(
      "[log-size] ${logEvent::class.java.simpleName} ${jsonLogFilename.length() / 1024}KB " +
        "heap ${(runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)}/" +
        "${runtime.maxMemory() / (1024 * 1024)}MB ${jsonLogFilename.name}",
    )
    // The flow will be updated automatically via the file watcher
    return jsonLogFilename
  }

  fun saveScreenshotToDisk(screenshot: TrailblazeScreenStateLog) {
    if (writesNothingFor(screenshot.sessionId)) return
    screenshot.screenState.screenshotBytes?.let { bytes ->
      val sessionDir = getSessionDir(screenshot.sessionId)
      val screenshotFile = File(sessionDir, screenshot.fileName)
      Console.log("Writing Screenshot to ${screenshotFile.absolutePath}")
      screenshotFile.writeBytes(bytes)
    }
  }

  /**
   * Saves raw screenshot bytes to disk and returns the filename.
   *
   * The on-disk file extension comes from sniffing the byte payload via
   * [ImageFormatDetector] — if the device pipeline returns WebP, the file lands as
   * `*.webp`, and the same for PNG and JPEG. Don't trust caller-supplied extensions:
   * historically this was a `String = "png"` parameter that lied for every caller
   * because the on-device screencap path returns WebP for wire-size, leading to
   * `.png`-named files containing `RIFF...WEBP` magic bytes scattered across logs/.
   * Sniffing locally is the single source of truth.
   *
   * @param sessionId The session ID to save the screenshot under
   * @param bytes The screenshot bytes (PNG, JPEG, or WebP)
   * @return The filename of the saved screenshot
   */
  fun saveScreenshotBytes(
    sessionId: SessionId,
    bytes: ByteArray,
  ): String {
    if (writesNothingFor(sessionId)) return "noop"
    val sessionDir = getSessionDir(sessionId)
    val timestamp = Clock.System.now().toEpochMilliseconds()
    val fileExtension = ImageFormatDetector.detectFormat(bytes).fileExtension
    val filename = TrailblazeLogger.buildScreenshotFileName(
      sessionId = sessionId.value,
      epochMs = timestamp,
      ext = fileExtension,
    )
    val screenshotFile = File(sessionDir, filename)
    Console.log("Writing Screenshot to ${screenshotFile.absolutePath}")
    screenshotFile.writeBytes(bytes)
    return filename
  }

  /**
   * Returns a list of image files for the given session. Image-vs-non-image is
   * decided by extension matching the canonical [TrailblazeImageFormat] entries —
   * adding a new format anywhere in the codebase makes it visible here automatically.
   */
  fun getImagesForSession(sessionId: SessionId): List<File> {
    val sessionDir = File(logsDir, sessionId.value)
    if (!sessionDir.exists()) return emptyList()
    val imageExtensions = TrailblazeImageFormat.entries.map { it.fileExtension }.toSet() + setOf("jpeg")
    return sessionDir.listFiles()?.filter {
      it.extension.lowercase() in imageExtensions
    }?.sortedBy { it.name }
      ?: emptyList()
  }

  /**
   * Returns the image File for a log that has a screenshot: the screenshot itself, or for a capture
   * logged without one (an iOS replay that records video skips it) the frame [saveVideoFrames] saved
   * from the recording. Returns null if the log has neither or the file doesn't exist.
   *
   * @param log A log that implements both TrailblazeLog and HasScreenshot
   * @return The image File, or null if unavailable
   */
  fun getScreenshotFile(log: TrailblazeLog): File? {
    if (log !is HasScreenshot) return null
    val sessionDir = File(logsDir, log.session.value)
    val screenshotFile = log.screenshotFile ?: return CaptureVideoFrames.savedFrame(sessionDir, log)
    val file = File(sessionDir, screenshotFile)
    return if (file.exists()) file else null
  }

  /**
   * Saves a frame from [sessionId]'s recording for every capture in [logs] that has no screenshot
   * (see [CaptureVideoFrames]), so [getScreenshotFile] can return it. Call it before reading a
   * session's images. A capture that already has one costs a file check. Best-effort: a frame that
   * can't be saved leaves that capture without an image. A no-op when [readOnly].
   *
   * Blocks while ffmpeg runs, so call it off request threads. Callers for the same session take
   * turns: the second finds the first one's frames on disk instead of decoding the video again.
   */
  fun saveVideoFrames(sessionId: SessionId, logs: List<TrailblazeLog>) {
    if (writesNothingFor(sessionId)) return
    synchronized(videoFrameLocks.computeIfAbsent(sessionId) { Any() }) {
      try {
        val result = CaptureVideoFrames.fill(getSessionDir(sessionId), logs)
        if (result.written > 0) {
          Console.log("[LogsRepo] ${sessionId.value}: saved ${result.written} video frame(s)")
        }
      } catch (e: Exception) {
        Console.log(
          "[LogsRepo] ${sessionId.value}: could not save video frames: " +
            "${e::class.simpleName}${e.message?.let { ": $it" }.orEmpty()}",
        )
      }
    }
  }

  private val videoFrameLocks = ConcurrentHashMap<SessionId, Any>()

  /**
   * Finds the log file on disk for a specific TrailblazeLog.
   * Returns the file if found, or null if not found.
   *
   * Parses each JSON file in the session directory and matches by timestamp and type. The
   * timestamp is matched on EITHER clock: callers hand this whatever they are holding, and the
   * session viewer holds logs already normalized onto the host clock ([getLogsForSession]) while
   * the on-disk record keeps the device's own stamp. Comparing only the raw stamp silently found
   * nothing for every device-stamped log — "Reveal in Finder" quietly did nothing.
   */
  fun findLogFile(log: TrailblazeLog): File? {
    val parsed: List<Pair<File, TrailblazeLog>> = readLogFilesFromDisk(log.session).mapNotNull { file ->
      runCatching { parseTrailblazeLogFromFile(file) }.getOrNull()?.let { file to it }
    }
    if (parsed.isEmpty()) return null

    val offsets = parsed.map { (_, parsedLog) -> parsedLog }.deviceClockOffsets()
    return parsed.firstOrNull { (_, parsedLog) ->
      parsedLog::class == log::class &&
        (parsedLog.timestamp == log.timestamp || parsedLog.normalizedTimestamp(offsets) == log.timestamp)
    }?.first
  }

  companion object {

    /** Written into a session directory by the session importer, after the session's files. */
    const val IMPORTED_SESSION_MARKER = ".imported"

    /**
     * How far a session's oldest file time may sit from its earliest status stamp, either way,
     * before [getSessionInfoAtLeastCost] stops trusting file times. A live host session writes its
     * first file within milliseconds of that stamp.
     */
    private const val FILE_TIME_AGREEMENT_MS = 60_000L

    /**
     * Directories the logs dir holds that are not sessions: `RunReportGenerator`'s output and
     * `SkippedTrails`' records. Both are written INTO the logs dir on purpose — a report belongs
     * beside the sessions it describes, and a skip has no session directory of its own to live in —
     * but a caller enumerating sessions must not be handed either.
     *
     * Without this, `LogsSummary.count` (the unfiltered map size) reports one more session than the
     * summary lists rows for, and every report generator is asked for the logs of a directory that
     * has none. Static because [getSessionDirs] runs during construction, before an instance
     * property would be initialized.
     */
    private val NON_SESSION_DIR_NAMES = setOf("reports", SkippedTrails.DIR_NAME)

    /**
     * The typed-log file filter (the same one [readLogFilesFromDisk] applies), as a predicate
     * for callers that enumerate files themselves — static so a caller with no repo yet (e.g.
     * `SessionLogSnapshot.capture` capturing before the repo it will seed is built) shares the
     * exact filter every repo uses.
     */
    internal fun isTrailblazeLogFile(file: File): Boolean =
      file.extension == "json" && file.name.first().isHexDigit() && file.name != SessionFiles.CAPTURE_METADATA_FILE_NAME

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f'

    /**
     * Decodes one log file's JSON into a [TrailblazeLog] enriched via [costEnricher], or null
     * (with a logged warning) when it can't be parsed. Static so a caller with no repo yet
     * shares the exact parse every repo performs. [jsonText] lets a caller that already read
     * the file's text (to parse it another way in the same pass — see `SessionLogSnapshot`)
     * skip the second disk read; when null the text is read from [logFile].
     */
    internal fun parseTrailblazeLog(
      logFile: File,
      jsonText: String? = null,
      costEnricher: (TrailblazeLog) -> TrailblazeLog = { it },
    ): TrailblazeLog? = try {
      val log = TrailblazeJsonInstance.decodeFromString<TrailblazeLog>(
        jsonText ?: logFile.readText(),
      )
      // Always recalculate costs from the host's pricing config on read
      costEnricher(log)
    } catch (e: Exception) {
      if (!logFile.name.endsWith("trace.json")) {
        Console.log("Could Not Parse Log: ${logFile.absolutePath}.  ${e.stackTraceToString()}")
      }
      null
    }
  }
}
