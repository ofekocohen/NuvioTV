package com.nuvio.tv.core.remote

import com.nuvio.tv.data.local.NightMode
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.domain.model.UserProfile
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.ui.screens.player.PlayerEvent
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.ui.screens.player.SUBTITLE_DELAY_MAX_MS
import com.nuvio.tv.ui.screens.player.SUBTITLE_DELAY_MIN_MS
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

@OptIn(ExperimentalCoroutinesApi::class)
class TvRemoteControllerHostTest {

    @Test
    fun lifecycleStartsStopsAndReAdvertisesOnForegroundAuthAndProfileChanges() = runTest {
        val env = createHostEnv(this)

        // Backgrounded + signed out -> nothing starts
        advanceUntilIdle()
        assertEquals(0, env.serverFactory.startCount)
        assertTrue(env.advertiser.advertisements.isEmpty())

        // Foregrounded while signed out with LAN casting enabled -> starts server in guest LAN mode
        env.host.onAppForeground()
        advanceUntilIdle()
        assertEquals(1, env.serverFactory.startCount)
        assertEquals(1, env.advertiser.advertisements.size)
        val guestAd = env.advertiser.advertisements.last()
        assertEquals("", guestAd.accountHash)
        assertTrue(guestAd.lanPairingAllowed)

        // Disabling LAN casting while signed out stops server and advertiser cleanly
        env.identitySource.lanPairingEnabledFlow.value = false
        advanceUntilIdle()
        assertTrue(env.serverFactory.lastServer?.stopped == true)

        // Re-enabling LAN casting + Full account sign-in -> advertises hashed account (never raw userId)
        env.identitySource.lanPairingEnabledFlow.value = true
        env.identitySource.authStateFlow.value = AuthState.FullAccount("user-secret-99", "ofek@example.com")
        advanceUntilIdle()
        assertEquals(2, env.serverFactory.startCount)
        val signedInAd = env.advertiser.advertisements.last()
        assertEquals(TvRemoteProtocol.accountHash("user-secret-99"), signedInAd.accountHash)
        assertEquals(1, signedInAd.profileId)
        assertEquals("Ofek", signedInAd.profileName)

        // Switching profile re-advertises and updates server identity without restarting server
        val adsBeforeProfileSwitch = env.advertiser.advertisements.size
        env.identitySource.activeProfileIdFlow.value = 2
        advanceUntilIdle()
        assertEquals(2, env.serverFactory.startCount)
        assertEquals(adsBeforeProfileSwitch + 1, env.advertiser.advertisements.size)
        assertEquals(2, env.advertiser.advertisements.last().profileId)
        assertEquals("Kids", env.advertiser.advertisements.last().profileName)
        assertEquals(2, env.serverFactory.lastServer?.lastIdentity?.profileId)

        // Backgrounding stops advertiser and server cleanly
        val stopsBeforeBackground = env.advertiser.stopCount
        env.host.onAppBackground()
        advanceUntilIdle()
        assertEquals(stopsBeforeBackground + 1, env.advertiser.stopCount)
        assertTrue(env.serverFactory.lastServer?.stopped == true)
        assertTrue(env.host.connectedClients.value.isEmpty())
    }

    @Test
    fun guestLanClientCannotBypassProfileSelectionOrSwitchProfilesAndTriggersConnectToast() = runTest {
        val env = createHostEnv(this)
        env.host.onAppForeground()
        advanceUntilIdle()

        val guestClient = sampleClient(userId = null, profileId = 1, authMode = TvRemoteAuthMode.LAN)

        // Option A connect toast fires when a LAN guest client pairs
        env.serverFactory.lastOnClientPaired?.invoke(guestClient)
        assertTrue(env.toastNotifier.messages.any { it == "Connected to Pixel" })

        // Guest LAN client cannot switch TV profiles
        val activateResp = env.host.handleRemoteCommand(
            guestClient,
            TvRemoteCommandRequest("g-act", TvRemoteCommand.ActivateProfile(profileId = 2))
        )
        assertFalse(activateResp.ok)
        assertEquals(TvRemoteProtocol.ERROR_PROFILE_SWITCH_REQUIRES_ACCOUNT, activateResp.error)
        assertNull(env.host.pendingProfileSelection.value)

        // Guest LAN client cannot bypass TV profile selection via cast_media (protects PIN-locked profiles)
        env.host.setProfileSelectionActive(true)
        val castRequest = TvRemoteCastRequest(
            contentId = "tt0133093",
            contentType = "movie",
            videoId = "tt0133093",
            title = "The Matrix",
            streamUrl = "https://cdn.example/matrix.mkv"
        )
        val blockedCast = env.host.handleRemoteCommand(
            guestClient,
            TvRemoteCommandRequest("g-cast-blocked", TvRemoteCommand.CastMedia(media = castRequest))
        )
        assertFalse(blockedCast.ok)
        assertEquals(TvRemoteProtocol.ERROR_PROFILE_SWITCH_REQUIRES_ACCOUNT, blockedCast.error)
        assertNull(env.host.pendingCastRequest.value)

        // Once TV leaves profile selection, guest LAN client can cast direct stream URLs normally
        env.host.setProfileSelectionActive(false)
        val allowedCast = env.host.handleRemoteCommand(
            guestClient,
            TvRemoteCommandRequest("g-cast-ok", TvRemoteCommand.CastMedia(media = castRequest))
        )
        assertTrue(allowedCast.ok)
        assertEquals("The Matrix", env.host.pendingCastRequest.value?.title)
    }

    @Test
    fun serverStartupFailureDoesNotAdvertiseOrCrash() = runTest {
        val env = createHostEnv(this, failServerStart = true)
        env.identitySource.authStateFlow.value = AuthState.FullAccount("user-1", "a@b.com")
        env.host.onAppForeground()
        advanceUntilIdle()

        assertEquals(1, env.serverFactory.startCount)
        assertTrue(env.advertiser.advertisements.isEmpty())
        assertNull(env.host.currentServerPort())
    }

    @Test
    fun exhaustiveTypedCommandHandlingCoversHappyAndFailurePaths() = runTest {
        val env = createHostEnv(this)
        val client = sampleClient()

        // Without an attached player, playback commands fail with no_active_player
        val noPlayerResp = env.host.handleRemoteCommand(
            client,
            TvRemoteCommandRequest("c0", TvRemoteCommand.PlayPause())
        )
        assertFalse(noPlayerResp.ok)
        assertEquals(TvRemoteProtocol.ERROR_NO_ACTIVE_PLAYER, noPlayerResp.error)

        // Ping and toast still succeed without an active player
        val pingResp = env.host.handleRemoteCommand(client, TvRemoteCommandRequest("c-ping", TvRemoteCommand.Ping))
        assertTrue(pingResp.ok)
        assertEquals("pong", pingResp.message)
        assertTrue(env.toastNotifier.messages.any { it.contains("Ping from Pixel") })

        val toastResp = env.host.handleRemoteCommand(client, TvRemoteCommandRequest("c-toast", TvRemoteCommand.Toast("Hi")))
        assertTrue(toastResp.ok)
        assertTrue(env.toastNotifier.messages.any { it == "Pixel: Hi" })

        // Attach fake player binding
        val playerKey = Any()
        val binding = FakePlayerBinding(
            initialState = TvRemotePlaybackState(isPlaying = true, screen = TvRemoteScreen.PLAYER, activeTitle = "Dune"),
            addonSubtitles = listOf(
                Subtitle(
                    id = "he-sub-1",
                    url = "https://subs.test/he.srt",
                    lang = "heb",
                    addonName = "OpenSubtitles",
                    addonLogo = null,
                    label = "Hebrew"
                )
            ),
            episodes = listOf(
                Video(
                    id = "tt1:1:4",
                    title = "Episode 4",
                    released = null,
                    thumbnail = null,
                    season = 1,
                    episode = 4,
                    overview = null
                )
            )
        )
        env.host.attachPlayerBinding(playerKey, binding)
        advanceUntilIdle()

        // Play/pause: toggle & explicit pause
        assertTrue(env.host.handleRemoteCommand(client, TvRemoteCommandRequest("1", TvRemoteCommand.PlayPause())).ok)
        assertEquals(PlayerEvent.OnPlayPause, binding.dispatchedEvents.last())

        val pauseResp = env.host.handleRemoteCommand(
            client,
            TvRemoteCommandRequest("2", TvRemoteCommand.PlayPause(paused = true))
        )
        assertEquals("paused", pauseResp.message)
        assertEquals(PlayerEvent.OnSetPlaybackPaused(true), binding.dispatchedEvents.last())

        // Seek: clamp negative positionMs to 0, deltaMs, and missing target failure
        assertTrue(env.host.handleRemoteCommand(client, TvRemoteCommandRequest("3", TvRemoteCommand.Seek(positionMs = -500L))).ok)
        assertEquals(PlayerEvent.OnSeekTo(0L), binding.dispatchedEvents.last())
        assertTrue(env.host.handleRemoteCommand(client, TvRemoteCommandRequest("4", TvRemoteCommand.Seek(deltaMs = 10_000L))).ok)
        assertEquals(PlayerEvent.OnSeekBy(10_000L), binding.dispatchedEvents.last())
        assertEquals(
            "missing_seek_target",
            env.host.handleRemoteCommand(client, TvRemoteCommandRequest("5", TvRemoteCommand.Seek())).error
        )

        // Subtitles: internal valid/invalid, addon found/not found, off, unknown source
        assertEquals(
            "invalid_track_index",
            env.host.handleRemoteCommand(
                client,
                TvRemoteCommandRequest("6", TvRemoteCommand.SelectSubtitle(source = TvRemoteSubtitleSource.INTERNAL, trackIndex = -1))
            ).error
        )
        assertTrue(
            env.host.handleRemoteCommand(
                client,
                TvRemoteCommandRequest("7", TvRemoteCommand.SelectSubtitle(source = TvRemoteSubtitleSource.INTERNAL, trackIndex = 2))
            ).ok
        )
        assertEquals(PlayerEvent.OnSelectSubtitleTrack(2), binding.dispatchedEvents.last())

        assertTrue(
            env.host.handleRemoteCommand(
                client,
                TvRemoteCommandRequest("8", TvRemoteCommand.SelectSubtitle(source = TvRemoteSubtitleSource.ADDON, id = "addon:he-sub-1"))
            ).ok
        )
        assertTrue(binding.dispatchedEvents.last() is PlayerEvent.OnSelectAddonSubtitle)

        assertEquals(
            "subtitle_not_found",
            env.host.handleRemoteCommand(
                client,
                TvRemoteCommandRequest("9", TvRemoteCommand.SelectSubtitle(source = TvRemoteSubtitleSource.ADDON, id = "addon:missing"))
            ).error
        )
        assertEquals(
            "invalid_subtitle_source",
            env.host.handleRemoteCommand(
                client,
                TvRemoteCommandRequest("10", TvRemoteCommand.SelectSubtitle(source = TvRemoteSubtitleSource.UNKNOWN))
            ).error
        )
        assertTrue(
            env.host.handleRemoteCommand(
                client,
                TvRemoteCommandRequest("10b", TvRemoteCommand.SelectSubtitle(source = TvRemoteSubtitleSource.OFF))
            ).ok
        )
        assertEquals(PlayerEvent.OnDisableSubtitles, binding.dispatchedEvents.last())

        // Subtitle offset: absolute clamped to aligned bounds, reset, missing
        val effectiveMax = minOf(SUBTITLE_DELAY_MAX_MS, TvRemoteProtocol.SUBTITLE_OFFSET_MAX_MS)
        val effectiveMin = maxOf(SUBTITLE_DELAY_MIN_MS, TvRemoteProtocol.SUBTITLE_OFFSET_MIN_MS)
        binding.subtitleDelayMs = 200
        assertTrue(
            env.host.handleRemoteCommand(
                client,
                TvRemoteCommandRequest("11", TvRemoteCommand.SetSubtitleOffset(offsetMs = effectiveMax + 50_000))
            ).ok
        )
        assertEquals(
            PlayerEvent.OnAdjustSubtitleDelay(deltaMs = effectiveMax - 200, showOverlay = false),
            binding.dispatchedEvents.last()
        )
        binding.subtitleDelayMs = -100
        assertTrue(
            env.host.handleRemoteCommand(
                client,
                TvRemoteCommandRequest("12", TvRemoteCommand.SetSubtitleOffset(offsetMs = effectiveMin - 50_000))
            ).ok
        )
        assertEquals(
            PlayerEvent.OnAdjustSubtitleDelay(deltaMs = effectiveMin - (-100), showOverlay = false),
            binding.dispatchedEvents.last()
        )
        assertEquals(
            "missing_offset_value",
            env.host.handleRemoteCommand(client, TvRemoteCommandRequest("13", TvRemoteCommand.SetSubtitleOffset())).error
        )

        // Audio select, delay clamping [-5000, 5000], amp clamping [0, 15], night mode, speed clamping [0.25, 2.0]
        assertEquals(
            "invalid_track_index",
            env.host.handleRemoteCommand(client, TvRemoteCommandRequest("13b", TvRemoteCommand.SelectAudio(-1))).error
        )
        assertTrue(env.host.handleRemoteCommand(client, TvRemoteCommandRequest("13c", TvRemoteCommand.SelectAudio(1))).ok)
        assertEquals(PlayerEvent.OnSelectAudioTrack(1), binding.dispatchedEvents.last())

        binding.audioDelayMs = 4900
        assertTrue(
            env.host.handleRemoteCommand(client, TvRemoteCommandRequest("14", TvRemoteCommand.SetAudioDelay(deltaMs = 500))).ok
        )
        assertEquals(PlayerEvent.OnSetAudioDelayMs(TvRemoteProtocol.AUDIO_DELAY_MAX_MS), binding.dispatchedEvents.last())

        assertTrue(env.host.handleRemoteCommand(client, TvRemoteCommandRequest("15", TvRemoteCommand.SetAudioAmp(db = 99))).ok)
        assertEquals(PlayerEvent.OnSetAudioAmplificationDb(TvRemoteProtocol.AUDIO_AMP_MAX_DB), binding.dispatchedEvents.last())
        assertEquals(
            "missing_db",
            env.host.handleRemoteCommand(client, TvRemoteCommandRequest("16", TvRemoteCommand.SetAudioAmp())).error
        )

        assertTrue(
            env.host.handleRemoteCommand(client, TvRemoteCommandRequest("17", TvRemoteCommand.SetNightMode(enabled = true))).ok
        )
        assertEquals(PlayerEvent.OnSetNightMode(NightMode.MEDIUM), binding.dispatchedEvents.last())
        assertTrue(
            env.host.handleRemoteCommand(
                client,
                TvRemoteCommandRequest("17b", TvRemoteCommand.SetNightMode(mode = TvRemoteNightMode.STRONG))
            ).ok
        )
        assertEquals(PlayerEvent.OnSetNightMode(NightMode.STRONG), binding.dispatchedEvents.last())

        assertTrue(
            env.host.handleRemoteCommand(client, TvRemoteCommandRequest("18", TvRemoteCommand.SetPlaybackSpeed(speed = 5.0f))).ok
        )
        assertEquals(PlayerEvent.OnSetPlaybackSpeed(TvRemoteProtocol.PLAYBACK_SPEED_MAX), binding.dispatchedEvents.last())

        // Chapters, episodes, simple events, stream info toggle, TV panels, unknown discriminator -> UNSUPPORTED_COMMAND
        assertTrue(
            env.host.handleRemoteCommand(
                client,
                TvRemoteCommandRequest("19", TvRemoteCommand.SelectChapter(skip = TvRemoteChapterSkipDirection.NEXT))
            ).ok
        )
        assertEquals(PlayerEvent.OnSkipChapter(forward = true), binding.dispatchedEvents.last())
        assertEquals(
            "invalid_chapter",
            env.host.handleRemoteCommand(
                client,
                TvRemoteCommandRequest("20", TvRemoteCommand.SelectChapter(skip = TvRemoteChapterSkipDirection.UNKNOWN))
            ).error
        )

        assertTrue(env.host.handleRemoteCommand(client, TvRemoteCommandRequest("20b", TvRemoteCommand.ToggleAspectRatio)).ok)
        assertEquals(PlayerEvent.OnToggleAspectRatio, binding.dispatchedEvents.last())
        assertTrue(env.host.handleRemoteCommand(client, TvRemoteCommandRequest("20c", TvRemoteCommand.SwitchEngine)).ok)
        assertEquals(PlayerEvent.OnSwitchInternalPlayerEngine, binding.dispatchedEvents.last())
        assertTrue(env.host.handleRemoteCommand(client, TvRemoteCommandRequest("20d", TvRemoteCommand.ToggleStatsHud)).ok)
        assertEquals(PlayerEvent.OnTogglePlayerStatsHud, binding.dispatchedEvents.last())
        assertTrue(env.host.handleRemoteCommand(client, TvRemoteCommandRequest("20e", TvRemoteCommand.SkipIntro)).ok)
        assertEquals(PlayerEvent.OnSkipIntro, binding.dispatchedEvents.last())
        assertTrue(env.host.handleRemoteCommand(client, TvRemoteCommandRequest("20f", TvRemoteCommand.PlayNextEpisode)).ok)
        assertEquals(PlayerEvent.OnPlayNextEpisode, binding.dispatchedEvents.last())

        assertTrue(
            env.host.handleRemoteCommand(
                client,
                TvRemoteCommandRequest("21", TvRemoteCommand.SelectEpisode(season = 1, episode = 4))
            ).ok
        )
        assertTrue(binding.dispatchedEvents.last() is PlayerEvent.OnEpisodeSelected)
        assertEquals(
            "episode_not_found",
            env.host.handleRemoteCommand(
                client,
                TvRemoteCommandRequest("22", TvRemoteCommand.SelectEpisode(season = 9, episode = 9))
            ).error
        )

        binding.streamInfoVisible = false
        assertTrue(env.host.handleRemoteCommand(client, TvRemoteCommandRequest("23", TvRemoteCommand.ToggleStreamInfo)).ok)
        assertEquals(PlayerEvent.OnShowStreamInfo, binding.dispatchedEvents.last())
        binding.streamInfoVisible = true
        assertTrue(env.host.handleRemoteCommand(client, TvRemoteCommandRequest("24", TvRemoteCommand.ToggleStreamInfo)).ok)
        assertEquals(PlayerEvent.OnDismissStreamInfo, binding.dispatchedEvents.last())

        assertTrue(
            env.host.handleRemoteCommand(client, TvRemoteCommandRequest("24b", TvRemoteCommand.OpenTvPanel(TvRemotePanel.SOURCES))).ok
        )
        assertEquals(PlayerEvent.OnShowSourcesPanel, binding.dispatchedEvents.last())
        assertEquals(
            "invalid_panel",
            env.host.handleRemoteCommand(client, TvRemoteCommandRequest("25", TvRemoteCommand.OpenTvPanel(TvRemotePanel.UNKNOWN))).error
        )

        val unknownResp = env.host.handleRemoteCommand(
            client,
            TvRemoteCommandRequest("26", TvRemoteCommand.Unknown("future_hdr_command"))
        )
        assertFalse(unknownResp.ok)
        assertEquals(TvRemoteProtocol.ERROR_UNSUPPORTED_COMMAND, unknownResp.error)
        assertEquals("future_hdr_command", unknownResp.type)

        // Detaching player resets playback state to home
        env.host.detachPlayerBinding(playerKey)
        assertEquals(TvRemoteScreen.HOME, env.host.playbackState.value.screen)
    }

    @Test
    fun castMediaAndProfileSelectionBypassWorkForDirectAndStreamFallback() = runTest {
        val env = createHostEnv(this)
        env.identitySource.authStateFlow.value = AuthState.FullAccount("user-cast", "c@d.com")
        env.host.onAppForeground()
        advanceUntilIdle()

        val client = sampleClient(userId = "user-cast", profileId = 1)

        // Put TV on profile selection screen
        env.host.setProfileSelectionActive(true)
        assertEquals(TvRemoteScreen.PROFILE_SELECTION, env.host.playbackState.value.screen)

        // Invalid cast payloads rejected cleanly
        assertEquals(
            "missing_cast_payload",
            env.host.handleRemoteCommand(client, TvRemoteCommandRequest("c1", TvRemoteCommand.CastMedia(null))).error
        )
        assertEquals(
            "invalid_cast_payload",
            env.host.handleRemoteCommand(
                client,
                TvRemoteCommandRequest(
                    "c2",
                    TvRemoteCommand.CastMedia(
                        TvRemoteCastRequest(contentId = "", contentType = "movie", videoId = "v1", title = "")
                    )
                )
            ).error
        )

        // Cast with stream metadata only while on profile_selection bypasses profile selection to profile #2
        val streamOnlyCast = TvRemoteCastRequest(
            contentId = "tt0903747",
            contentType = "series",
            videoId = "tt0903747:1:3",
            title = "Breaking Bad",
            season = 1,
            episode = 3,
            episodeTitle = "Bag in the River",
            profileId = 2
        )
        val castResp = env.host.handleRemoteCommand(
            client,
            TvRemoteCommandRequest(commandId = "c3", command = TvRemoteCommand.CastMedia(streamOnlyCast))
        )
        advanceUntilIdle()
        assertTrue(castResp.ok)
        assertEquals(2, env.host.pendingProfileSelection.value)
        assertEquals(2, env.identitySource.activeProfileId.value)
        assertEquals(Pair("user-cast", 2), env.serverFactory.lastServer?.lastMigratedProfile)
        assertEquals(streamOnlyCast, env.host.pendingCastRequest.value)
        assertEquals(TvRemoteScreen.STREAM, env.host.playbackState.value.screen)
        assertEquals("S1 · E3 — Bag in the River", env.host.playbackState.value.subtitleTitle)

        // Navigating to stream route while cast is pending preserves optimistic loading state
        env.host.onNavigationRouteChanged("stream/tt0903747")
        assertEquals("Breaking Bad", env.host.playbackState.value.activeTitle)
        assertEquals(TvRemoteScreen.STREAM, env.host.playbackState.value.screen)

        // Consuming cast request & exiting profile selection, then direct cast sets screen=PLAYER
        env.host.consumeCastRequest(streamOnlyCast)
        env.host.setProfileSelectionActive(false)
        assertNull(env.host.pendingCastRequest.value)

        val directCast = streamOnlyCast.copy(infoHash = "abcdef0123456789")
        val directResp = env.host.handleRemoteCommand(
            client,
            TvRemoteCommandRequest(commandId = "c4", command = TvRemoteCommand.CastMedia(directCast))
        )
        assertTrue(directResp.ok)
        assertEquals("torrent://abcdef0123456789", directCast.resolvedDirectStreamUrl)
        assertEquals(TvRemoteScreen.PLAYER, env.host.playbackState.value.screen)

        // Cast command JSON from a newer mobile version containing extra unknown fields still decodes and succeeds
        val newerCastReq = TvRemoteProtocol.json.decodeFromString(
            TvRemoteCommandRequest.serializer(),
            """
            {
              "commandId": "c4b",
              "command": {
                "type": "cast_media",
                "media": {
                  "contentId": "tt0903747",
                  "contentType": "series",
                  "videoId": "tt0903747:1:4",
                  "title": "Breaking Bad",
                  "season": 1,
                  "episode": 4,
                  "streamUrl": "https://cdn.example/bb-s1e4.mkv",
                  "futureHdrPreference": "dolby_vision"
                },
                "clientAppVersion": "9.0.0"
              }
            }
            """.trimIndent()
        )
        val newerCastResp = env.host.handleRemoteCommand(client, newerCastReq)
        assertTrue(newerCastResp.ok)
        assertEquals(TvRemoteScreen.PLAYER, env.host.playbackState.value.screen)
        assertEquals("S1 · E4", env.host.playbackState.value.subtitleTitle)

        // Explicit activate_profile with nonexistent profileId falls back to current active profile
        env.host.setProfileSelectionActive(true)
        val activateResp = env.host.handleRemoteCommand(
            client,
            TvRemoteCommandRequest("c5", TvRemoteCommand.ActivateProfile(profileId = 999))
        )
        assertTrue(activateResp.ok)
        assertEquals(2, env.host.pendingProfileSelection.value)
        assertEquals(TvRemoteScreen.HOME, env.host.playbackState.value.screen)
    }

    @Test
    fun remoteCannotActivateOrCastIntoPinLockedProfile() = runTest {
        val env = createHostEnv(this)
        env.identitySource.authStateFlow.value = AuthState.FullAccount("user-pin", "p@d.com")
        env.identitySource.profilePinEnabledFlow.value = mapOf(2 to true)
        env.host.onAppForeground()
        advanceUntilIdle()
        val client = sampleClient(userId = "user-pin", profileId = 1)

        // Switching from the active profile to a locked one is refused.
        val activateLocked = env.host.handleRemoteCommand(
            client,
            TvRemoteCommandRequest("p1", TvRemoteCommand.ActivateProfile(profileId = 2))
        )
        assertFalse(activateLocked.ok)
        assertEquals(TvRemoteProtocol.ERROR_PROFILE_LOCKED, activateLocked.error)
        assertEquals(1, env.identitySource.activeProfileId.value)
        assertNull(env.host.pendingProfileSelection.value)

        // Casting through the profile picker into a locked profile is refused too.
        env.host.setProfileSelectionActive(true)
        val castLocked = env.host.handleRemoteCommand(
            client,
            TvRemoteCommandRequest(
                "p2",
                TvRemoteCommand.CastMedia(
                    TvRemoteCastRequest(
                        contentId = "tt1",
                        contentType = "movie",
                        videoId = "tt1",
                        title = "Locked",
                        profileId = 2
                    )
                )
            )
        )
        assertFalse(castLocked.ok)
        assertEquals(TvRemoteProtocol.ERROR_PROFILE_LOCKED, castLocked.error)
        assertNull(env.host.pendingCastRequest.value)
        assertEquals(1, env.identitySource.activeProfileId.value)

        // When the active profile itself is locked, the picker (PIN entry) cannot be dismissed remotely.
        env.identitySource.profilePinEnabledFlow.value = mapOf(1 to true)
        val activateActiveLocked = env.host.handleRemoteCommand(
            client,
            TvRemoteCommandRequest("p3", TvRemoteCommand.ActivateProfile(profileId = 1))
        )
        assertEquals(TvRemoteProtocol.ERROR_PROFILE_LOCKED, activateActiveLocked.error)
        assertEquals(TvRemoteScreen.PROFILE_SELECTION, env.host.playbackState.value.screen)

        // Once the TV has left the picker, re-activating the already unlocked active profile is fine.
        env.host.setProfileSelectionActive(false)
        val activateUnlocked = env.host.handleRemoteCommand(
            client,
            TvRemoteCommandRequest("p4", TvRemoteCommand.ActivateProfile(profileId = 1))
        )
        assertTrue(activateUnlocked.ok)
    }

    @Test
    fun liveIntegrationWithRealHttpServerAndMultipleLinkedClients() {
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val identitySource = FakeIdentitySource(
            initialAuth = AuthState.FullAccount("user-live-1", "live@test.com"),
            initialProfileId = 1
        )
        val advertiser = FakeAdvertiser()
        val toastNotifier = FakeToastNotifier()
        val host = TvRemoteControllerHost(
            identitySource = identitySource,
            deviceMetadataProvider = FakeDeviceMetadataProvider("tv-live-1", "Living Room Shield"),
            advertiser = advertiser,
            serverFactory = NanoHttpdTvRemoteServerFactory(),
            playerBindingFactory = ThrowingPlayerBindingFactory,
            toastNotifier = toastNotifier,
            scope = ioScope,
            clockMs = { 50_000L }
        )

        try {
            host.onAppForeground()
            waitUntil { host.currentServerPort() != null && advertiser.advertisements.isNotEmpty() }
            val port = requireNotNull(host.currentServerPort())
            val baseUrl = "http://127.0.0.1:$port"

            // Two phones pair concurrently with the same TV host
            val tokenPhoneA = pairOverHttp(baseUrl, "user-live-1", "tv-live-1", "phone-a", "Pixel", 1)
            val tokenPhoneB = pairOverHttp(baseUrl, "user-live-1", "tv-live-1", "phone-b", "iPhone", 1)
            waitUntil { host.connectedClients.value.size == 2 }

            val playerBinding = FakePlayerBinding(
                initialState = TvRemotePlaybackState(
                    isPlaying = true,
                    screen = TvRemoteScreen.PLAYER,
                    activeTitle = "Interstellar"
                )
            )
            host.attachPlayerBinding("player-1", playerBinding)

            val offsetResp = sendCommandOverHttp(
                baseUrl,
                tokenPhoneA,
                TvRemoteCommandRequest("cmd-1", TvRemoteCommand.SetSubtitleOffset(deltaMs = 250))
            )
            assertTrue(offsetResp.ok)
            assertEquals(250, offsetResp.state?.subtitleOffsetMs)

            // Phone B polls /remote/state and observes Phone A's subtitle offset change
            val stateB = fetchStateOverHttp(baseUrl, tokenPhoneB)
            assertTrue(stateB.ok)
            assertEquals("Interstellar", stateB.state?.activeTitle)
            assertEquals(250, stateB.state?.subtitleOffsetMs)

            // Phone A casts while TV is on profile selection -> switches to profile 2 and migrates BOTH phones
            host.setProfileSelectionActive(true)
            val castResp = sendCommandOverHttp(
                baseUrl,
                tokenPhoneA,
                TvRemoteCommandRequest(
                    commandId = "cmd-cast",
                    command = TvRemoteCommand.CastMedia(
                        TvRemoteCastRequest(
                            contentId = "tt0816692",
                            contentType = "movie",
                            videoId = "tt0816692",
                            title = "Interstellar",
                            streamUrl = "https://cdn.example/interstellar.mp4",
                            profileId = 2
                        )
                    )
                )
            )
            assertTrue(castResp.ok)
            waitUntil { identitySource.activeProfileId.value == 2 }

            // Both phones remain authenticated after the migrated profile switch
            assertTrue(fetchStateOverHttp(baseUrl, tokenPhoneA).ok)
            assertTrue(fetchStateOverHttp(baseUrl, tokenPhoneB).ok)
        } finally {
            host.onAppBackground()
            waitUntil { host.currentServerPort() == null }
            ioScope.cancel()
        }
    }

    // --- Helpers & Fakes ---

    private data class HostEnv(
        val host: TvRemoteControllerHost,
        val identitySource: FakeIdentitySource,
        val advertiser: FakeAdvertiser,
        val serverFactory: FakeServerFactory,
        val toastNotifier: FakeToastNotifier
    )

    private fun createHostEnv(testScope: TestScope, failServerStart: Boolean = false): HostEnv {
        val identitySource = FakeIdentitySource()
        val advertiser = FakeAdvertiser()
        val serverFactory = FakeServerFactory(failStart = failServerStart)
        val toastNotifier = FakeToastNotifier()
        val host = TvRemoteControllerHost(
            identitySource = identitySource,
            deviceMetadataProvider = FakeDeviceMetadataProvider("tv-test-1", "Test TV"),
            advertiser = advertiser,
            serverFactory = serverFactory,
            playerBindingFactory = ThrowingPlayerBindingFactory,
            toastNotifier = toastNotifier,
            scope = CoroutineScope(testScope.backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScope.testScheduler)),
            clockMs = { 123_456L }
        )
        return HostEnv(host, identitySource, advertiser, serverFactory, toastNotifier)
    }

    private fun sampleClient(
        userId: String? = "user-1",
        profileId: Int = 1,
        authMode: TvRemoteAuthMode = TvRemoteAuthMode.ACCOUNT
    ) = PairedRemoteClient(
        clientId = "phone-1",
        clientName = "Pixel",
        platform = "android",
        sessionToken = "tok-1",
        userId = userId,
        profileId = profileId,
        authMode = authMode,
        pairedAtMs = 1L,
        lastSeenAtMs = 1L
    )

    private class FakeIdentitySource(
        initialAuth: AuthState = AuthState.SignedOut,
        initialProfileId: Int = 1,
        initialLanPairingEnabled: Boolean = true
    ) : TvRemoteIdentitySource {
        val authStateFlow = MutableStateFlow(initialAuth)
        val activeProfileIdFlow = MutableStateFlow(initialProfileId)
        val lanPairingEnabledFlow = MutableStateFlow(initialLanPairingEnabled)
        val profilePinEnabledFlow = MutableStateFlow<Map<Int, Boolean>>(emptyMap())
        val profilesFlow = MutableStateFlow(
            listOf(
                UserProfile(id = 1, name = "Ofek", avatarColorHex = "#FFFFFF"),
                UserProfile(id = 2, name = "Kids", avatarColorHex = "#00FF00")
            )
        )

        override val authState: StateFlow<AuthState> = authStateFlow.asStateFlow()
        override val activeProfileId: StateFlow<Int> = activeProfileIdFlow.asStateFlow()
        override val profiles: StateFlow<List<UserProfile>> = profilesFlow.asStateFlow()
        override val lanPairingEnabled: StateFlow<Boolean> = lanPairingEnabledFlow.asStateFlow()
        override val profilePinEnabled: StateFlow<Map<Int, Boolean>> = profilePinEnabledFlow.asStateFlow()

        override suspend fun setActiveProfile(profileId: Int) {
            activeProfileIdFlow.value = profileId
        }
    }

    private class FakeDeviceMetadataProvider(
        private val deviceId: String,
        private val deviceName: String
    ) : TvRemoteDeviceMetadataProvider {
        override fun currentDeviceId(): String = deviceId
        override fun currentDeviceName(): String = deviceName
        override fun appVersion(): String = "1.0.0-test"
    }

    private class FakeAdvertiser : TvRemoteAdvertiser {
        val advertisements = mutableListOf<TvRemoteAdvertisement>()
        var stopCount = 0

        override suspend fun advertise(advertisement: TvRemoteAdvertisement) {
            advertisements += advertisement
        }

        override suspend fun stop() {
            stopCount += 1
        }
    }

    private class FakeToastNotifier : TvRemoteToastNotifier {
        val messages = mutableListOf<String>()
        override fun showToast(message: String) {
            messages += message
        }
    }

    private class FakeServer : TvRemoteServer {
        override val boundPort: Int = 41820
        override var isRunning: Boolean = true
        var stopped: Boolean = false
        var lastIdentity: ActiveTvIdentity? = null
        var lastMigratedProfile: Pair<String?, Int>? = null
        private val sessions = mutableListOf<PairedRemoteClient>()

        override fun updateIdentity(identity: ActiveTvIdentity?) {
            lastIdentity = identity
        }

        override fun migrateSessionsToProfile(userId: String?, profileId: Int) {
            lastMigratedProfile = userId to profileId
        }

        override fun clearSessions() {
            sessions.clear()
        }

        override fun activeSessions(): List<PairedRemoteClient> = sessions.toList()

        override fun stop() {
            isRunning = false
            stopped = true
        }
    }

    private class FakeServerFactory(private val failStart: Boolean = false) : TvRemoteServerFactory {
        var startCount = 0
        var lastServer: FakeServer? = null
        var lastOnClientPaired: ((PairedRemoteClient) -> Unit)? = null

        override fun startOnAvailablePort(
            deviceId: String,
            deviceNameProvider: () -> String,
            appVersion: String,
            stateProvider: () -> TvRemotePlaybackState,
            onCommand: (PairedRemoteClient, TvRemoteCommandRequest) -> TvRemoteCommandResponse,
            onSessionsChanged: (List<PairedRemoteClient>) -> Unit,
            onClientPaired: (PairedRemoteClient) -> Unit,
            preferredPort: Int,
            maxPreferredAttempts: Int
        ): TvRemoteServer? {
            startCount += 1
            lastOnClientPaired = onClientPaired
            if (failStart) return null
            return FakeServer().also { lastServer = it }
        }
    }

    private object ThrowingPlayerBindingFactory : TvRemotePlayerBindingFactory {
        override fun create(viewModel: PlayerViewModel): TvRemotePlayerBinding {
            error("Unexpected PlayerViewModel creation in unit test")
        }
    }

    private class FakePlayerBinding(
        initialState: TvRemotePlaybackState = TvRemotePlaybackState(screen = TvRemoteScreen.PLAYER),
        private val addonSubtitles: List<Subtitle> = emptyList(),
        private val episodes: List<Video> = emptyList()
    ) : TvRemotePlayerBinding {
        val mutableState = MutableStateFlow(initialState)
        val dispatchedEvents = mutableListOf<PlayerEvent>()
        var subtitleDelayMs: Int = initialState.subtitleOffsetMs
        var audioDelayMs: Int = initialState.audioDelayMs
        var streamInfoVisible: Boolean = initialState.showStreamInfo

        override val stateFlow: Flow<TvRemotePlaybackState> = mutableState
        override fun snapshotState(): TvRemotePlaybackState = mutableState.value.copy(
            subtitleOffsetMs = subtitleDelayMs,
            audioDelayMs = audioDelayMs,
            showStreamInfo = streamInfoVisible
        )
        override fun currentSubtitleDelayMs(): Int = subtitleDelayMs
        override fun currentAudioDelayMs(): Int = audioDelayMs
        override fun isStreamInfoOverlayVisible(): Boolean = streamInfoVisible

        override fun findAddonSubtitle(id: String?, url: String?): Subtitle? =
            addonSubtitles.firstOrNull { sub ->
                (!url.isNullOrBlank() && sub.url == url) ||
                    (!id.isNullOrBlank() && addonSubtitleRemoteId(sub) == id)
            }

        override fun findEpisode(videoId: String?, season: Int?, episode: Int?): Video? =
            episodes.firstOrNull { video ->
                (!videoId.isNullOrBlank() && video.id == videoId) ||
                    (season != null && episode != null && video.season == season && video.episode == episode)
            }

        override fun dispatch(event: PlayerEvent) {
            dispatchedEvents += event
            when (event) {
                is PlayerEvent.OnAdjustSubtitleDelay -> subtitleDelayMs += event.deltaMs
                is PlayerEvent.OnResetSubtitleDelay -> subtitleDelayMs = 0
                is PlayerEvent.OnSetAudioDelayMs -> audioDelayMs = event.delayMs
                is PlayerEvent.OnSetAudioAmplificationDb -> mutableState.value = mutableState.value.copy(audioAmplificationDb = event.db)
                is PlayerEvent.OnSetNightMode -> mutableState.value = mutableState.value.copy(
                    nightMode = TvRemoteNightMode.fromWireValue(event.mode.settingValue)
                )
                is PlayerEvent.OnSetPlaybackSpeed -> mutableState.value = mutableState.value.copy(playbackSpeed = event.speed)
                PlayerEvent.OnShowStreamInfo -> streamInfoVisible = true
                PlayerEvent.OnDismissStreamInfo -> streamInfoVisible = false
                else -> Unit
            }
        }
    }

    private fun pairOverHttp(
        baseUrl: String,
        userId: String,
        tvDeviceId: String,
        clientId: String,
        clientName: String,
        profileId: Int
    ): String {
        val nonce = "0011223344556677"
        val req = TvRemotePairRequest(
            clientId = clientId,
            clientName = clientName,
            platform = "android",
            profileId = profileId,
            nonce = nonce,
            proof = TvRemoteProtocol.pairingProof(userId, profileId, tvDeviceId, clientId, nonce)
        )
        val (code, body) = rawHttp("POST", "$baseUrl/remote/pair", body = TvRemoteProtocol.json.encodeToString(req))
        assertEquals(200, code)
        val parsed = TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(body)
        assertTrue(parsed.ok)
        return requireNotNull(parsed.sessionToken)
    }

    private fun sendCommandOverHttp(
        baseUrl: String,
        token: String,
        request: TvRemoteCommandRequest
    ): TvRemoteCommandResponse {
        val (code, body) = rawHttp(
            "POST",
            "$baseUrl/remote/command",
            headers = mapOf(TvRemoteProtocol.TOKEN_HEADER to token),
            body = TvRemoteProtocol.json.encodeToString(TvRemoteCommandRequest.serializer(), request)
        )
        assertEquals(200, code)
        return TvRemoteProtocol.json.decodeFromString(body)
    }

    private fun fetchStateOverHttp(baseUrl: String, token: String): TvRemoteStateResponse {
        val (code, body) = rawHttp(
            "GET",
            "$baseUrl/remote/state",
            headers = mapOf(TvRemoteProtocol.TOKEN_HEADER to token)
        )
        assertEquals(200, code)
        return TvRemoteProtocol.json.decodeFromString(body)
    }

    private fun rawHttp(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null
    ): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 3_000
            readTimeout = 3_000
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
        }
        val code = conn.responseCode
        val stream = if (code in 200..399) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        conn.disconnect()
        return code to text
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) {
                throw AssertionError("Timed out after ${timeoutMs}ms waiting for condition")
            }
            Thread.sleep(20)
        }
    }
}
