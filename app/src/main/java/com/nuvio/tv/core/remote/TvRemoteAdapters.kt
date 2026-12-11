package com.nuvio.tv.core.remote

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.auth.currentDeviceClientMetadata
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.sync.SyncClientIdentity
import com.nuvio.tv.data.local.ProfileLockStateDataStore
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.domain.model.UserProfile
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.ui.screens.player.PlaybackTimelineState
import com.nuvio.tv.ui.screens.player.PlayerChapters
import com.nuvio.tv.ui.screens.player.PlayerEvent
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

private const val ADAPTER_TAG = "TvRemoteAdapters"
private const val MAIN_DISPATCH_TIMEOUT_MS = 250L

@Singleton
class DefaultTvRemoteIdentitySource @Inject constructor(
    private val authManager: AuthManager,
    private val profileManager: ProfileManager,
    profileLockStateDataStore: ProfileLockStateDataStore
) : TvRemoteIdentitySource {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val authState: StateFlow<AuthState> = authManager.authState
    override val activeProfileId: StateFlow<Int> = profileManager.activeProfileId
    override val profiles: StateFlow<List<UserProfile>> = profileManager.profiles
    override val profilePinEnabled: StateFlow<Map<Int, Boolean>> =
        profileLockStateDataStore.pinEnabled.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    override suspend fun setActiveProfile(profileId: Int) {
        profileManager.setActiveProfile(profileId)
    }
}

@Singleton
class AndroidTvRemoteDeviceMetadataProvider @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val syncClientIdentity: SyncClientIdentity
) : TvRemoteDeviceMetadataProvider {
    override fun currentDeviceId(): String = syncClientIdentity.currentClientId()

    override fun currentDeviceName(): String = currentDeviceClientMetadata(context).deviceName

    override fun appVersion(): String = BuildConfig.VERSION_NAME.ifBlank { "dev" }
}

@Singleton
class AndroidTvRemoteToastNotifier @Inject constructor(
    @param:ApplicationContext private val context: Context
) : TvRemoteToastNotifier {
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun showToast(message: String) {
        mainHandler.post {
            runCatching {
                Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).show()
            }
        }
    }
}

@Singleton
class AndroidTvRemotePlayerBindingFactory @Inject constructor(
    @param:ApplicationContext private val context: Context
) : TvRemotePlayerBindingFactory {
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun create(viewModel: PlayerViewModel): TvRemotePlayerBinding =
        PlayerViewModelRemoteBinding(
            context = context,
            mainHandler = mainHandler,
            viewModel = viewModel
        )
}

private class PlayerViewModelRemoteBinding(
    private val context: Context,
    private val mainHandler: Handler,
    private val viewModel: PlayerViewModel
) : TvRemotePlayerBinding {

    override val stateFlow: Flow<TvRemotePlaybackState> =
        combine(viewModel.uiState, viewModel.playbackTimeline) { ui, timeline ->
            projectPlayerState(ui, timeline)
        }

    override fun snapshotState(): TvRemotePlaybackState =
        projectPlayerState(viewModel.uiState.value, viewModel.playbackTimeline.value)

    override fun currentSubtitleDelayMs(): Int = viewModel.uiState.value.subtitleDelayMs

    override fun currentAudioDelayMs(): Int = viewModel.uiState.value.audioDelayMs

    override fun isStreamInfoOverlayVisible(): Boolean = viewModel.uiState.value.showStreamInfoOverlay

    override fun findAddonSubtitle(id: String?, url: String?): Subtitle? =
        viewModel.uiState.value.addonSubtitles.firstOrNull { sub ->
            (!url.isNullOrBlank() && sub.url == url) ||
                (!id.isNullOrBlank() && addonSubtitleRemoteId(sub) == id)
        }

    override fun findEpisode(videoId: String?, season: Int?, episode: Int?): Video? {
        val allEpisodes = viewModel.uiState.value.episodesAll.ifEmpty { viewModel.uiState.value.episodes }
        return allEpisodes.firstOrNull { video ->
            (!videoId.isNullOrBlank() && video.id == videoId) ||
                (season != null && episode != null && video.season == season && video.episode == episode)
        }
    }

    override fun dispatch(event: PlayerEvent) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            viewModel.onEvent(event)
            return
        }
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                viewModel.onEvent(event)
            } catch (error: Throwable) {
                Log.w(ADAPTER_TAG, "PlayerEvent dispatch failed for $event", error)
            } finally {
                latch.countDown()
            }
        }
        latch.await(MAIN_DISPATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun projectPlayerState(
        ui: PlayerUiState,
        timeline: PlaybackTimelineState
    ): TvRemotePlaybackState {
        val selectedAddon = ui.selectedAddonSubtitle
        val internalList = ui.subtitleTracks.map { track ->
            val isSelected = selectedAddon == null && ui.selectedSubtitleTrackIndex == track.index
            val lang = track.language?.takeIf { it.isNotBlank() }?.let {
                Subtitle.languageCodeToName(it)
            }.orEmpty()
            val label = track.name.takeIf { it.isNotBlank() }
                ?: lang.ifBlank { "Track ${track.index + 1}" }
            val details = listOfNotNull(
                track.codec?.takeIf { it.isNotBlank() },
                if (track.isForced) "Forced" else null
            ).joinToString(" · ")
            TvRemoteSubtitleOption(
                id = "internal:${track.index}",
                source = TvRemoteSubtitleSource.INTERNAL,
                label = label,
                language = lang,
                detail = details.ifBlank { "Embedded" },
                trackIndex = track.index,
                isSelected = isSelected
            )
        }

        val addonList = ui.addonSubtitles.map { sub ->
            val isSelected = selectedAddon != null &&
                (selectedAddon.url == sub.url || selectedAddon.id == sub.id)
            val lang = sub.getDisplayLanguage().ifBlank { sub.lang }
            val label = sub.label?.takeIf { it.isNotBlank() } ?: lang.ifBlank { "Subtitle" }
            TvRemoteSubtitleOption(
                id = addonSubtitleRemoteId(sub),
                source = TvRemoteSubtitleSource.ADDON,
                label = label,
                language = lang,
                detail = sub.addonName.ifBlank { "Online" },
                url = sub.url,
                isSelected = isSelected
            )
        }

        val allSubtitles = internalList + addonList
        val activeOption = allSubtitles.firstOrNull { it.isSelected }
        val subtitlesOff = activeOption == null

        val audioList = ui.audioTracks.map { track ->
            val isSelected = ui.selectedAudioTrackIndex == track.index
            val lang = track.language?.takeIf { it.isNotBlank() }?.let {
                Subtitle.languageCodeToName(it)
            }.orEmpty()
            val label = track.name.takeIf { it.isNotBlank() }
                ?: lang.ifBlank { "Track ${track.index + 1}" }
            val channels = when (track.channelCount) {
                1 -> "Mono"
                2 -> "Stereo"
                6 -> "5.1"
                8 -> "7.1"
                null, 0 -> null
                else -> "${track.channelCount}ch"
            }
            val details = listOfNotNull(
                lang.takeIf { it.isNotBlank() && !label.contains(it, ignoreCase = true) },
                track.codec?.takeIf { it.isNotBlank() },
                channels
            ).joinToString(" · ")
            TvRemoteAudioOption(
                index = track.index,
                label = label,
                language = lang,
                detail = details,
                isSelected = isSelected
            )
        }
        val activeAudio = audioList.firstOrNull { it.isSelected }

        val currentPos = timeline.currentPosition.coerceAtLeast(0L)
        val activeChapterIndex = if (ui.chapters.isNotEmpty()) {
            PlayerChapters.indexAt(ui.chapters, currentPos)
        } else {
            -1
        }
        val chapterList = ui.chapters.mapIndexed { idx, chapter ->
            TvRemoteChapterOption(
                index = idx,
                title = chapter.title?.takeIf { it.isNotBlank() } ?: "Chapter ${idx + 1}",
                startMs = chapter.startMs,
                isCurrent = idx == activeChapterIndex
            )
        }

        val currentSeasonEpisodes = ui.episodes
            .ifEmpty {
                val targetSeason = ui.currentSeason
                if (targetSeason != null) {
                    ui.episodesAll.filter { it.season == targetSeason }
                } else {
                    emptyList()
                }
            }
            .take(50)
            .mapNotNull { video ->
                val ep = video.episode ?: return@mapNotNull null
                val seasonNum = video.season ?: ui.currentSeason ?: 1
                TvRemoteEpisodeOption(
                    videoId = video.id,
                    season = seasonNum,
                    episode = ep,
                    title = video.title.ifBlank { "Episode $ep" },
                    isCurrent = (ui.currentSeason == seasonNum && ui.currentEpisode == ep) ||
                        (!ui.currentVideoId.isNullOrBlank() && ui.currentVideoId == video.id)
                )
            }

        val nextEp = ui.nextEpisode
        val nextEpLabel = nextEp?.let {
            val code = "S${it.season} · E${it.episode}"
            if (it.title.isNotBlank()) "$code — ${it.title}" else code
        }

        val activeParty = runCatching { viewModel.party.state.value.party }.getOrNull()
        val aspectLabel = runCatching { context.getString(ui.aspectMode.labelResId) }
            .getOrElse { ui.aspectMode.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() } }
        val engineLabel = when (ui.internalPlayerEngine) {
            InternalPlayerEngine.MVP_PLAYER -> "MPV"
            InternalPlayerEngine.EXOPLAYER -> "ExoPlayer"
            InternalPlayerEngine.AUTO -> "Auto"
        }

        val displayTitle = ui.contentName?.takeIf { it.isNotBlank() }
            ?: ui.title.takeIf { it.isNotBlank() }
        val subtitleTitle = formatEpisodeSubtitle(
            season = ui.currentSeason,
            episode = ui.currentEpisode,
            episodeTitle = ui.currentEpisodeTitle
        )

        return TvRemotePlaybackState(
            isPlaying = ui.isPlaying && !ui.playbackEnded,
            isBuffering = !ui.playbackEnded && (ui.isBuffering || ui.showLoadingOverlay),
            screen = TvRemoteScreen.PLAYER,
            activeTitle = displayTitle,
            subtitleTitle = subtitleTitle,
            posterUrl = null,
            backdropUrl = ui.backdrop,
            contentId = viewModel.controller.contentId,
            contentType = ui.contentType,
            videoId = ui.currentVideoId,
            season = ui.currentSeason,
            episode = ui.currentEpisode,
            positionMs = currentPos,
            durationMs = timeline.duration.coerceAtLeast(0L),
            subtitleOffsetMs = ui.subtitleDelayMs,
            subtitlesOff = subtitlesOff,
            activeSubtitleLabel = activeOption?.let { opt ->
                if (opt.detail.isNotBlank() && !opt.label.contains(opt.detail, ignoreCase = true)) {
                    "${opt.label} · ${opt.detail}"
                } else {
                    opt.label
                }
            },
            subtitlesLoading = ui.isLoadingAddonSubtitles,
            subtitles = allSubtitles,
            currentStreamName = ui.currentStreamName?.takeIf { it.isNotBlank() },
            currentStreamAddon = ui.currentStreamAddonName?.takeIf { it.isNotBlank() },
            audioTracks = audioList,
            activeAudioLabel = activeAudio?.let { opt ->
                if (opt.detail.isNotBlank()) "${opt.label} · ${opt.detail}" else opt.label
            },
            audioDelayMs = ui.audioDelayMs,
            audioAmplificationDb = ui.audioAmplificationDb,
            audioAmplificationAvailable = ui.isAudioAmplificationAvailable,
            nightMode = TvRemoteNightMode.fromWireValue(ui.nightMode.settingValue),
            nightModeAvailable = ui.isNightModeAvailable,
            playbackSpeed = ui.playbackSpeed,
            aspectModeLabel = aspectLabel,
            playerEngineLabel = engineLabel,
            chapters = chapterList,
            episodes = currentSeasonEpisodes,
            hasNextEpisode = nextEp != null && nextEp.hasAired,
            nextEpisodeLabel = nextEpLabel,
            hasSkipIntro = ui.activeSkipInterval != null && !ui.skipIntervalDismissed,
            partyCode = activeParty?.code,
            partyMemberCount = activeParty?.members?.size ?: 0,
            showStreamInfo = ui.showStreamInfoOverlay,
            statsHudEnabled = ui.playerStatsHudEnabled,
            statsHudAvailable = ui.playerStatsHudButtonAvailable,
            updatedAtMs = System.currentTimeMillis()
        )
    }
}

internal fun addonSubtitleRemoteId(subtitle: Subtitle): String =
    "addon:${subtitle.id.ifBlank { subtitle.url }}"

internal fun formatEpisodeSubtitle(
    season: Int?,
    episode: Int?,
    episodeTitle: String?
): String? {
    val code = if (season != null && episode != null) "S$season · E$episode" else null
    val cleanTitle = episodeTitle?.trim()?.takeIf { it.isNotBlank() }
    return listOfNotNull(code, cleanTitle).joinToString(" — ").takeIf { it.isNotBlank() }
}
