package xyz.block.trailblaze.host.yaml

import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.exception.TrailblazeException
import xyz.block.trailblaze.model.TrailblazeHostAppTarget
import xyz.block.trailblaze.recordings.TrailRecordings
import xyz.block.trailblaze.yaml.TrailblazeYaml
import xyz.block.trailblaze.yaml.unified.TrailblazeDeviceDefinition
import xyz.block.trailblaze.yaml.unified.UnifiedTrailConfig
import xyz.block.trailblaze.yaml.unified.UnifiedTrailTargets

/**
 * Resolves a unified trail's `config.devices:` CONFIGURATION entry (an entry with an inner
 * `devices:` map of named devices, e.g. a paired-display setup) to concrete devices.
 *
 * Pure: the YAML and the raw binding string come in as arguments, so every rule below — which
 * trails declare a configuration, which bindings are accepted, which are rejected — is
 * unit-testable without a daemon, a device, or a process environment.
 */
object MultiDeviceConfigurationResolver {

  /** Env var binding declared device names to connected device instance ids. */
  const val DEVICE_BINDINGS_ENV_VAR: String = "TRAILBLAZE_DEVICE_BINDINGS"

  /** Env var naming which declared configuration a run binds. */
  const val DEVICE_CONFIGURATION_ENV_VAR: String = "TRAILBLAZE_DEVICE_CONFIGURATION"

  /**
   * How a message refers to the per-request bindings field, so a rejection tells the caller to fix
   * the channel they actually used instead of pointing at the env var they never set.
   */
  const val DEVICE_BINDINGS_REQUEST_FIELD: String = "RunYamlRequest.deviceBindings"

  /** Same, for the per-request configuration-selection field. */
  const val DEVICE_CONFIGURATION_REQUEST_FIELD: String = "RunYamlRequest.deviceConfiguration"

  /**
   * A resolved multi-device configuration, before connect/warm-up: the selected entry's name,
   * the start device name (first declared — bound to the launch device), and each remaining
   * name's concrete device id in declaration order.
   */
  data class ResolvedMultiDeviceConfiguration(
    val configurationName: String,
    val startDeviceName: String,
    val companionDeviceIds: Map<String, TrailblazeDeviceId>,
    /**
     * Each declared device name → the target id it declares, in declaration order and including
     * [startDeviceName]. A null value means the device declares no override and inherits the
     * trail's session-level `config.target:`.
     *
     * Ids, not resolved targets: this object stays pure so the rules above are testable without a
     * target registry. The caller maps each id to a loaded target and fails loud on an unknown one.
     */
    val memberTargetIds: Map<String, String?>,
    /** Human-readable role descriptions, in declaration order and including the start device. */
    val memberDescriptions: Map<String, String?>,
    /** The driver each companion is driven by, keyed like [companionDeviceIds] — see [effectiveMemberDriver]. */
    val companionDriverTypes: Map<String, TrailblazeDriverType>,
    /** Companions bound to a device borrowed from another machine, which its lender drives. */
    val borrowedCompanionNames: Set<String> = emptySet(),
  )

  /**
   * The `target:` id the declared configuration's START device overrides with, or null when the
   * trail declares no configuration, the start device declares no override, or the trail isn't
   * unified.
   *
   * Exists for the app-lifecycle work a run does BEFORE it resolves the configuration properly —
   * force-stopping the app under test on the launch device. That work needs the app ids of the
   * target the start device will actually run, and reads them from the session target otherwise,
   * which is the wrong app whenever the start device overrides.
   *
   * [selectedConfigurationName] is the run's effective selection (see [selectConfigurationName]) and
   * is required to read the right start device on a trail declaring more than one configuration.
   * Without it every multi-configuration trail would force-stop the session default app, which is
   * the exact defect this function exists to prevent, one level up. A null selection is read as a
   * run that binds no companions: a configuration-only trail's sole configuration, but nothing for
   * a trail that also declares single-device entries — that run is single-device, and force-
   * stopping its configuration's start-device app would stop an app the run never launches.
   *
   * Deliberately total: a decode failure, an unmatched selection, or an unselected multi-
   * configuration trail all come back as null rather than throwing. [resolve] runs moments later on
   * the same YAML and reports each properly; raising them here would move a trail-shape error into
   * an app-lifecycle step whose message says nothing about trail shape.
   */
  fun startDeviceTargetId(yaml: String, selectedConfigurationName: String? = null): String? = try {
    val config = decodeConfig(yaml)
    val name = selectedConfigurationName?.takeIf { it.isNotBlank() }
      ?: config.implicitMultiDeviceConfigurationName(bindsCompanionDevices = false)
    name?.let { config.devices.orEmpty()[it] }
      ?.takeIf { it.isConfiguration }
      ?.devices.orEmpty()
      .values.firstOrNull()
      ?.target
  } catch (_: Exception) {
    null
  }

  /**
   * The line explaining why a trail that declares a configuration runs single-device — a mixed
   * trail with no companions bound — or null when it doesn't. Without it "why didn't my pair run?"
   * has no answer in the run output. Total, like [startDeviceTargetId]: [resolve] owns the errors.
   */
  fun singleDeviceFallbackMessage(yaml: String, selectedConfigurationName: String?): String? {
    if (selectedConfigurationName != null) return null
    val declared = runCatching { decodeConfig(yaml).multiDeviceConfigurationNames }.getOrNull()
    if (declared.isNullOrEmpty()) return null
    return "Running single-device: no companion devices are bound (`--bind` / " +
      "$DEVICE_BINDINGS_ENV_VAR), so the trail's device configuration ${declared.sorted()} is not used."
  }

  /**
   * Resolves the declared configuration to concrete devices, or null when the trail declares none.
   *
   * **Which configuration**: [requestConfigurationName] (the per-run field) wins over
   * [environmentConfigurationName] (`TRAILBLAZE_DEVICE_CONFIGURATION`, a daemon-wide default), and
   * a trail declaring exactly one configuration needs neither. A trail declaring more than one and
   * selecting neither is rejected — picking the first declared one would run a different device set
   * than the author of the second one expected. A trail that ALSO declares ordinary single-device
   * entries binds its configuration only when this run binds companions (see
   * [selectConfigurationName]); otherwise this returns null and the run is single-device.
   *
   * **Which devices**: the FIRST declared name is the start device and binds to the launch device
   * ([primaryDeviceId]). Each remaining name → device binding comes from [requestDeviceBindings]
   * when that map is non-empty, else from [rawDeviceBindings]
   * (`name=instanceId[,name=instanceId…]`, e.g. `buyer=emulator-5562`). The request field REPLACES
   * the env value rather than merging with it: a merge would mix a stale daemon-wide binding into a
   * caller's fresh device set, and the resulting run would name devices no caller asked for. The
   * declared classifier stays the trail's portable contract, and classifier-based auto-binding
   * against connected devices is future work.
   *
   * Per-device `target:` overrides come back as declared ids in
   * [ResolvedMultiDeviceConfiguration.memberTargetIds] — resolving them against loaded targets
   * needs a registry this pure object deliberately doesn't have.
   *
   * [sessionDriverType] is the driver this run resolved for the launch device — the one every
   * device in the cast is actually driven by (a WEB companion excepted, see
   * [effectiveMemberDriver]). It exists so a per-device `driver:` that the session cannot honor is
   * rejected rather than silently ignored. Required rather than defaulted, so a new runner path has
   * to state the driver it resolved instead of inheriting a stance by omission; pass null from a
   * path that hasn't resolved one, which rejects every DRIVER-DEPENDENT pin (a WEB companion's
   * `PLAYWRIGHT_NATIVE` doesn't depend on the session driver, so it is still accepted).
   *
   * [boundDevicePlatforms] maps a connected device's instance id to its platform, for a member
   * whose classifier names no platform (see [memberPlatform]).
   *
   * [borrowedDeviceDrivers] maps the instance id of each device borrowed from another machine to the
   * driver its lender runs it with. A companion bound to one runs on that driver, so its `driver:`
   * pin is checked against the lender's driver instead of this session's.
   *
   * Every rejection throws [TrailblazeException] with the offending names, because each one is a
   * misconfiguration that would otherwise run the trail against the wrong device set.
   */
  fun resolve(
    yaml: String,
    primaryDeviceId: TrailblazeDeviceId,
    rawDeviceBindings: String?,
    requestDeviceBindings: Map<String, String> = emptyMap(),
    requestConfigurationName: String? = null,
    environmentConfigurationName: String? = null,
    sessionDriverType: TrailblazeDriverType?,
    boundDevicePlatforms: Map<String, TrailblazeDevicePlatform> = emptyMap(),
    borrowedDeviceDrivers: Map<String, TrailblazeDriverType> = emptyMap(),
  ): ResolvedMultiDeviceConfiguration? {
    // A non-unified (v1) trail declares no configuration rather than short-circuiting before
    // selection: returning null here would drop a per-request selection or binding silently, which
    // is the single-device run those fields exist to prevent.
    val config = decodeConfig(yaml)
    val configurationName = selectConfigurationName(
      config = config,
      requestConfigurationName = requestConfigurationName,
      environmentConfigurationName = environmentConfigurationName,
      requestDeviceBindingNames = requestDeviceBindings.keys,
      rawDeviceBindings = rawDeviceBindings,
    ) ?: return null
    val configuration = config.devices.orEmpty().getValue(configurationName)
    val members = configuration.devices.orEmpty()
    // The first declared name is the start device: it binds to the LAUNCH device, so its driver is
    // the session's own and it never gets a companion connection. Computed before the validation
    // walk because `rejectUnhonorableDriver` has to tell the two apart.
    val startDeviceNameForValidation = members.keys.firstOrNull()
    val bindingsSource = if (requestDeviceBindings.isNotEmpty()) {
      DEVICE_BINDINGS_REQUEST_FIELD
    } else {
      DEVICE_BINDINGS_ENV_VAR
    }
    val bindings = effectiveDeviceBindings(rawDeviceBindings, requestDeviceBindings)
    // The lender's driver for each companion bound to a borrowed device; the start device never is.
    val borrowedDrivers = members.keys.filter { it != startDeviceNameForValidation }
      .mapNotNull { name -> bindings[name]?.let(borrowedDeviceDrivers::get)?.let { name to it } }
      .toMap()
    members.forEach { (name, member) ->
      val driverPlatform = member.driver?.platform
      val classifierPlatform = member.classifier?.let { UnifiedTrailTargets.platformFor(it) }
      if (driverPlatform != null && classifierPlatform != null && driverPlatform != classifierPlatform) {
        throw TrailblazeException(
          "Device '$name' in configuration '$configurationName' declares driver " +
            "'${member.driver}' ($driverPlatform) but its classifier '${member.classifier}' is a " +
            "$classifierPlatform device — exactly one of those intentions would be silently " +
            "dropped. Fix whichever one is wrong.",
        )
      }
      borrowedDrivers[name]?.let { lenderDriver ->
        if (member.driver != null && member.driver != lenderDriver) {
          throw TrailblazeException(
            "Device '$name' in configuration '$configurationName' declares driver " +
              "'${member.driver?.name}', but it is bound to a device borrowed from another machine, " +
              "whose lender drives it with '${lenderDriver.name}'. Remove the per-device `driver:`, " +
              "or bind a device that runs '${member.driver?.name}'.",
          )
        }
        return@forEach
      }
      rejectUnhonorableDriver(
        name = name,
        configurationName = configurationName,
        member = member,
        isStartDevice = name == startDeviceNameForValidation,
        primaryDeviceId = primaryDeviceId,
        sessionDriverType = sessionDriverType,
      )
    }
    val startDeviceName = members.keys.first()

    val undeclaredNames = bindings.keys - members.keys
    if (undeclaredNames.isNotEmpty()) {
      throw TrailblazeException(
        "$bindingsSource binds ${undeclaredNames.sorted()} but configuration " +
          "'$configurationName' only declares ${members.keys}. A misspelled name would " +
          "otherwise be silently ignored and the intended device left unbound.",
      )
    }
    // The start device is the one the run was launched against (`-d`), never a binding: accepting
    // one here and then dropping it would silently ignore an operator's explicit intent.
    if (startDeviceName in bindings) {
      throw TrailblazeException(
        "$bindingsSource binds '$startDeviceName', which is configuration " +
          "'$configurationName''s START device — it is always the device this run was launched " +
          "against (${primaryDeviceId.instanceId}). Launch the run against " +
          "'${bindings.getValue(startDeviceName)}' instead, and bind only the other devices.",
      )
    }
    val duplicateInstanceIds = bindings.entries
      .groupBy({ it.value }, { it.key })
      .filterValues { it.size > 1 }
    if (duplicateInstanceIds.isNotEmpty()) {
      throw TrailblazeException(
        "$bindingsSource binds one device to multiple names: " +
          duplicateInstanceIds.entries.joinToString { (id, names) -> "$id -> ${names.sorted()}" } +
          ". Bind each name to a distinct device.",
      )
    }
    val companionDeviceIds = (members - startDeviceName).mapValues { (name, member) ->
      val instanceId = bindings[name]
        ?: throw TrailblazeException(
          "Configuration '$configurationName' declares device '$name' " +
            "(classifier '${member.classifier}') but no connected device is bound to it. Bind it " +
            "on $DEVICE_BINDINGS_REQUEST_FIELD (`\"$name\" to \"<deviceInstanceId>\"`), or set " +
            "$DEVICE_BINDINGS_ENV_VAR=\"$name=<deviceInstanceId>\" (comma-separated for " +
            "multiple devices) before the daemon starts — classifier-based auto-binding is not " +
            "implemented yet.",
        )
      if (instanceId == primaryDeviceId.instanceId) {
        throw TrailblazeException(
          "Device '$name' is bound to ${primaryDeviceId.instanceId}, which is already the " +
            "session's start device ('$startDeviceName'). Bind each name to a distinct device.",
        )
      }
      TrailblazeDeviceId(
        instanceId = instanceId,
        trailblazeDevicePlatform = memberPlatform(member, primaryDeviceId, boundDevicePlatforms[instanceId]),
      )
    }
    return ResolvedMultiDeviceConfiguration(
      configurationName = configurationName,
      startDeviceName = startDeviceName,
      companionDeviceIds = companionDeviceIds,
      memberTargetIds = members.mapValues { (_, member) -> member.target },
      memberDescriptions = members.mapValues { (_, member) -> member.description },
      // A path that resolved no session driver has always run its Android companions on the default.
      companionDriverTypes = companionDeviceIds.mapValues { (name, deviceId) ->
        borrowedDrivers[name] ?: effectiveMemberDriver(
          memberPlatform = deviceId.trailblazeDevicePlatform,
          declaredDriver = members.getValue(name).driver,
          isStartDevice = false,
          sessionDriverType = sessionDriverType,
        ) ?: TrailblazeDriverType.DEFAULT_ANDROID
      },
      borrowedCompanionNames = borrowedDrivers.keys,
    )
  }

  /**
   * Maps each declared device name to the target it actually runs: its own `target:` override when
   * the configuration declares one, else [sessionTarget] (the trail's `config.target:` / the
   * caller's resolved default). Declaration order is preserved, and the start device is included —
   * an override on it wins for that device just like on any other.
   *
   * An override that names no loaded target is a hard error, and so is an override with no
   * [findTargetById] to resolve it (an execution path that can't reach the target registry).
   * Neither degrades to [sessionTarget]: a per-device target is always deliberate, so honoring it
   * partially would launch the wrong app on that device while the session still reported success.
   * This mirrors the run path's `config.target` rule, not the daemon's warn-and-fall-back one —
   * that leniency exists so a trail written elsewhere still runs, which does not apply to a
   * device-specific override.
   */
  fun resolveMemberTargets(
    configurationName: String,
    memberTargetIds: Map<String, String?>,
    sessionTarget: TrailblazeHostAppTarget?,
    findTargetById: ((String) -> TrailblazeHostAppTarget?)?,
  ): Map<String, TrailblazeHostAppTarget?> = memberTargetIds.mapValues { (name, declaredId) ->
    if (declaredId == null) {
      sessionTarget
    } else {
      val lookup = findTargetById
        ?: throw TrailblazeException(
          "Device '$name' in configuration '$configurationName' declares target '$declaredId', " +
            "but this execution path cannot resolve per-device targets. Run the trail through " +
            "the daemon (`trailblaze run`), or remove the per-device `target:`.",
        )
      lookup(declaredId)
        ?: throw TrailblazeException(
          "Device '$name' in configuration '$configurationName' declares target '$declaredId', " +
            "which is not registered in this Trailblaze installation. Fix the device's `target:`, " +
            "create the target, or restart the daemon to pick up edits.",
        )
    }
  }

  /**
   * The platform a named device runs on: its declared `driver:`'s platform when one is pinned,
   * else the platform its `classifier:` folds up to (`web` → WEB, `android-phone` → ANDROID,
   * `ios-iphone` → IOS), else the platform of the connected device it is bound to, else the launch
   * device's platform. A custom device-family classifier (e.g. `lab-a`) carries no platform
   * prefix, so only the bound device can say what it is once the launch device may be iOS.
   *
   * Before this fold existed every companion inherited the launch device's platform, which
   * mis-stamped any cross-platform cast (a web browser or an iOS simulator companion of an
   * Android launch device) as the launch platform and then drove it over the wrong transport.
   */
  private fun memberPlatform(
    member: TrailblazeDeviceDefinition,
    primaryDeviceId: TrailblazeDeviceId,
    boundPlatform: TrailblazeDevicePlatform? = null,
  ): TrailblazeDevicePlatform = member.driver?.platform
    ?: member.classifier?.let { UnifiedTrailTargets.platformFor(it) }
    ?: boundPlatform
    ?: primaryDeviceId.trailblazeDevicePlatform

  /**
   * [selectConfigurationName] over [yaml] — for a caller that needs the run's selection before
   * [resolve] runs (validating it ahead of any device-side work, choosing which app to force-stop).
   * Same inputs as [resolve], so the two cannot disagree about which configuration a run binds.
   *
   * A non-unified (v1) trail declares nothing, and a decode failure throws, both as in [resolve].
   */
  internal fun selectConfigurationName(
    yaml: String,
    requestConfigurationName: String?,
    environmentConfigurationName: String?,
    requestDeviceBindingNames: Set<String>,
    rawDeviceBindings: String?,
  ): String? = selectConfigurationName(
    config = decodeConfig(yaml),
    requestConfigurationName = requestConfigurationName,
    environmentConfigurationName = environmentConfigurationName,
    requestDeviceBindingNames = requestDeviceBindingNames,
    rawDeviceBindings = rawDeviceBindings,
  )

  /**
   * The configuration name this run selects, before it is checked against what the trail declares:
   * the per-request field when it carries a non-blank one, else `TRAILBLAZE_DEVICE_CONFIGURATION`.
   *
   * The one place the ladder lives, so a third source or a change to what counts as "carries one"
   * cannot land in one copy and not another. Callers that need the run's selection want
   * [selectConfigurationName] instead — it returns this name only after checking it against what the
   * trail declares, which is what any caller acting on a device needs.
   */
  internal fun effectiveConfigurationName(
    requestConfigurationName: String?,
    environmentConfigurationName: String?,
  ): String? = requestConfigurationName?.takeIf { it.isNotBlank() }
    ?: environmentConfigurationName?.takeIf { it.isNotBlank() }

  /**
   * The configuration this run binds, or null when it binds none (a single-device trail).
   *
   * Precedence: [requestConfigurationName] (per-run, trail-specific) over
   * [environmentConfigurationName] (`TRAILBLAZE_DEVICE_CONFIGURATION`, snapshotted from the
   * daemon's process environment and therefore the same for every trail that daemon serves).
   *
   * The two sources are treated differently on a trail that declares NO configuration: a request
   * field naming one is a hard error, because that caller named it for this trail and got a
   * single-device run instead. The env var is ignored there — a daemon serving one multi-device lane
   * also serves ordinary single-device trails, and failing those would make the variable unusable.
   * [requestDeviceBindingNames] follows the request field for the same reason: a caller that bound
   * companions for this trail and got a single-device run against unbound devices needs to be told.
   * Once the trail DOES declare configurations, an unmatched name from either source is an error:
   * silently binding a configuration nobody asked for is the wrong-device-set failure every rule
   * here exists to prevent.
   *
   * With no name from either source, the trail's shape and whether this run binds companions
   * ([requestDeviceBindingNames] when non-empty, else [rawDeviceBindings]) decide, by
   * [UnifiedTrailConfig.implicitMultiDeviceConfigurationName]. Bindings, not a selection, are the
   * signal because they are what a CI lane that boots companions actually exports. Any binding
   * counts, not just ones naming this configuration's members: a mistyped name then reaches
   * [resolve]'s undeclared-binding error instead of quietly running single-device on a lane that
   * booted companions for this trail. On a trail declaring several configurations the bound NAMES
   * decide which one — the configuration they bind exactly, if one does — so each CI cell of a
   * multi-cast trail replays its own cast without naming it.
   */
  private fun selectConfigurationName(
    config: UnifiedTrailConfig,
    requestConfigurationName: String?,
    environmentConfigurationName: String?,
    requestDeviceBindingNames: Set<String>,
    rawDeviceBindings: String?,
  ): String? {
    val declaredNames = config.multiDeviceConfigurationNames
    val requested = requestConfigurationName?.takeIf { it.isNotBlank() }
    if (declaredNames.isEmpty()) {
      if (requested != null) {
        throw TrailblazeException(
          "$DEVICE_CONFIGURATION_REQUEST_FIELD selects device configuration '$requested', but " +
            "this trail declares no device configuration — a configuration is a `config.devices:` " +
            "entry with an inner `devices:` map of named devices. Drop the selection, or run a " +
            "trail that declares '$requested'.",
        )
      }
      if (requestDeviceBindingNames.isNotEmpty()) {
        throw TrailblazeException(
          "$DEVICE_BINDINGS_REQUEST_FIELD binds ${requestDeviceBindingNames.sorted()}, but this " +
            "trail declares no device configuration to bind them to — a configuration is a " +
            "`config.devices:` entry with an inner `devices:` map of named devices. Drop the " +
            "bindings, or run a trail that declares those devices.",
        )
      }
      return null
    }
    val selected = effectiveConfigurationName(
      requestConfigurationName = requestConfigurationName,
      environmentConfigurationName = environmentConfigurationName,
    )
    if (selected == null) {
      // The env is parsed only where it can change the answer — a trail with a single
      // configuration and no single-device entries binds it either way — so a daemon-wide
      // TRAILBLAZE_DEVICE_BINDINGS cannot fail selection for a run it doesn't affect; [resolve]
      // parses (and validates) it for real. The request map replaces the env, as in [resolve].
      val boundDeviceNames = requestDeviceBindingNames.ifEmpty {
        if (config.declaresSingleDeviceEntries || declaredNames.size > 1) {
          parseDeviceBindings(rawDeviceBindings).keys
        } else {
          emptySet()
        }
      }
      val bindsCompanionDevices = boundDeviceNames.isNotEmpty()
      if (config.requiresExplicitMultiDeviceConfiguration(bindsCompanionDevices, boundDeviceNames)) {
        throw TrailblazeException(
          "This trail declares ${declaredNames.size} device configurations ($declaredNames) and " +
            "this run selects none" +
            (if (bindsCompanionDevices) {
              ", and its bindings ${boundDeviceNames.sorted()} are not exactly the devices one of " +
                "them declares beyond its start device"
            } else {
              ""
            }) +
            ". Name one on $DEVICE_CONFIGURATION_REQUEST_FIELD, or set " +
            "$DEVICE_CONFIGURATION_ENV_VAR=<name> before the daemon starts. Binding the first " +
            "declared configuration would run a different device set than whoever declared the " +
            "others expected.",
        )
      }
      return config.implicitMultiDeviceConfigurationName(bindsCompanionDevices, boundDeviceNames)
    }
    if (selected !in declaredNames) {
      val source = if (requested != null) {
        DEVICE_CONFIGURATION_REQUEST_FIELD
      } else {
        DEVICE_CONFIGURATION_ENV_VAR
      }
      throw TrailblazeException(
        "$source selects device configuration '$selected', but this trail declares " +
          "$declaredNames. Fix the selection, or fix the trail's `config.devices:` names.",
      )
    }
    return selected
  }

  /** Name -> bare instance id for this run: request bindings replace the env var, never merge with it. */
  internal fun effectiveDeviceBindings(
    rawDeviceBindings: String?,
    requestDeviceBindings: Map<String, String>,
  ): Map<String, String> = if (requestDeviceBindings.isNotEmpty()) {
    validateRequestDeviceBindings(requestDeviceBindings)
  } else {
    parseDeviceBindings(rawDeviceBindings)
  }.mapValues { (_, deviceId) -> withoutPlatformPrefix(deviceId) }

  /**
   * Rejects a blank name or a blank instance id in a per-request bindings map. The env-var path gets
   * this for free — [parseDeviceBindings] drops unparseable entries — but a map literal can carry
   * `"buyer" to ""`, which would otherwise reach a connect call as an empty serial.
   */
  private fun validateRequestDeviceBindings(bindings: Map<String, String>): Map<String, String> {
    val blank = bindings.filter { (name, instanceId) -> name.isBlank() || instanceId.isBlank() }
    if (blank.isNotEmpty()) {
      throw TrailblazeException(
        "$DEVICE_BINDINGS_REQUEST_FIELD carries ${blank.size} binding(s) with a blank name or " +
          "device id: " + blank.entries.joinToString { (name, id) -> "'$name' -> '$id'" } +
          ". Bind each name to a connected device's instance id, or omit the entry.",
      )
    }
    return bindings
  }

  /**
   * `device list` prints ids as `<platform>/<instanceId>`, the form `--device` takes; a binding is
   * the bare instance id, so the platform segment is dropped rather than kept inside the id.
   */
  private fun withoutPlatformPrefix(deviceId: String): String =
    deviceId.substringAfter('/', missingDelimiterValue = "")
      .takeIf { it.isNotBlank() && TrailblazeDevicePlatform.fromString(deviceId) != null }
      ?: deviceId

  /**
   * The driver a named device is ACTUALLY driven by. A session resolves ONE driver for its whole
   * cast — the launch device's, from `--driver` / the trail's classifier-keyed pin / the app
   * setting — and every device in the configuration is dispatched over that driver. One
   * exception is a WEB **companion**: `runHostAgentWithOnDeviceRpc` builds a host-owned Playwright
   * browser for it, so it runs [TrailblazeDriverType.PLAYWRIGHT_NATIVE] whatever the session
   * resolved.
   *
   * [isStartDevice] is what keeps that exception honest. The start device is bound to the LAUNCH
   * device and never gets a browser connection, so a start member declared `classifier: web` in a
   * cast launched on Android still runs the session's Android driver — exempting it would let the
   * one pin this object exists to catch through.
   *
   * An IOS **companion** is the second exception: the runner drives it host-side with its own
   * simulator driver, [iosCompanionDriver], independent of the session's driver. And an ANDROID
   * companion beside a launch device of another platform cannot share that device's driver, so it
   * runs [TrailblazeDriverType.DEFAULT_ANDROID].
   *
   * Null when the caller resolved no session driver, i.e. this path can honor no driver-dependent
   * pin. A WEB or IOS companion's pin is not session-driver-dependent, so it is still checked.
   */
  private fun effectiveMemberDriver(
    memberPlatform: TrailblazeDevicePlatform,
    declaredDriver: TrailblazeDriverType?,
    isStartDevice: Boolean,
    sessionDriverType: TrailblazeDriverType?,
  ): TrailblazeDriverType? = when {
    isStartDevice -> sessionDriverType
    memberPlatform == TrailblazeDevicePlatform.WEB -> TrailblazeDriverType.PLAYWRIGHT_NATIVE
    memberPlatform == TrailblazeDevicePlatform.IOS -> iosCompanionDriver(declaredDriver)
    sessionDriverType == null || sessionDriverType.platform == TrailblazeDevicePlatform.ANDROID -> sessionDriverType
    else -> TrailblazeDriverType.DEFAULT_ANDROID
  }

  /** IOS_HOST unless the member pins IOS_AXE; any other iOS pin is rejected as unhonorable. */
  private fun iosCompanionDriver(declaredDriver: TrailblazeDriverType?): TrailblazeDriverType =
    if (declaredDriver == TrailblazeDriverType.IOS_AXE) declaredDriver else TrailblazeDriverType.IOS_HOST

  /**
   * Rejects a configuration member whose declared `driver:` the session will not run it on.
   *
   * A member's `driver:` parses, and its platform is honored (it decides the device's platform when
   * the classifier carries none) — but nothing selects a driver PER device: the session picks one
   * driver and dispatches every Android device in the cast over it. A pin that names a different
   * driver is therefore not a preference the run downgrades from, it is an instruction the run
   * cannot carry out — and a trail that replays on `androidMaestro` selectors while its author
   * pinned `ANDROID_ONDEVICE_ACCESSIBILITY` stays green for the wrong reason. Fail at session
   * start, naming the device and both drivers, instead.
   *
   * A pin that RESTATES what the device already runs is accepted: nothing is dropped.
   */
  private fun rejectUnhonorableDriver(
    name: String,
    configurationName: String,
    member: TrailblazeDeviceDefinition,
    isStartDevice: Boolean,
    primaryDeviceId: TrailblazeDeviceId,
    sessionDriverType: TrailblazeDriverType?,
  ) {
    val declaredDriver = member.driver ?: return
    val effectiveDriver = effectiveMemberDriver(
      memberPlatform = memberPlatform(member, primaryDeviceId),
      declaredDriver = declaredDriver,
      isStartDevice = isStartDevice,
      sessionDriverType = sessionDriverType,
    )
    if (declaredDriver == effectiveDriver) return
    val preamble = "Device '$name' in configuration '$configurationName' declares " +
      "driver '${declaredDriver.name}', but "
    throw TrailblazeException(
      if (effectiveDriver == null) {
        preamble +
          "this execution path resolved no driver to check it against, so the pin could only be " +
          "silently ignored. Remove the per-device `driver:`."
      } else {
        preamble +
          "this run drives it with '${effectiveDriver.name}' — a configuration picks ONE driver " +
          "for its whole cast, so the pin would be silently ignored and the trail would replay on " +
          "the wrong driver's selectors. Remove the per-device `driver:`, or run the trail on " +
          "'${declaredDriver.name}' (e.g. `--driver ${declaredDriver.name}`)."
      },
    )
  }

  /**
   * Parses `name=instanceId[,name=instanceId…]`. A name repeated in one string is rejected instead
   * of last-wins: the operator asked for two devices under one name and exactly one of those
   * intentions would be dropped silently.
   */
  internal fun parseDeviceBindings(raw: String?): Map<String, String> {
    val entries = raw
      ?.split(',')
      ?.mapNotNull { entry ->
        val name = entry.substringBefore('=').trim()
        val instanceId = entry.substringAfter('=', "").trim()
        if (name.isEmpty() || instanceId.isEmpty()) null else name to instanceId
      }
      .orEmpty()
    val duplicateNames = entries.groupBy({ it.first }, { it.second }).filterValues { it.size > 1 }
    if (duplicateNames.isNotEmpty()) {
      throw TrailblazeException(
        "$DEVICE_BINDINGS_ENV_VAR binds the same name more than once: " +
          duplicateNames.entries.joinToString { (name, ids) -> "$name -> ${ids.sorted()}" } +
          ". Bind each name exactly once.",
      )
    }
    return entries.toMap()
  }

  /**
   * Config-only decode; a non-unified (v1) trail comes back as an empty config, since only the
   * unified shape can declare a configuration. Recorded custom tools in the steps would throw on
   * this default (custom-tool-free) YAML instance, but `config:` never contains tool recordings.
   * Decode failures of unified content are re-thrown with context rather than swallowed: an
   * undecodable config would otherwise silently downgrade a multi-device trail to a single-device
   * session.
   */
  private fun decodeConfig(yaml: String): UnifiedTrailConfig {
    if (!TrailRecordings.isUnifiedTrailContent(yaml)) return UnifiedTrailConfig()
    return try {
      TrailblazeYaml.Default.decodeUnifiedTrailConfig(yaml)
    } catch (e: Exception) {
      throw TrailblazeException(
        "Failed to decode this unified trail's `config:` block while resolving its device " +
          "configuration: ${e.message}",
      )
    }
  }
}
