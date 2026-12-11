package com.nuvio.tv.core.remote

import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.domain.model.UserProfile
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.ui.screens.player.PlayerEvent
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class TvRemoteAdvertisement(
    val port: Int,
    val deviceId: String,
    val deviceName: String,
    val appVersion: String,
    val accountHash: String,
    val profileId: Int,
    val profileName: String,
    val lanPairingAllowed: Boolean = true
)

interface TvRemoteAdvertiser {
    suspend fun advertise(advertisement: TvRemoteAdvertisement)
    suspend fun stop()
}

interface TvRemoteServer {
    val boundPort: Int
    val isRunning: Boolean
    fun updateIdentity(identity: ActiveTvIdentity?)
    fun migrateSessionsToProfile(userId: String?, profileId: Int)
    fun clearSessions()
    fun activeSessions(): List<PairedRemoteClient>
    fun stop()
}

interface TvRemoteServerFactory {
    fun startOnAvailablePort(
        deviceId: String,
        deviceNameProvider: () -> String,
        appVersion: String,
        stateProvider: () -> TvRemotePlaybackState,
        onCommand: (PairedRemoteClient, TvRemoteCommandRequest) -> TvRemoteCommandResponse,
        onSessionsChanged: (List<PairedRemoteClient>) -> Unit = {},
        onClientPaired: (PairedRemoteClient) -> Unit = {},
        preferredPort: Int = TvRemoteProtocol.DEFAULT_PREFERRED_PORT,
        maxPreferredAttempts: Int = 5
    ): TvRemoteServer?
}

interface TvRemoteIdentitySource {
    val authState: StateFlow<AuthState>
    val activeProfileId: StateFlow<Int>
    val profiles: StateFlow<List<UserProfile>>
    val lanPairingEnabled: StateFlow<Boolean>
        get() = DEFAULT_LAN_PAIRING_ENABLED
    /** Profile id -> PIN enabled. Remote clients must never bypass a profile's PIN lock. */
    val profilePinEnabled: StateFlow<Map<Int, Boolean>>
        get() = DEFAULT_PROFILE_PIN_ENABLED
    suspend fun setActiveProfile(profileId: Int)

    companion object {
        private val DEFAULT_LAN_PAIRING_ENABLED = MutableStateFlow(true)
        private val DEFAULT_PROFILE_PIN_ENABLED = MutableStateFlow<Map<Int, Boolean>>(emptyMap())
    }
}

interface TvRemoteDeviceMetadataProvider {
    fun currentDeviceId(): String
    fun currentDeviceName(): String
    fun appVersion(): String
}

interface TvRemoteToastNotifier {
    fun showToast(message: String)
}

interface TvRemotePlayerBinding {
    val stateFlow: Flow<TvRemotePlaybackState>
    fun snapshotState(): TvRemotePlaybackState
    fun currentSubtitleDelayMs(): Int
    fun currentAudioDelayMs(): Int
    fun isStreamInfoOverlayVisible(): Boolean
    fun findAddonSubtitle(id: String?, url: String?): Subtitle?
    fun findEpisode(videoId: String?, season: Int?, episode: Int?): Video?
    fun dispatch(event: PlayerEvent)
}

interface TvRemotePlayerBindingFactory {
    fun create(viewModel: PlayerViewModel): TvRemotePlayerBinding
}

interface TvRemoteController {
    val connectedClients: StateFlow<List<PairedRemoteClient>>
    val playbackState: StateFlow<TvRemotePlaybackState>
    val pendingCastRequest: StateFlow<TvRemoteCastRequest?>
    val pendingProfileSelection: StateFlow<Int?>

    fun onAppForeground()
    fun onAppBackground()
    fun setProfileSelectionActive(active: Boolean)
    fun consumePendingProfileSelection(profileId: Int)
    fun consumeCastRequest(request: TvRemoteCastRequest)
    fun attachPlayer(viewModel: PlayerViewModel)
    fun detachPlayer(viewModel: PlayerViewModel)
    fun onNavigationRouteChanged(route: String?)
    fun updatePlaybackState(transform: (TvRemotePlaybackState) -> TvRemotePlaybackState)
}
