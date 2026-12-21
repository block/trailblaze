#!/bin/bash

# Shared JAR caching logic for development launchers (blaze, trailblaze).
# Builds an uber JAR and only rebuilds when source files change.
#
# Usage:
#   source "$SCRIPT_DIR/scripts/dev-jar-cache.sh"
#   JAR_DIR=$(dev_jar_dir)
#   if dev_ensure_jar "$JAR_DIR"; then
#     echo "JAR ready at $DEV_JAR_PATH"
#   fi

# Repo root that owns the launcher — every git / gradle / JAR-path operation in
# this file is anchored here, never the caller's cwd. MCP clients (Claude Code,
# Cursor, etc.) spawn `trailblaze mcp` with the *client project's* cwd; before
# this anchor existed, the git calls below silently failed there, the source
# hash came out wrong, and the launcher declared the JAR stale — stopping a
# healthy running daemon and then dying on a `./gradlew` that doesn't exist in
# that cwd. The launcher wrapper (`$TRAILBLAZE_LAUNCHER`) always sits at the
# repo root the user invokes builds from, in both the standalone layout and a
# monorepo that nests this tree, so its directory is the correct gradle root.
# Fallback (launcher env unset): this file lives at `<root>/scripts/`, so walk
# up one level from the sourced file's own location.
if [ -n "${TRAILBLAZE_LAUNCHER:-}" ] && [ -f "$TRAILBLAZE_LAUNCHER" ]; then
  DEV_JAR_REPO_ROOT="$(cd "$(dirname "$TRAILBLAZE_LAUNCHER")" && pwd)"
else
  DEV_JAR_REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
fi

# Source fingerprint: HEAD commit + content hash of modified/new build-relevant
# files (`git diff` for tracked, file stat for untracked). ~0.2s.
#
# Scope = files that invalidate the JVM uber JAR:
#  - Kotlin/Java sources + build config anywhere (`.kt`/`.kts`/`.java`/
#    `.properties`/`.toml`/`.xml`/`.pro`).
#  - YAML/JSON/HTML/TS/JS *classpath resources* under `**/src/**/resources/**`
#    (tool descriptors, provider configs, bundled framework trailmaps, etc.
#    that get baked straight into the JAR).
#  - The TypeScript SDK source (`sdks/typescript/{src,tools}/**`,
#    `package.json`, `bun.lock`, `runtime-globals.d.ts`). Lives under `src/`
#    but not `src/**/resources/**`, so it needs its own entry — yet
#    `bundleTrailblazeSdkDts`/`bundleTrailblazeSdk`/`bundleScriptedToolAnalyzerShim`
#    (TrailblazeSdkDtsBundlePlugin.kt / TrailblazeSdkBundlePlugin.kt) bake
#    derived bundles from it into the JAR. Without this entry, an SDK edit
#    doesn't invalidate the cached JAR and `./trailblaze check` silently
#    type-checks against a stale declaration surface — keep this list in sync
#    with those plugins' Gradle inputs, and with the untracked-file `grep`
#    below.
#
#    The leading `*` is a git pathspec, not a shell glob — it crosses `/` by
#    default, so `*sdks/typescript/src/*` matches both a repo-root and a
#    nested monorepo layout with no `**` needed (verified against this repo).
#    `dist/` and `node_modules/` are gitignored, so they're excluded already.
#
# Excluded: trailmap-author content (`trails/config/trailmaps/**`,
# `examples/**`) — inputs to the running daemon, not the JAR build; rebuilding
# on every author save killed the edit-test loop (60s → sub-second). Also
# excluded: generated `.trailblaze/**` artifacts.
# Prints nothing (instead of a hash of empty input) when the repo root isn't a
# usable git checkout — callers treat an empty hash as "unknown", which must
# never be conflated with "changed" (see dev_ensure_jar).
dev_source_hash() {
  git -C "$DEV_JAR_REPO_ROOT" rev-parse HEAD >/dev/null 2>&1 || return 0
  (
    cd "$DEV_JAR_REPO_ROOT" || exit 0
    {
    git rev-parse HEAD
    # Content diff of tracked files (catches edits to already-dirty files).
    git diff HEAD -- \
      '*.kt' '*.kts' '*.java' '*.properties' '*.toml' '*.xml' '*.pro' \
      '**/src/**/resources/**/*.yaml' '**/src/**/resources/**/*.yml' \
      '**/src/**/resources/**/*.json' '**/src/**/resources/**/*.html' \
      '**/src/**/resources/**/*.ts' '**/src/**/resources/**/*.tsx' \
      '**/src/**/resources/**/*.js' '**/src/**/resources/**/*.jsx' \
      '**/src/**/resources/**/*.mjs' '**/src/**/resources/**/*.cjs' \
      '*sdks/typescript/src/*' '*sdks/typescript/tools/*' \
      '*sdks/typescript/package.json' '*sdks/typescript/bun.lock' \
      '*sdks/typescript/runtime-globals.d.ts' \
      ':!.trailblaze/**' ':!**/.trailblaze/**' 2>/dev/null
    # Untracked files: list names + sizes so new files are detected. Same
    # scope as the diff filter above (grep regex instead of pathspec, since
    # this leg's input is a plain filename list) — keep both in sync.
    # GNU stat first, BSD stat second — never the other way round. To GNU stat, `-f` means
    # "file system status", so `stat -f '%N %z' file` on Linux prints the volume's free-block
    # counts to stdout (and exits 1, so the fallback ALSO runs). Those counts change every
    # second, which made the hash differ on every call whenever one untracked in-scope file
    # existed — and every call then rebuilt the JAR and stopped the daemon. macOS stat has no
    # `--format`, fails silently, and falls through to `-f`.
    git ls-files --others --exclude-standard \
      | grep -E '\.(kt|kts|java|properties|toml|xml|pro)$|(^|/)src/.*/resources/.*\.(yaml|yml|json|html|ts|tsx|js|jsx|mjs|cjs)$|(^|/)sdks/typescript/(src|tools)/|(^|/)sdks/typescript/(package\.json|bun\.lock|runtime-globals\.d\.ts)$' \
      | grep -vE '(^|/)\.trailblaze/' \
      | while read -r f; do stat --format='%n %s' "$f" 2>/dev/null || stat -f '%N %z' "$f" 2>/dev/null; done
    } | if command -v sha256sum >/dev/null 2>&1; then sha256sum; else shasum -a 256; fi | cut -d' ' -f1
  )
}

# Map TRAILBLAZE_MODULE to the filesystem JAR directory (absolute, so JAR
# lookup works regardless of the caller's cwd).
dev_jar_dir() {
  local module_dir="${TRAILBLAZE_MODULE#:}"
  module_dir="${module_dir//://}"
  echo "$DEV_JAR_REPO_ROOT/$module_dir/build/compose/jars"
}

# Find the most recent JAR in the given directory.
dev_find_jar() {
  ls -t "$1"/*.jar 2>/dev/null | head -1
}

# Whether the command about to run needs the JAR to match the current sources.
# False for the commands that only act on a daemon already running: they are implemented
# entirely in scripts/trailblaze (curl + lsof) and execute no line of the code a rebuild
# would produce.
# Whether this invocation will execute code a rebuild would produce. Takes the whole argv, because
# a `--help` the launcher answers itself is decided by more than the subcommand.
dev_jar_needs_fresh_code() {
  local arg
  case "${1:-}" in
    # `stop` and `status` act on a daemon that is already running.
    stop|status) return 1 ;;
    # The launcher prints usage for the commands it owns and exits without reaching the JAR. Only
    # those commands: `run --help` and the rest are answered by the JVM, which needs current code.
    # This list has to stay in step with the launcher's own help table; a launcher test fails if the
    # two drift apart.
    mcp|trailrunner)
      for arg in "$@"; do
        case "$arg" in -h | --help) return 1 ;; esac
      done
      ;;
  esac
  return 0
}

# Whether this invocation comes out right on ANY build of the JAR, so a stale one may answer it
# and the daemon a rebuild would stop can keep running. True for the usage screens the JVM
# answers — bare `trailblaze`, `--help`/`-h`, and `<cmd> --help`. The text does come out of the
# JAR, so one is still needed; but nothing the developer is doing changes with the code, and a
# multi-minute build plus a killed daemon is the wrong price for a usage screen.
#
# Two neighbours are deliberately NOT here. Each answers a question ABOUT the code rather than
# printing a fixed screen, so a stale JAR answers it wrongly rather than slowly:
#   * `--version`/`-V` prints the version stamped in at build time, so on a checkout that has
#     moved past the JAR it reports the commit the developer just left.
#   * `tool <name> --help` renders the named tool's live schema out of the catalog on the
#     classpath, so it would document the schema before the edit. Bare `tool --help` is the
#     static wrapper banner and stays cheap.
#
# Complements dev_jar_needs_fresh_code (which covers the commands that need no JAR at all); a
# launcher test pins both lists.
dev_jar_runs_on_any_build() {
  local arg subcommand="${1:-}"
  case "$subcommand" in
    "" | -h | --help) return 0 ;;
  esac
  local asks_for_help=false
  for arg in "$@"; do
    case "$arg" in -h | --help) asks_for_help=true ;; esac
  done
  [ "$asks_for_help" = true ] || return 1
  if [ "$subcommand" = tool ]; then
    shift
    for arg in "$@"; do
      case "$arg" in -*) ;; *) return 1 ;; esac
    done
  fi
  return 0
}

# Two builds at once in one checkout corrupt Gradle's incremental Kotlin caches, so one launcher
# builds at a time. The lock directory records its owner's PID and start time, so a later caller
# takes over the lock of an owner that died instead of waiting on it forever.
dev_jar_build_lock_dir() {
  echo "$DEV_JAR_REPO_ROOT/.gradle/dev-jar-build.lock"
}

dev_jar_process_identity() {
  LC_ALL=C ps -o lstart= -p "$1" 2>/dev/null | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//'
}

dev_jar_acquire_build_lock() {
  local lock owner_pid owner_identity announced=false
  lock=$(dev_jar_build_lock_dir)
  mkdir -p "$(dirname "$lock")"
  until mkdir "$lock" 2>/dev/null; do
    owner_pid=$(sed -n 1p "$lock/owner" 2>/dev/null) || true
    owner_identity=$(sed -n 2p "$lock/owner" 2>/dev/null) || true
    if [ -n "$owner_pid" ] && [ "$(dev_jar_process_identity "$owner_pid")" != "$owner_identity" ]; then
      rm -rf "$lock"
      continue
    fi
    # An owner that died between creating the lock and recording itself leaves no PID to check.
    if [ -z "$owner_pid" ] && [ -n "$(find "$lock" -maxdepth 0 -mmin +1 2>/dev/null)" ]; then
      rm -rf "$lock"
      continue
    fi
    if [ "$announced" = false ]; then
      echo "Waiting for another build of this checkout to finish (PID ${owner_pid:-unknown})..." >&2
      announced=true
    fi
    sleep 1
  done
  printf '%s\n%s\n' "$$" "$(dev_jar_process_identity "$$")" > "$lock/owner"
}

dev_jar_release_build_lock() {
  local lock
  lock=$(dev_jar_build_lock_dir)
  if [ "$(sed -n 1p "$lock/owner" 2>/dev/null)" = "$$" ]; then rm -rf "$lock"; fi
}

# Ensure the uber JAR is up-to-date.
# On success: sets DEV_JAR_PATH and returns 0.
# On failure: clears DEV_JAR_PATH and returns 1 (caller should fall back to Gradle).
#
# Set DEV_JAR_ALLOW_STALE=1 to accept a JAR that already exists even when the sources moved
# past it. A build is still forced when there is no JAR at all.
dev_ensure_jar() {
  local jar_dir="$1"
  local jar_path=$(dev_find_jar "$jar_dir")
  local hash_file="$jar_dir/.blaze-source-hash"
  local current_hash=$(dev_source_hash)
  local stored_hash=""
  [ -f "$hash_file" ] && stored_hash=$(cat "$hash_file")

  local need_build=false build_reason=""
  if [ -z "$jar_path" ]; then
    build_reason="Building uber JAR (first time, this may take a minute)..."
    need_build=true
  elif [ -z "$current_hash" ]; then
    # Hash unavailable (repo root not a usable git checkout). Unknown is NOT
    # stale: a false "stale" here stops a healthy daemon and forces a rebuild
    # that may not even be possible in this environment. Trust the existing JAR.
    echo "Warning: cannot fingerprint sources at $DEV_JAR_REPO_ROOT — using existing JAR without staleness check." >&2
  elif [ "$current_hash" != "$stored_hash" ]; then
    build_reason="Source changes detected, rebuilding uber JAR (this may take a minute)..."
    need_build=true
  fi

  # Minutes of build for a command that runs none of the built code is bad enough on its own.
  # Worse: the rebuild below stops the running daemon on its way to the build, so `trailblaze
  # stop` went on to report "Trailblaze is not running" about the daemon it had just killed.
  # So a stale-tolerant caller that already has a JAR on disk skips both: no build, and no stop
  # of the daemon that JAR matches.
  #
  # Both halves flip together, and only here. Sparing the daemon while the build still runs — the
  # no-JAR case — leaves it serving pre-build code into the new JAR, and the build writes a fresh
  # source hash on its way out, so no later command sees staleness and that daemon never
  # restarts.
  local stop_daemon=true
  if [ "${DEV_JAR_ALLOW_STALE:-0}" = "1" ] && [ -n "$jar_path" ]; then
    stop_daemon=false
    need_build=false
    build_reason=""
  fi

  local locked=false
  if [ "$need_build" = true ]; then
    dev_jar_acquire_build_lock
    locked=true
    # Another launcher may have finished this same build while this one waited for the lock.
    jar_path=$(dev_find_jar "$jar_dir") || true
    [ -f "$hash_file" ] && stored_hash=$(cat "$hash_file")
    if [ -n "$jar_path" ] && [ -n "$current_hash" ] && [ "$current_hash" = "$stored_hash" ]; then
      need_build=false
    fi
  fi

  if [ "$need_build" = true ]; then
    echo "$build_reason" >&2
    # Stop the daemon BEFORE building — it has stale code and must not survive into the
    # new JAR. It auto-starts on the next command, so this is safe. EXCEPTION: a daemon
    # with in-flight runs is left running (see the busy-daemon guard below); it picks up
    # the new JAR at its next restart. We confirm the port is free before building only
    # when we actually stopped the daemon.
    local http_port="${TRAILBLAZE_PORT:-52525}"
    local pids=""
    if [ "$stop_daemon" = true ]; then
      pids=$(lsof -ti "tcp:$http_port" 2>/dev/null || true)
    fi
    # NEVER stop a daemon with in-flight runs (unless TRAILBLAZE_FORCE_DAEMON_STOP is set).
    # The daemon on this port may belong to a DIFFERENT checkout/worktree (jar staleness is
    # per-checkout, the port is machine-global), so "stale from here" can mean "mid-run for
    # someone else" — killing it severs that run (truncated /agentlog uploads, then 'Daemon
    # unreachable' for the victim CLI). A busy daemon is left alone; it picks up the new JAR
    # at its next restart. This staleness-stop only exists in the dev launcher — installed
    # CLIs never rebuild JARs, so none of this applies outside a source checkout.
    if [ -n "$pids" ]; then
      local status_json curl_exit keep_reason=""
      # --max-time bounds the WHOLE transfer, not just the connect (--connect-timeout): a
      # wedged daemon can accept the TCP connection and then hang its /cli/status handler
      # forever, and without --max-time this probe would block dev_ensure_jar indefinitely.
      status_json=$(curl -s --connect-timeout 2 --max-time 5 "http://localhost:$http_port/cli/status" 2>/dev/null)
      curl_exit=$?
      if [ "$curl_exit" -ne 0 ]; then
        # Something is listening (lsof found the pid) but /cli/status didn't answer within the
        # timeout. The most likely cause is a daemon busy running a trail (saturated event
        # loop) — precisely the daemon we must NOT kill. We can't confirm it's idle, so fail
        # CLOSED (keep it) rather than open. A truly wedged daemon is handled by the FORCE
        # override below. NOTE: an old daemon with no /cli/status route answers fast with 404
        # (curl_exit 0), so it still falls through to the stop — only a genuine no-answer keeps.
        keep_reason="it is listening but /cli/status did not respond within the timeout (it may be busy running a trail)"
      else
        local active_runs
        active_runs=$(printf '%s' "$status_json" | sed -n 's/.*"activeRuns"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p')
        # Empty/absent activeRuns (older daemon, or a genuinely idle one) → no keep_reason →
        # fall through to the stop, same as before.
        if [ -n "$active_runs" ] && [ "$active_runs" -gt 0 ]; then
          keep_reason="stopping it would kill $active_runs in-flight run(s)"
        fi
      fi
      if [ -n "$keep_reason" ]; then
        # tr instead of ${var,,}: macOS ships bash 3.2, which lacks case conversion.
        case "$(printf '%s' "${TRAILBLAZE_FORCE_DAEMON_STOP:-}" | tr '[:upper:]' '[:lower:]')" in
          1|true)
            echo "Daemon on port $http_port: $keep_reason, but TRAILBLAZE_FORCE_DAEMON_STOP is set — stopping it anyway (in-flight runs will fail)." >&2
            ;;
          *)
            echo "NOT stopping the daemon on port $http_port: its code is stale, but $keep_reason." >&2
            # Only parse run details when we actually got a status body (curl_exit 0).
            if [ "$curl_exit" -eq 0 ] && command -v jq >/dev/null 2>&1; then
              printf '%s' "$status_json" | jq -r '(.activeRunSummaries // [])[] | "  - " + .' >&2 2>/dev/null || true
              local daemon_workspace
              daemon_workspace=$(printf '%s' "$status_json" | jq -r '.workspaceAnchor // empty' 2>/dev/null || true)
              [ -n "$daemon_workspace" ] && echo "  daemon workspace: $daemon_workspace" >&2
            fi
            echo "The daemon keeps serving and picks up the newly built JAR at its next (re)start." >&2
            echo "To stop it now anyway: 'trailblaze stop', or re-run with TRAILBLAZE_FORCE_DAEMON_STOP=1." >&2
            pids=""
            ;;
        esac
      fi
    fi
    if [ -n "$pids" ]; then
      echo "Stopping daemon (stale code)..." >&2
      # Path must match CliEndpoints.SHUTDOWN ("/cli/shutdown"). Posting to the
      # bare "/shutdown" lands on the daemon's catchall 404 route — daemon logs
      # `Unhandled route: /shutdown [POST]` and the graceful path silently fails,
      # which then forces us into the `kill -9` fallback below. That SIGKILL'd
      # the daemon mid-Compose-shutdown (the `Killed: 9` line in the wrapper
      # script's stdout). See test DaemonClientShutdownTest for the pin.
      curl -sf -X POST "http://localhost:$http_port/cli/shutdown" > /dev/null 2>&1 || true
      sleep 1
      # Force-kill anything still on the port
      pids=$(lsof -ti "tcp:$http_port" 2>/dev/null || true)
      if [ -n "$pids" ]; then
        echo "$pids" | xargs kill -9 2>/dev/null || true
      fi
      # Wait until port is confirmed free (up to 5s)
      local waited=0
      while [ $waited -lt 5 ]; do
        pids=$(lsof -ti "tcp:$http_port" 2>/dev/null || true)
        [ -z "$pids" ] && break
        sleep 1
        waited=$((waited + 1))
      done
      if [ -n "$pids" ]; then
        echo "Warning: daemon still alive on port $http_port after kill" >&2
      fi
    fi
    (cd "$DEV_JAR_REPO_ROOT" && ./gradlew -q --console=plain "${TRAILBLAZE_MODULE}:packageUberJarForCurrentOS")
    local build_exit=$?
    if [ $build_exit -ne 0 ]; then
      echo "JAR build failed (exit $build_exit). Falling back to Gradle mode." >&2
      dev_jar_release_build_lock
      DEV_JAR_PATH=""
      return 1
    fi
    jar_path=$(dev_find_jar "$jar_dir")
    if [ -z "$jar_path" ]; then
      echo "JAR not found after build. Falling back to Gradle mode." >&2
      dev_jar_release_build_lock
      DEV_JAR_PATH=""
      return 1
    fi
    # An empty (unknown) hash is never written: writing it would make the next
    # git-visible invocation always read as "changed".
    [ -n "$current_hash" ] && echo "$current_hash" > "$hash_file"
    dev_prune_stale_siblings "$jar_dir" "$jar_path"
  fi
  [ "$locked" = true ] && dev_jar_release_build_lock

  DEV_JAR_PATH="$jar_path"
  return 0
}

# Delete old timestamped JARs (and their CDS .jsa siblings) left by earlier
# builds — we only ever use the newest one, and each old JAR/JSA pair
# is ~270MB + ~30MB of stale debris.
dev_prune_stale_siblings() {
  local jar_dir="$1"
  local keep_jar="$2"
  find "$jar_dir" -maxdepth 1 -type f \
      \( -name '*.jar' -o -name '*.jsa' -o -name '*.jsa.failed' -o -name '*.jsa.jdk' \) 2>/dev/null \
    | while IFS= read -r f; do
        case "$f" in
          # Keep the current JAR and the whole sibling set that decides its archive's fate: the
          # archive, the failure verdict, and the stamp naming the JDK that dumped it.
          "$keep_jar"|"${keep_jar%.jar}.jsa"|"${keep_jar%.jar}.jsa.failed"|"${keep_jar%.jar}.jsa.jdk") ;;
          *) rm -f "$f" ;;
        esac
      done
}

# Rebuild the uber JAR so the next default run (JAR mode) starts instantly.
# The Gradle daemon is already warm, so this is just incremental packaging.
dev_update_jar_cache() {
  local jar_dir="$1"
  (cd "$DEV_JAR_REPO_ROOT" && ./gradlew -q --console=plain "${TRAILBLAZE_MODULE}:packageUberJarForCurrentOS")
  if [ $? -eq 0 ]; then
    local jar_path
    jar_path=$(dev_find_jar "$jar_dir") || true
    if [ -n "$jar_path" ]; then
      local hash
      hash=$(dev_source_hash)
      [ -n "$hash" ] && echo "$hash" > "$jar_dir/.blaze-source-hash"
      dev_prune_stale_siblings "$jar_dir" "$jar_path"
    fi
  fi
}

# JVM args matching production launcher (scripts/trailblaze).
DEV_JVM_ARGS="-Xmx4g"
if [[ "$(uname)" == "Darwin" ]]; then
  DEV_JVM_ARGS="$DEV_JVM_ARGS --add-opens java.desktop/sun.awt=ALL-UNNAMED --add-opens java.desktop/sun.lwawt=ALL-UNNAMED --add-opens java.desktop/sun.lwawt.macosx=ALL-UNNAMED"
fi
