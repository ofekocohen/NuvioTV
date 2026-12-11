package com.nuvio.tv.core.remote

import android.util.Log
import com.nuvio.tv.data.local.NightMode
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.ui.screens.player.PlayerEvent
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.ui.screens.player.SUBTITLE_DELAY_MAX_MS
import com.nuvio.tv.ui.screens.player.SUBTITLE_DELAY_MIN_MS
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "TvRemoteControllerHost"

@Singleton
class TvRemoteControllerHost internal constructor(
    private val identitySource: TvRemoteIdentitySource,
    private val deviceMetadataProvider: TvRemoteDeviceMetadataProvider,
    private val advertiser: TvRemoteAdvertiser,
    private val serverFactory: TvRemoteServerFactory,
    private val playerBindingFactory: TvRemotePlayerBindingFactory,
    private val toastNotifier: TvRemoteToastNotifier,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long
) : TvRemoteController {

    @Inject
    constructor(
        identitySource: TvRemoteIdentitySource,
        deviceMetadataProvider: TvRemoteDeviceMetadataProvider,
        advertiser: TvRemoteAdvertiser,
        serverFactory: TvRemoteServerFactory,
        playerBindingFactory: TvRemotePlayerBindingFactory,
        toastNotifier: TvRemoteToastNotifier
    ) : this(
        identitySource = identitySource,
        deviceMetadataProvider = deviceMetadataProvider,
        advertiser = advertiser,
        serverFactory = serverFactory,
        playerBindingFactory = playerBindingFactory,
        toastNotifier = toastNotifier,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        clockMs = { System.currentTimeMillis() }
    )

    private data class AttachedPlayer(
        val key: Any,
        val binding: TvRemotePlayerBinding
    )

    private val lifecycleMutex = Mutex()
    private val isForeground = MutableStateFlow(false)
    private val isProfileSelectionActive = MutableStateFlow(false)

    private val _connectedClients = MutableStateFlow<List<PairedRemoteClient>>(emptyList())
    override val connectedClients: StateFlow<List<PairedRemoteClient>> = _connectedClients.asStateFlow()

    private val _playbackState = MutableStateFlow(TvRemotePlaybackState())
    override val playbackState: StateFlow<TvRemotePlaybackState> = _playbackState.asStateFlow()

    private val _pendingCastRequest = MutableStateFlow<TvRemoteCastRequest?>(null)
    override val pendingCastRequest: StateFlow<TvRemoteCastRequest?> = _pendingCastRequest.asStateFlow()

    private val _pendingProfileSelection = MutableStateFlow<Int?>(null)
    override val pendingProfileSelection: StateFlow<Int?> = _pendingProfileSelection.asStateFlow()

    private val attachedPlayerRef = AtomicReference<AttachedPlayer?>(null)
    private var playerObservationJob: Job? = null
    private var server: TvRemoteServer? = null

    init {
        scope.launch {
            combine(
                isForeground,
                identitySource.authState,
                identitySource.activeProfileId,
                identitySource.profiles,
                identitySource.lanPairingEnabled
            ) { foreground, authState, activeProfileId, profiles, lanPairingEnabled ->
                if (!foreground) {
                    null
                } else if (authState is AuthState.FullAccount && authState.userId.isNotBlank()) {
                    val profileName = profiles.firstOrNull { it.id == activeProfileId }?.name.orEmpty()
                    ActiveTvIdentity(
                        userId = authState.userId,
                        profileId = activeProfileId,
                        profileName = profileName,
                        lanPairingAllowed = lanPairingEnabled
                    )
                } else if (lanPairingEnabled) {
                    ActiveTvIdentity(
                        userId = null,
                        profileId = activeProfileId,
                        profileName = "",
                        lanPairingAllowed = true
                    )
                } else {
                    null
                }
            }
                .distinctUntilChanged()
                .collect { identity ->
                    applyHostIdentity(identity)
                }
        }
    }

    override fun onAppForeground() {
        isForeground.value = true
    }

    override fun onAppBackground() {
        isForeground.value = false
    }

    override fun setProfileSelectionActive(active: Boolean) {
        if (isProfileSelectionActive.value == active) return
        isProfileSelectionActive.value = active
        if (active) {
            val previousPlayer = attachedPlayerRef.getAndSet(null)
            if (previousPlayer != null) {
                playerObservationJob?.cancel()
                playerObservationJob = null
            }
            _pendingCastRequest.value = null
            _playbackState.value = TvRemotePlaybackState(
                screen = TvRemoteScreen.PROFILE_SELECTION,
                updatedAtMs = clockMs()
            )
        } else if (
            _pendingCastRequest.value == null &&
            _playbackState.value.screen == TvRemoteScreen.PROFILE_SELECTION
        ) {
            _playbackState.value = TvRemotePlaybackState(
                screen = TvRemoteScreen.HOME,
                updatedAtMs = clockMs()
            )
        }
    }

    override fun consumePendingProfileSelection(profileId: Int) {
        if (_pendingProfileSelection.value == profileId) {
            _pendingProfileSelection.value = null
        }
    }

    private fun resolveRemoteProfileId(requestedProfileId: Int?): Int =
        requestedProfileId
            ?.takeIf { id -> identitySource.profiles.value.any { it.id == id } }
            ?: identitySource.activeProfileId.value

    /**
     * A PIN-locked profile must be unlocked on the TV itself. Remotes may neither switch to one nor
     * dismiss the TV's profile picker (where the PIN is entered) on its behalf.
     */
    private fun isProfileLockedForRemote(profileId: Int): Boolean {
        val locked = identitySource.profilePinEnabled.value[profileId] == true
        return locked && (profileId != identitySource.activeProfileId.value || isProfileSelectionActive.value)
    }

    private fun profileLockedResponse(
        client: PairedRemoteClient,
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand,
        now: Long,
        profileId: Int
    ): TvRemoteCommandResponse {
        logInfo("Refusing remote activation of PIN-locked profile #$profileId from ${client.clientName}")
        return TvRemoteCommandResponse(
            ok = false,
            commandId = request.commandId,
            type = command.wireType,
            error = TvRemoteProtocol.ERROR_PROFILE_LOCKED,
            tvTimestampMs = now,
            state = snapshotCurrentPlaybackState()
        )
    }

    private fun activateProfileFromRemote(userId: String?, requestedProfileId: Int?): Int {
        val availableProfiles = identitySource.profiles.value
        val targetProfileId = requestedProfileId
            ?.takeIf { id -> availableProfiles.any { it.id == id } }
            ?: identitySource.activeProfileId.value
        server?.migrateSessionsToProfile(userId, targetProfileId)
        _pendingProfileSelection.value = targetProfileId
        scope.launch {
            if (identitySource.activeProfileId.value != targetProfileId) {
                identitySource.setActiveProfile(targetProfileId)
            }
        }
        return targetProfileId
    }

    override fun consumeCastRequest(request: TvRemoteCastRequest) {
        if (_pendingCastRequest.value == request) {
            _pendingCastRequest.value = null
        }
    }

    override fun attachPlayer(viewModel: PlayerViewModel) {
        attachPlayerBinding(key = viewModel, binding = playerBindingFactory.create(viewModel))
    }

    override fun detachPlayer(viewModel: PlayerViewModel) {
        detachPlayerBinding(key = viewModel)
    }

    internal fun attachPlayerBinding(key: Any, binding: TvRemotePlayerBinding) {
        attachedPlayerRef.set(AttachedPlayer(key = key, binding = binding))
        playerObservationJob?.cancel()
        playerObservationJob = scope.launch {
            binding.stateFlow.collect { projected ->
                _playbackState.value = projected
            }
        }
    }

    internal fun detachPlayerBinding(key: Any) {
        val current = attachedPlayerRef.get()
        if (current != null && current.key === key && attachedPlayerRef.compareAndSet(current, null)) {
            playerObservationJob?.cancel()
            playerObservationJob = null
            _playbackState.value = TvRemotePlaybackState(
                screen = TvRemoteScreen.HOME,
                updatedAtMs = clockMs()
            )
        }
    }

    override fun onNavigationRouteChanged(route: String?) {
        val normalized = when {
            route == null -> TvRemoteScreen.HOME
            route == "player" || route.startsWith("player/") -> TvRemoteScreen.PLAYER
            route == "stream" || route.startsWith("stream/") -> TvRemoteScreen.STREAM
            route == "detail" || route.startsWith("detail/") -> TvRemoteScreen.DETAIL
            else -> TvRemoteScreen.HOME
        }
        if (normalized != TvRemoteScreen.PLAYER) {
            val previousPlayer = attachedPlayerRef.getAndSet(null)
            if (previousPlayer != null) {
                playerObservationJob?.cancel()
                playerObservationJob = null
            }
            val keepPendingStreamCast = normalized == TvRemoteScreen.STREAM &&
                _pendingCastRequest.value != null &&
                _playbackState.value.screen == TvRemoteScreen.STREAM
            if (!keepPendingStreamCast) {
                _playbackState.value = TvRemotePlaybackState(
                    screen = normalized,
                    updatedAtMs = clockMs()
                )
            }
        }
    }

    override fun updatePlaybackState(transform: (TvRemotePlaybackState) -> TvRemotePlaybackState) {
        _playbackState.value = transform(_playbackState.value).copy(
            updatedAtMs = clockMs()
        )
    }

    internal fun currentServerPort(): Int? = server?.boundPort?.takeIf { it > 0 }

    private suspend fun applyHostIdentity(identity: ActiveTvIdentity?) {
        lifecycleMutex.withLock {
            if (identity == null) {
                advertiser.stop()
                stopServerLocked()
                return
            }

            val runningServer = ensureServerRunningLocked() ?: return
            runningServer.updateIdentity(identity)

            advertiser.advertise(
                TvRemoteAdvertisement(
                    port = runningServer.boundPort,
                    deviceId = deviceMetadataProvider.currentDeviceId(),
                    deviceName = deviceMetadataProvider.currentDeviceName(),
                    appVersion = deviceMetadataProvider.appVersion(),
                    accountHash = identity.accountHash,
                    profileId = identity.profileId,
                    profileName = identity.profileName,
                    lanPairingAllowed = identity.lanPairingAllowed
                )
            )
        }
    }

    private fun ensureServerRunningLocked(): TvRemoteServer? {
        server?.takeIf { it.isRunning && it.boundPort > 0 }?.let { return it }
        stopServerLocked()

        val started = serverFactory.startOnAvailablePort(
            deviceId = deviceMetadataProvider.currentDeviceId(),
            deviceNameProvider = { deviceMetadataProvider.currentDeviceName() },
            appVersion = deviceMetadataProvider.appVersion(),
            stateProvider = { snapshotCurrentPlaybackState() },
            onCommand = { client, request -> handleRemoteCommand(client, request) },
            onSessionsChanged = { clients ->
                _connectedClients.value = clients
                logInfo("Paired remote clients updated count=${clients.size}")
            },
            onClientPaired = { client ->
                if (client.authMode == TvRemoteAuthMode.LAN) {
                    toastNotifier.showToast("Connected to ${client.clientName}")
                }
            }
        )
        if (started == null) {
            logWarn("Failed to start local TV remote HTTP server")
        } else {
            logInfo("TV remote HTTP server listening on port=${started.boundPort}")
            server = started
        }
        return started
    }

    private fun stopServerLocked() {
        val current = server ?: return
        server = null
        runCatching { current.clearSessions() }
        runCatching { current.stop() }
        _connectedClients.value = emptyList()
        logInfo("TV remote HTTP server stopped")
    }

    private fun snapshotCurrentPlaybackState(): TvRemotePlaybackState {
        if (_pendingCastRequest.value != null) return _playbackState.value
        if (isProfileSelectionActive.value && _pendingProfileSelection.value == null) {
            return TvRemotePlaybackState(
                screen = TvRemoteScreen.PROFILE_SELECTION,
                updatedAtMs = clockMs()
            )
        }
        val player = attachedPlayerRef.get()?.binding ?: return _playbackState.value
        return player.snapshotState().also { _playbackState.value = it }
    }

    internal fun handleRemoteCommand(
        client: PairedRemoteClient,
        request: TvRemoteCommandRequest
    ): TvRemoteCommandResponse {
        val now = clockMs()
        return when (val command = request.command) {
            TvRemoteCommand.Ping -> {
                logInfo("Received ping from ${client.clientName} (${client.platform})")
                toastNotifier.showToast("Nuvio Remote: Ping from ${client.clientName}")
                TvRemoteCommandResponse(
                    ok = true,
                    commandId = request.commandId,
                    type = command.wireType,
                    message = "pong",
                    tvTimestampMs = now,
                    state = snapshotCurrentPlaybackState()
                )
            }

            is TvRemoteCommand.Toast -> {
                val rawMessage = command.message.trim().take(TvRemoteProtocol.TOAST_MESSAGE_MAX_LENGTH)
                val text = if (rawMessage.isNotBlank()) {
                    "${client.clientName}: $rawMessage"
                } else {
                    "Connected to ${client.clientName}"
                }
                logInfo("Received toast command from ${client.clientName}: $text")
                toastNotifier.showToast(text)
                TvRemoteCommandResponse(
                    ok = true,
                    commandId = request.commandId,
                    type = command.wireType,
                    message = "shown",
                    tvTimestampMs = now,
                    state = snapshotCurrentPlaybackState()
                )
            }

            is TvRemoteCommand.PlayPause -> handlePlayPause(request, command, now)
            is TvRemoteCommand.Seek -> handleSeek(request, command, now)
            is TvRemoteCommand.SelectSubtitle -> handleSelectSubtitle(request, command, now)
            is TvRemoteCommand.SetSubtitleOffset -> handleSetSubtitleOffset(request, command, now)
            is TvRemoteCommand.CastMedia -> handleCastMedia(client, request, command, now)
            is TvRemoteCommand.SelectAudio -> handleSelectAudio(request, command, now)
            is TvRemoteCommand.SetAudioDelay -> handleSetAudioDelay(request, command, now)
            is TvRemoteCommand.SetAudioAmp -> handleSetAudioAmp(request, command, now)
            is TvRemoteCommand.SetNightMode -> handleSetNightMode(request, command, now)
            is TvRemoteCommand.SetPlaybackSpeed -> handleSetPlaybackSpeed(request, command, now)
            is TvRemoteCommand.SelectChapter -> handleSelectChapter(request, command, now)
            TvRemoteCommand.ToggleAspectRatio -> handleSimplePlayerEvent(
                request,
                command,
                now,
                PlayerEvent.OnToggleAspectRatio,
                "aspect_toggled"
            )
            TvRemoteCommand.SwitchEngine -> handleSimplePlayerEvent(
                request,
                command,
                now,
                PlayerEvent.OnSwitchInternalPlayerEngine,
                "engine_switched"
            )
            is TvRemoteCommand.ToggleStreamInfo -> handleToggleStreamInfo(request, command, now)
            TvRemoteCommand.ToggleStatsHud -> handleSimplePlayerEvent(
                request,
                command,
                now,
                PlayerEvent.OnTogglePlayerStatsHud,
                "stats_toggled"
            )
            TvRemoteCommand.SkipIntro -> handleSimplePlayerEvent(
                request,
                command,
                now,
                PlayerEvent.OnSkipIntro,
                "intro_skipped"
            )
            TvRemoteCommand.PlayNextEpisode -> handleSimplePlayerEvent(
                request,
                command,
                now,
                PlayerEvent.OnPlayNextEpisode,
                "next_episode"
            )
            is TvRemoteCommand.SelectEpisode -> handleSelectEpisode(request, command, now)
            is TvRemoteCommand.OpenTvPanel -> handleOpenTvPanel(request, command, now)
            is TvRemoteCommand.ActivateProfile -> handleActivateProfile(client, request, command, now)
            is TvRemoteCommand.Unknown -> TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.rawType,
                error = TvRemoteProtocol.ERROR_UNSUPPORTED_COMMAND,
                tvTimestampMs = now,
                state = snapshotCurrentPlaybackState()
            )
        }
    }

    private fun handlePlayPause(
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.PlayPause,
        now: Long
    ): TvRemoteCommandResponse {
        val player = attachedPlayerRef.get()?.binding
            ?: return noActivePlayerResponse(request, now)
        val explicitPaused = command.paused
        val event = if (explicitPaused != null) {
            PlayerEvent.OnSetPlaybackPaused(paused = explicitPaused)
        } else {
            PlayerEvent.OnPlayPause
        }
        player.dispatch(event)
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = if (explicitPaused == true) "paused" else if (explicitPaused == false) "playing" else "toggled",
            tvTimestampMs = now,
            state = snapshotCurrentPlaybackState()
        )
    }

    private fun handleSeek(
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.Seek,
        now: Long
    ): TvRemoteCommandResponse {
        val player = attachedPlayerRef.get()?.binding
            ?: return noActivePlayerResponse(request, now)
        val event = when {
            command.positionMs != null -> PlayerEvent.OnSeekTo(command.positionMs.coerceAtLeast(0L))
            command.deltaMs != null -> PlayerEvent.OnSeekBy(command.deltaMs)
            else -> return TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.wireType,
                error = "missing_seek_target",
                tvTimestampMs = now,
                state = snapshotCurrentPlaybackState()
            )
        }
        player.dispatch(event)
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = "seeked",
            tvTimestampMs = now,
            state = snapshotCurrentPlaybackState()
        )
    }

    private fun handleSelectSubtitle(
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.SelectSubtitle,
        now: Long
    ): TvRemoteCommandResponse {
        val player = attachedPlayerRef.get()?.binding
            ?: return noActivePlayerResponse(request, now)
        return when (command.source) {
            TvRemoteSubtitleSource.OFF -> {
                player.dispatch(PlayerEvent.OnDisableSubtitles)
                TvRemoteCommandResponse(
                    ok = true,
                    commandId = request.commandId,
                    type = command.wireType,
                    message = "subtitles_off",
                    tvTimestampMs = now,
                    state = snapshotCurrentPlaybackState()
                )
            }

            TvRemoteSubtitleSource.INTERNAL -> {
                val trackIndex = command.trackIndex
                if (trackIndex == null || trackIndex < 0) {
                    TvRemoteCommandResponse(
                        ok = false,
                        commandId = request.commandId,
                        type = command.wireType,
                        error = "invalid_track_index",
                        tvTimestampMs = now,
                        state = snapshotCurrentPlaybackState()
                    )
                } else {
                    player.dispatch(PlayerEvent.OnSelectSubtitleTrack(trackIndex))
                    TvRemoteCommandResponse(
                        ok = true,
                        commandId = request.commandId,
                        type = command.wireType,
                        message = "internal_selected",
                        tvTimestampMs = now,
                        state = snapshotCurrentPlaybackState()
                    )
                }
            }

            TvRemoteSubtitleSource.ADDON -> {
                val match = player.findAddonSubtitle(
                    id = command.id?.trim(),
                    url = command.url?.trim()
                )
                if (match == null) {
                    TvRemoteCommandResponse(
                        ok = false,
                        commandId = request.commandId,
                        type = command.wireType,
                        error = "subtitle_not_found",
                        tvTimestampMs = now,
                        state = snapshotCurrentPlaybackState()
                    )
                } else {
                    player.dispatch(PlayerEvent.OnSelectAddonSubtitle(match))
                    TvRemoteCommandResponse(
                        ok = true,
                        commandId = request.commandId,
                        type = command.wireType,
                        message = "addon_selected",
                        tvTimestampMs = now,
                        state = snapshotCurrentPlaybackState()
                    )
                }
            }

            TvRemoteSubtitleSource.UNKNOWN -> TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.wireType,
                error = "invalid_subtitle_source",
                tvTimestampMs = now,
                state = snapshotCurrentPlaybackState()
            )
        }
    }

    private fun handleSetSubtitleOffset(
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.SetSubtitleOffset,
        now: Long
    ): TvRemoteCommandResponse {
        val player = attachedPlayerRef.get()?.binding
            ?: return noActivePlayerResponse(request, now)
        val event = when {
            command.reset -> PlayerEvent.OnResetSubtitleDelay(showOverlay = false)
            command.deltaMs != null -> PlayerEvent.OnAdjustSubtitleDelay(deltaMs = command.deltaMs, showOverlay = false)
            command.offsetMs != null -> {
                val minMs = maxOf(SUBTITLE_DELAY_MIN_MS, TvRemoteProtocol.SUBTITLE_OFFSET_MIN_MS)
                val maxMs = minOf(SUBTITLE_DELAY_MAX_MS, TvRemoteProtocol.SUBTITLE_OFFSET_MAX_MS)
                val clampedTarget = command.offsetMs.coerceIn(minMs, maxMs)
                val currentDelay = player.currentSubtitleDelayMs()
                PlayerEvent.OnAdjustSubtitleDelay(deltaMs = clampedTarget - currentDelay, showOverlay = false)
            }
            else -> return TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.wireType,
                error = "missing_offset_value",
                tvTimestampMs = now,
                state = snapshotCurrentPlaybackState()
            )
        }
        player.dispatch(event)
        val updatedState = snapshotCurrentPlaybackState()
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = "${updatedState.subtitleOffsetMs}ms",
            tvTimestampMs = now,
            state = updatedState
        )
    }

    private fun handleActivateProfile(
        client: PairedRemoteClient,
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.ActivateProfile,
        now: Long
    ): TvRemoteCommandResponse {
        if (client.authMode != TvRemoteAuthMode.ACCOUNT) {
            return TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.wireType,
                error = TvRemoteProtocol.ERROR_PROFILE_SWITCH_REQUIRES_ACCOUNT,
                tvTimestampMs = now,
                state = snapshotCurrentPlaybackState()
            )
        }
        val resolvedProfileId = resolveRemoteProfileId(command.profileId ?: client.profileId)
        if (isProfileLockedForRemote(resolvedProfileId)) {
            return profileLockedResponse(client, request, command, now, resolvedProfileId)
        }
        val targetProfileId = activateProfileFromRemote(client.userId, resolvedProfileId)
        val profileName = identitySource.profiles.value.firstOrNull { it.id == targetProfileId }?.name.orEmpty()
        logInfo("Activating profile #$targetProfileId ($profileName) from ${client.clientName}")
        if (isProfileSelectionActive.value) {
            _playbackState.value = TvRemotePlaybackState(
                screen = TvRemoteScreen.HOME,
                updatedAtMs = now
            )
        }
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = profileName.ifBlank { "profile_$targetProfileId" },
            tvTimestampMs = now,
            state = _playbackState.value
        )
    }

    private fun handleCastMedia(
        client: PairedRemoteClient,
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.CastMedia,
        now: Long
    ): TvRemoteCommandResponse {
        val castRequest = command.media
            ?: return TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.wireType,
                error = "missing_cast_payload",
                tvTimestampMs = now,
                state = snapshotCurrentPlaybackState()
            )

        if (castRequest.contentId.isBlank() ||
            castRequest.contentType.isBlank() ||
            castRequest.videoId.isBlank() ||
            castRequest.title.isBlank()
        ) {
            return TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.wireType,
                error = "invalid_cast_payload",
                tvTimestampMs = now,
                state = snapshotCurrentPlaybackState()
            )
        }

        if (isProfileSelectionActive.value) {
            if (client.authMode != TvRemoteAuthMode.ACCOUNT) {
                return TvRemoteCommandResponse(
                    ok = false,
                    commandId = request.commandId,
                    type = command.wireType,
                    error = TvRemoteProtocol.ERROR_PROFILE_SWITCH_REQUIRES_ACCOUNT,
                    tvTimestampMs = now,
                    state = snapshotCurrentPlaybackState()
                )
            }
            val resolvedProfileId = resolveRemoteProfileId(castRequest.profileId ?: client.profileId)
            if (isProfileLockedForRemote(resolvedProfileId)) {
                return profileLockedResponse(client, request, command, now, resolvedProfileId)
            }
            val targetProfileId = activateProfileFromRemote(
                userId = client.userId,
                requestedProfileId = resolvedProfileId
            )
            logInfo("Bypassing TV profile selection for cast from ${client.clientName} -> profile #$targetProfileId")
        }

        logInfo(
            "Casting from ${client.clientName}: title=${castRequest.title} " +
                "type=${castRequest.contentType} videoId=${castRequest.videoId} " +
                "direct=${castRequest.resolvedDirectStreamUrl != null}"
        )
        _pendingCastRequest.value = castRequest
        val episodeSubtitle = formatEpisodeSubtitle(
            season = castRequest.season,
            episode = castRequest.episode,
            episodeTitle = castRequest.episodeTitle
        )
        _playbackState.value = _playbackState.value.copy(
            screen = if (castRequest.resolvedDirectStreamUrl != null) TvRemoteScreen.PLAYER else TvRemoteScreen.STREAM,
            isBuffering = true,
            activeTitle = castRequest.title,
            subtitleTitle = episodeSubtitle,
            posterUrl = castRequest.poster,
            backdropUrl = castRequest.backdrop,
            contentId = castRequest.contentId,
            contentType = castRequest.contentType,
            season = castRequest.season,
            episode = castRequest.episode,
            updatedAtMs = now
        )
        toastNotifier.showToast("Casting ${castRequest.title} from ${client.clientName}")
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = "casting",
            tvTimestampMs = now,
            state = _playbackState.value
        )
    }

    private fun handleSimplePlayerEvent(
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand,
        now: Long,
        event: PlayerEvent,
        message: String
    ): TvRemoteCommandResponse {
        val player = attachedPlayerRef.get()?.binding
            ?: return noActivePlayerResponse(request, now)
        player.dispatch(event)
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = message,
            tvTimestampMs = now,
            state = snapshotCurrentPlaybackState()
        )
    }

    private fun handleSelectAudio(
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.SelectAudio,
        now: Long
    ): TvRemoteCommandResponse {
        val player = attachedPlayerRef.get()?.binding
            ?: return noActivePlayerResponse(request, now)
        val trackIndex = command.trackIndex
        if (trackIndex == null || trackIndex < 0) {
            return TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.wireType,
                error = "invalid_track_index",
                tvTimestampMs = now,
                state = snapshotCurrentPlaybackState()
            )
        }
        player.dispatch(PlayerEvent.OnSelectAudioTrack(trackIndex))
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = "audio_selected",
            tvTimestampMs = now,
            state = snapshotCurrentPlaybackState()
        )
    }

    private fun handleSetAudioDelay(
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.SetAudioDelay,
        now: Long
    ): TvRemoteCommandResponse {
        val player = attachedPlayerRef.get()?.binding
            ?: return noActivePlayerResponse(request, now)
        val current = player.currentAudioDelayMs()
        val target = when {
            command.reset -> 0
            command.delayMs != null -> command.delayMs.coerceIn(
                TvRemoteProtocol.AUDIO_DELAY_MIN_MS,
                TvRemoteProtocol.AUDIO_DELAY_MAX_MS
            )
            command.deltaMs != null -> (current + command.deltaMs).coerceIn(
                TvRemoteProtocol.AUDIO_DELAY_MIN_MS,
                TvRemoteProtocol.AUDIO_DELAY_MAX_MS
            )
            else -> return TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.wireType,
                error = "missing_delay_value",
                tvTimestampMs = now,
                state = snapshotCurrentPlaybackState()
            )
        }
        player.dispatch(PlayerEvent.OnSetAudioDelayMs(target))
        val updated = snapshotCurrentPlaybackState()
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = "${updated.audioDelayMs}ms",
            tvTimestampMs = now,
            state = updated
        )
    }

    private fun handleSetAudioAmp(
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.SetAudioAmp,
        now: Long
    ): TvRemoteCommandResponse {
        val player = attachedPlayerRef.get()?.binding
            ?: return noActivePlayerResponse(request, now)
        val db = command.db
            ?: return TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.wireType,
                error = "missing_db",
                tvTimestampMs = now,
                state = snapshotCurrentPlaybackState()
            )
        player.dispatch(
            PlayerEvent.OnSetAudioAmplificationDb(
                db.coerceIn(TvRemoteProtocol.AUDIO_AMP_MIN_DB, TvRemoteProtocol.AUDIO_AMP_MAX_DB)
            )
        )
        val updated = snapshotCurrentPlaybackState()
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = "+${updated.audioAmplificationDb}dB",
            tvTimestampMs = now,
            state = updated
        )
    }

    private fun handleSetNightMode(
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.SetNightMode,
        now: Long
    ): TvRemoteCommandResponse {
        val player = attachedPlayerRef.get()?.binding
            ?: return noActivePlayerResponse(request, now)
        val mode = when (command.mode) {
            TvRemoteNightMode.OFF -> NightMode.OFF
            TvRemoteNightMode.LIGHT -> NightMode.LIGHT
            TvRemoteNightMode.MEDIUM -> NightMode.MEDIUM
            TvRemoteNightMode.STRONG -> NightMode.STRONG
            TvRemoteNightMode.UNKNOWN, null -> when (command.enabled) {
                true -> NightMode.MEDIUM
                false, null -> NightMode.OFF
            }
        }
        player.dispatch(PlayerEvent.OnSetNightMode(mode))
        val updated = snapshotCurrentPlaybackState()
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = updated.nightMode.wireValue,
            tvTimestampMs = now,
            state = updated
        )
    }

    private fun handleSetPlaybackSpeed(
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.SetPlaybackSpeed,
        now: Long
    ): TvRemoteCommandResponse {
        val player = attachedPlayerRef.get()?.binding
            ?: return noActivePlayerResponse(request, now)
        val speed = command.speed
            ?: return TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.wireType,
                error = "missing_speed",
                tvTimestampMs = now,
                state = snapshotCurrentPlaybackState()
            )
        player.dispatch(
            PlayerEvent.OnSetPlaybackSpeed(
                speed.coerceIn(TvRemoteProtocol.PLAYBACK_SPEED_MIN, TvRemoteProtocol.PLAYBACK_SPEED_MAX)
            )
        )
        val updated = snapshotCurrentPlaybackState()
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = "${updated.playbackSpeed}x",
            tvTimestampMs = now,
            state = updated
        )
    }

    private fun handleSelectChapter(
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.SelectChapter,
        now: Long
    ): TvRemoteCommandResponse {
        val player = attachedPlayerRef.get()?.binding
            ?: return noActivePlayerResponse(request, now)
        val event = when (command.skip) {
            TvRemoteChapterSkipDirection.NEXT -> PlayerEvent.OnSkipChapter(forward = true)
            TvRemoteChapterSkipDirection.PREVIOUS -> PlayerEvent.OnSkipChapter(forward = false)
            TvRemoteChapterSkipDirection.UNKNOWN -> return TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.wireType,
                error = "invalid_chapter",
                tvTimestampMs = now,
                state = snapshotCurrentPlaybackState()
            )
            null -> {
                val index = command.index
                if (index != null && index >= 0) {
                    PlayerEvent.OnSelectChapter(index)
                } else {
                    return TvRemoteCommandResponse(
                        ok = false,
                        commandId = request.commandId,
                        type = command.wireType,
                        error = "invalid_chapter",
                        tvTimestampMs = now,
                        state = snapshotCurrentPlaybackState()
                    )
                }
            }
        }
        player.dispatch(event)
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = "chapter_selected",
            tvTimestampMs = now,
            state = snapshotCurrentPlaybackState()
        )
    }

    private fun handleToggleStreamInfo(
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.ToggleStreamInfo,
        now: Long
    ): TvRemoteCommandResponse {
        val player = attachedPlayerRef.get()?.binding
            ?: return noActivePlayerResponse(request, now)
        val event = if (player.isStreamInfoOverlayVisible()) {
            PlayerEvent.OnDismissStreamInfo
        } else {
            PlayerEvent.OnShowStreamInfo
        }
        player.dispatch(event)
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = "stream_info_toggled",
            tvTimestampMs = now,
            state = snapshotCurrentPlaybackState()
        )
    }

    private fun handleSelectEpisode(
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.SelectEpisode,
        now: Long
    ): TvRemoteCommandResponse {
        val player = attachedPlayerRef.get()?.binding
            ?: return noActivePlayerResponse(request, now)
        val match = player.findEpisode(
            videoId = command.videoId?.trim(),
            season = command.season,
            episode = command.episode
        )
        if (match == null) {
            return TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.wireType,
                error = "episode_not_found",
                tvTimestampMs = now,
                state = snapshotCurrentPlaybackState()
            )
        }
        player.dispatch(PlayerEvent.OnEpisodeSelected(video = match, manualSelection = false))
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = "episode_selected",
            tvTimestampMs = now,
            state = snapshotCurrentPlaybackState()
        )
    }

    private fun handleOpenTvPanel(
        request: TvRemoteCommandRequest,
        command: TvRemoteCommand.OpenTvPanel,
        now: Long
    ): TvRemoteCommandResponse {
        val player = attachedPlayerRef.get()?.binding
            ?: return noActivePlayerResponse(request, now)
        val event = when (command.panel) {
            TvRemotePanel.SOURCES -> PlayerEvent.OnShowSourcesPanel
            TvRemotePanel.EPISODES -> PlayerEvent.OnShowEpisodesPanel
            TvRemotePanel.PARTY -> PlayerEvent.OnShowPartyPanel
            TvRemotePanel.CHAPTERS -> PlayerEvent.OnShowChaptersPanel
            TvRemotePanel.STREAM_INFO -> PlayerEvent.OnShowStreamInfo
            TvRemotePanel.DISMISS -> PlayerEvent.OnDismissTransientOverlay
            TvRemotePanel.UNKNOWN -> return TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.wireType,
                error = "invalid_panel",
                tvTimestampMs = now,
                state = snapshotCurrentPlaybackState()
            )
        }
        player.dispatch(event)
        return TvRemoteCommandResponse(
            ok = true,
            commandId = request.commandId,
            type = command.wireType,
            message = "panel_${command.panel.wireValue}",
            tvTimestampMs = now,
            state = snapshotCurrentPlaybackState()
        )
    }

    private fun noActivePlayerResponse(
        request: TvRemoteCommandRequest,
        now: Long
    ): TvRemoteCommandResponse = TvRemoteCommandResponse(
        ok = false,
        commandId = request.commandId,
        type = request.command.wireType,
        error = TvRemoteProtocol.ERROR_NO_ACTIVE_PLAYER,
        tvTimestampMs = now,
        state = snapshotCurrentPlaybackState()
    )

    private fun logInfo(message: String) {
        runCatching { Log.i(TAG, message) }
    }

    private fun logWarn(message: String) {
        runCatching { Log.w(TAG, message) }
    }
}
