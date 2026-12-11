package com.nuvio.tv.core.remote

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class TvRemoteHttpServerTest {

    @Test
    fun protocolHashesSanitizationAndServiceNamesMatchGoldenContract() {
        val userId = "user-1234-abcd"
        val profileId = 2
        val tvId = "nuvio-tv-abcdef123456"
        val clientId = "nuvio-mobile-9876543210fedcba"
        val nonce = "0011223344556677"

        assertEquals("0bba3ffff514b0dd", TvRemoteProtocol.accountHash(userId))
        assertEquals(
            "59d8cc7e8b1dae5c70acfdfa1c94c5cd2609cf9ad3d324b444583f220c4951cf",
            TvRemoteProtocol.pairingProof(
                userId = userId,
                profileId = profileId,
                tvDeviceId = tvId,
                clientId = clientId,
                nonce = nonce
            )
        )
        assertEquals("http://192.168.1.42:41820", TvRemoteProtocol.baseUrl("192.168.1.42", 41820))
        assertEquals("http://[fe80::1]:41820", TvRemoteProtocol.baseUrl("fe80::1", 41820))

        // TXT sanitization strips newlines and enforces UTF-8 byte ceiling (including multi-byte chars)
        assertEquals("Living  Room TV", TvRemoteProtocol.sanitizeTxtValue("  Living\r\nRoom\nTV  ", 40))
        val hebrewTruncated = TvRemoteProtocol.sanitizeTxtValue("סלון ראשי של אופק", 10)
        assertTrue(hebrewTruncated.toByteArray(Charsets.UTF_8).size <= 10)
        assertEquals("", TvRemoteProtocol.sanitizeTxtValue("   ", 10))

        // Service name extracts last 6 alphanumerics or falls back to "device"
        assertEquals("NuvioTV-123456", TvRemoteProtocol.buildServiceName("nuvio-tv-abc-123456"))
        assertEquals("NuvioTV-device", TvRemoteProtocol.buildServiceName("---"))
    }

    @Test
    fun contractEveryCommandVariantAndFallbackEnumRoundTripsCleanly() {
        val allVariants: List<Pair<String, TvRemoteCommand>> = listOf(
            "ping" to TvRemoteCommand.Ping,
            "toast" to TvRemoteCommand.Toast(message = "Hello TV"),
            "play_pause" to TvRemoteCommand.PlayPause(paused = true),
            "seek" to TvRemoteCommand.Seek(positionMs = 45_000L, deltaMs = null),
            "select_subtitle" to TvRemoteCommand.SelectSubtitle(
                source = TvRemoteSubtitleSource.ADDON,
                id = "addon:he-1",
                url = "https://subs.test/he.srt"
            ),
            "set_subtitle_offset" to TvRemoteCommand.SetSubtitleOffset(offsetMs = 250, deltaMs = null, reset = false),
            "cast_media" to TvRemoteCommand.CastMedia(
                media = TvRemoteCastRequest(
                    contentId = "tt0903747",
                    contentType = "series",
                    videoId = "tt0903747:1:1",
                    title = "Breaking Bad",
                    season = 1,
                    episode = 1,
                    streamUrl = "https://cdn.test/bb.mkv",
                    profileId = 2
                )
            ),
            "select_audio" to TvRemoteCommand.SelectAudio(trackIndex = 1),
            "set_audio_delay" to TvRemoteCommand.SetAudioDelay(deltaMs = -100),
            "set_audio_amp" to TvRemoteCommand.SetAudioAmp(db = 6),
            "set_night_mode" to TvRemoteCommand.SetNightMode(mode = TvRemoteNightMode.STRONG),
            "set_playback_speed" to TvRemoteCommand.SetPlaybackSpeed(speed = 1.25f),
            "select_chapter" to TvRemoteCommand.SelectChapter(skip = TvRemoteChapterSkipDirection.NEXT),
            "toggle_aspect_ratio" to TvRemoteCommand.ToggleAspectRatio,
            "switch_engine" to TvRemoteCommand.SwitchEngine,
            "toggle_stream_info" to TvRemoteCommand.ToggleStreamInfo,
            "toggle_stats_hud" to TvRemoteCommand.ToggleStatsHud,
            "skip_intro" to TvRemoteCommand.SkipIntro,
            "play_next_episode" to TvRemoteCommand.PlayNextEpisode,
            "select_episode" to TvRemoteCommand.SelectEpisode(videoId = "tt0903747:1:2", season = 1, episode = 2),
            "open_tv_panel" to TvRemoteCommand.OpenTvPanel(panel = TvRemotePanel.SOURCES),
            "activate_profile" to TvRemoteCommand.ActivateProfile(profileId = 2)
        )

        for ((expectedType, command) in allVariants) {
            assertEquals(expectedType, command.wireType)
            val request = TvRemoteCommandRequest(commandId = "id-$expectedType", command = command)
            val encoded = TvRemoteProtocol.json.encodeToString(TvRemoteCommandRequest.serializer(), request)
            val jsonTree = TvRemoteProtocol.json.parseToJsonElement(encoded).jsonObject
            assertEquals(expectedType, jsonTree["command"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
            val decoded = TvRemoteProtocol.json.decodeFromString(TvRemoteCommandRequest.serializer(), encoded)
            assertEquals(request, decoded)
        }

        // Unknown command discriminator decodes to TvRemoteCommand.Unknown without throwing
        val unknownCmdJson = """
            {"commandId":"u1","command":{"type":"set_future_hdr_mode","mode":"dolby_vision","nested":{"a":1}}}
        """.trimIndent()
        val decodedUnknown = TvRemoteProtocol.json.decodeFromString(TvRemoteCommandRequest.serializer(), unknownCmdJson)
        assertEquals(TvRemoteCommand.Unknown("set_future_hdr_mode"), decodedUnknown.command)

        // Unknown enum values decode safely to UNKNOWN across all fallback-safe enums
        val futureStateJson = """
            {
              "screen": "future_vr_theater",
              "nightMode": "ultra_cinematic",
              "subtitles": [{"id":"x","source":"ai_live_translate","label":"Live"}]
            }
        """.trimIndent()
        val decodedState = TvRemoteProtocol.json.decodeFromString(TvRemotePlaybackState.serializer(), futureStateJson)
        assertEquals(TvRemoteScreen.UNKNOWN, decodedState.screen)
        assertEquals(TvRemoteNightMode.UNKNOWN, decodedState.nightMode)
        assertEquals(TvRemoteSubtitleSource.UNKNOWN, decodedState.subtitles.single().source)

        val futurePanelReq = TvRemoteProtocol.json.decodeFromString(
            TvRemoteCommandRequest.serializer(),
            """{"commandId":"p1","command":{"type":"open_tv_panel","panel":"equalizer_v2"}}"""
        )
        assertEquals(TvRemoteCommand.OpenTvPanel(TvRemotePanel.UNKNOWN), futurePanelReq.command)

        val futureChapterReq = TvRemoteProtocol.json.decodeFromString(
            TvRemoteCommandRequest.serializer(),
            """{"commandId":"ch1","command":{"type":"select_chapter","skip":"random_jump"}}"""
        )
        assertEquals(
            TvRemoteCommand.SelectChapter(skip = TvRemoteChapterSkipDirection.UNKNOWN),
            futureChapterReq.command
        )
    }

    @Test
    fun pairCommandAndProfileSwitchInvalidationWorkEndToEnd() {
        val userId = "user-1234-abcd"
        val tvDeviceId = "nuvio-tv-abcdef123456"
        val clientId = "nuvio-mobile-9876543210fedcba"
        val receivedCommands = mutableListOf<String>()

        withServer(
            deviceId = tvDeviceId,
            stateProvider = {
                TvRemotePlaybackState(
                    isPlaying = true,
                    screen = TvRemoteScreen.PLAYER,
                    activeTitle = "Sample Movie",
                    subtitleOffsetMs = 150,
                    updatedAtMs = 12345L
                )
            },
            onCommand = { client, req ->
                receivedCommands += "${client.clientName}:${req.command.wireType}"
                TvRemoteCommandResponse(
                    ok = true,
                    commandId = req.commandId,
                    type = req.command.wireType,
                    message = "pong",
                    tvTimestampMs = 99999L
                )
            }
        ) { server, baseUrl ->
            server.updateIdentity(ActiveTvIdentity(userId = userId, profileId = 2, profileName = "Ofek"))

            // 1. GET /remote/info exposes hash, never raw userId
            val infoResp = httpRequest("GET", "$baseUrl/remote/info")
            assertEquals(200, infoResp.first)
            assertFalse(infoResp.second.contains(userId))
            val info = TvRemoteProtocol.json.decodeFromString<TvRemoteDeviceInfo>(infoResp.second)
            assertEquals(tvDeviceId, info.deviceId)
            assertEquals("Living Room TV", info.deviceName)
            assertEquals("0bba3ffff514b0dd", info.accountHash)
            assertEquals(2, info.profileId)

            // 2. Wrong profileId & wrong userId proof rejected with 403
            assertEquals(403, pairRequest(baseUrl, userId, tvDeviceId, clientId, profileId = 1).first)
            assertEquals(403, pairRequest(baseUrl, "other-user", tvDeviceId, clientId, profileId = 2).first)

            // 3. Matching userId + profileId auto-pairs and returns a session token
            val pairResp = pairRequest(baseUrl, userId, tvDeviceId, clientId, profileId = 2)
            assertEquals(200, pairResp.first)
            val pairBody = TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(pairResp.second)
            assertTrue(pairBody.ok)
            val token = requireNotNull(pairBody.sessionToken)

            // 4. Command without token fails with 401
            val cmdBody = TvRemoteProtocol.json.encodeToString(
                TvRemoteCommandRequest(commandId = "cmd-1", command = TvRemoteCommand.Ping)
            )
            assertEquals(401, httpRequest("POST", "$baseUrl/remote/command", body = cmdBody).first)

            // 5. Command with valid token succeeds
            val cmdResp = httpRequest(
                "POST",
                "$baseUrl/remote/command",
                headers = mapOf(TvRemoteProtocol.TOKEN_HEADER to token),
                body = cmdBody
            )
            assertEquals(200, cmdResp.first)
            val cmdResult = TvRemoteProtocol.json.decodeFromString<TvRemoteCommandResponse>(cmdResp.second)
            assertTrue(cmdResult.ok)
            assertEquals("pong", cmdResult.message)
            assertEquals(listOf("Test Phone:ping"), receivedCommands)

            // 6. Authorization: Bearer header is also accepted
            val stateResp = httpRequest(
                "GET",
                "$baseUrl/remote/state",
                headers = mapOf("Authorization" to "Bearer $token")
            )
            assertEquals(200, stateResp.first)
            val stateBody = TvRemoteProtocol.json.decodeFromString<TvRemoteStateResponse>(stateResp.second)
            assertTrue(stateBody.ok)
            assertEquals("Sample Movie", stateBody.state?.activeTitle)

            // 7. Switching TV profile invalidates existing session token immediately
            server.updateIdentity(ActiveTvIdentity(userId = userId, profileId = 3, profileName = "Kids"))
            assertEquals(
                401,
                httpRequest(
                    "GET",
                    "$baseUrl/remote/state",
                    headers = mapOf(TvRemoteProtocol.TOKEN_HEADER to token)
                ).first
            )
        }
    }

    @Test
    fun multipleLinkedClientsOperateIndependentlySupportRePairingUnpairAndProfileMigration() {
        val userId = "user-multi-1"
        val tvDeviceId = "nuvio-tv-living"
        val sessionSnapshots = mutableListOf<Int>()
        val commandLog = mutableListOf<String>()

        withServer(
            deviceId = tvDeviceId,
            onCommand = { client, req ->
                commandLog += "${client.clientId}:${req.command.wireType}"
                TvRemoteCommandResponse(ok = true, commandId = req.commandId, type = req.command.wireType, message = "ok")
            },
            onSessionsChanged = { clients -> sessionSnapshots += clients.size }
        ) { server, baseUrl ->
            server.updateIdentity(ActiveTvIdentity(userId = userId, profileId = 1, profileName = "Main"))

            val tokenA1 = requireNotNull(
                TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(
                    pairRequest(baseUrl, userId, tvDeviceId, "phone-a", 1, clientName = "Pixel").second
                ).sessionToken
            )
            val tokenB = requireNotNull(
                TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(
                    pairRequest(baseUrl, userId, tvDeviceId, "phone-b", 1, clientName = "iPhone").second
                ).sessionToken
            )
            assertNotEquals(tokenA1, tokenB)
            assertEquals(2, server.activeSessions().size)

            // Re-pairing Phone A replaces only Phone A's old token; Phone B stays intact
            val tokenA2 = requireNotNull(
                TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(
                    pairRequest(baseUrl, userId, tvDeviceId, "phone-a", 1, clientName = "Pixel", nonce = "fedcba9876543210").second
                ).sessionToken
            )
            assertEquals(2, server.activeSessions().size)
            assertEquals(401, httpRequest("GET", "$baseUrl/remote/state", mapOf(TvRemoteProtocol.TOKEN_HEADER to tokenA1)).first)
            assertEquals(200, httpRequest("GET", "$baseUrl/remote/state", mapOf(TvRemoteProtocol.TOKEN_HEADER to tokenA2)).first)
            assertEquals(200, httpRequest("GET", "$baseUrl/remote/state", mapOf(TvRemoteProtocol.TOKEN_HEADER to tokenB)).first)

            // Migrating sessions to profile 2 preserves both linked phones across the identity update
            server.migrateSessionsToProfile(userId = userId, profileId = 2)
            server.updateIdentity(ActiveTvIdentity(userId = userId, profileId = 2, profileName = "Kids"))
            assertEquals(2, server.activeSessions().size)
            assertEquals(200, httpRequest("GET", "$baseUrl/remote/state", mapOf(TvRemoteProtocol.TOKEN_HEADER to tokenA2)).first)
            assertEquals(200, httpRequest("GET", "$baseUrl/remote/state", mapOf(TvRemoteProtocol.TOKEN_HEADER to tokenB)).first)

            // Unpairing Phone A leaves Phone B connected and able to dispatch commands
            assertEquals(
                200,
                httpRequest("POST", "$baseUrl/remote/unpair", mapOf(TvRemoteProtocol.TOKEN_HEADER to tokenA2), body = "{}").first
            )
            assertEquals(1, server.activeSessions().size)
            assertEquals(401, httpRequest("GET", "$baseUrl/remote/state", mapOf(TvRemoteProtocol.TOKEN_HEADER to tokenA2)).first)
            val pingBody = TvRemoteProtocol.json.encodeToString(
                TvRemoteCommandRequest(commandId = "c-b", command = TvRemoteCommand.Ping)
            )
            assertEquals(
                200,
                httpRequest("POST", "$baseUrl/remote/command", mapOf(TvRemoteProtocol.TOKEN_HEADER to tokenB), body = pingBody).first
            )
            assertEquals(listOf("phone-b:ping"), commandLog)

            // Switching to a different account clears remaining sessions immediately
            server.updateIdentity(ActiveTvIdentity(userId = "user-other-2", profileId = 2, profileName = "Other"))
            assertEquals(0, server.activeSessions().size)
            assertEquals(401, httpRequest("GET", "$baseUrl/remote/state", mapOf(TvRemoteProtocol.TOKEN_HEADER to tokenB)).first)
            assertTrue(sessionSnapshots.isNotEmpty())
        }
    }

    @Test
    fun failureFlowsReturnExpectedErrorCodesAndSurviveCommandExceptions() {
        val userId = "user-err-1"
        val tvDeviceId = "nuvio-tv-err"

        withServer(
            deviceId = tvDeviceId,
            onCommand = { _, req ->
                if (req.command is TvRemoteCommand.Toast && req.command.message == "boom") {
                    error("simulated_crash")
                }
                TvRemoteCommandResponse(ok = true, commandId = req.commandId, type = req.command.wireType)
            }
        ) { server, baseUrl ->
            // Unsigned-in TV returns 503 on info and pair
            assertEquals(503, httpRequest("GET", "$baseUrl/remote/info").first)
            assertEquals(503, pairRequest(baseUrl, userId, tvDeviceId, "phone-1", 1).first)

            // Unknown route returns 404
            assertEquals(404, httpRequest("GET", "$baseUrl/remote/does-not-exist").first)

            server.updateIdentity(ActiveTvIdentity(userId = userId, profileId = 1, profileName = "Main"))

            // Malformed JSON -> 400 invalid_request
            val malformedResp = httpRequest("POST", "$baseUrl/remote/pair", body = "{not-json")
            assertEquals(400, malformedResp.first)
            assertEquals("invalid_request", TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(malformedResp.second).error)

            // Unsupported protocol version -> 400 unsupported_protocol
            val badVersionBody = TvRemoteProtocol.json.encodeToString(
                TvRemotePairRequest(
                    protocolVersion = 99,
                    clientId = "phone-1",
                    profileId = 1,
                    nonce = "0011",
                    proof = "abcd"
                )
            )
            val badVersionResp = httpRequest("POST", "$baseUrl/remote/pair", body = badVersionBody)
            assertEquals(400, badVersionResp.first)
            assertEquals(
                TvRemoteProtocol.ERROR_UNSUPPORTED_PROTOCOL,
                TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(badVersionResp.second).error
            )

            // Blank required fields -> 400 missing_fields
            val missingFieldsBody = TvRemoteProtocol.json.encodeToString(
                TvRemotePairRequest(clientId = " ", profileId = 1, nonce = "", proof = "")
            )
            val missingResp = httpRequest("POST", "$baseUrl/remote/pair", body = missingFieldsBody)
            assertEquals(400, missingResp.first)
            assertEquals("missing_fields", TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(missingResp.second).error)

            // Pair validly to test command failure paths
            val token = requireNotNull(
                TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(
                    pairRequest(baseUrl, userId, tvDeviceId, "phone-1", 1).second
                ).sessionToken
            )

            // Malformed command body -> 400
            assertEquals(
                400,
                httpRequest("POST", "$baseUrl/remote/command", mapOf(TvRemoteProtocol.TOKEN_HEADER to token), body = "{").first
            )

            // Blank command discriminator -> 400 missing_command_type
            val blankCmdResp = httpRequest(
                "POST",
                "$baseUrl/remote/command",
                mapOf(TvRemoteProtocol.TOKEN_HEADER to token),
                body = """{"commandId":"c1","command":{"type":"   "}}"""
            )
            assertEquals(400, blankCmdResp.first)
            assertEquals(
                TvRemoteProtocol.ERROR_MISSING_COMMAND_TYPE,
                TvRemoteProtocol.json.decodeFromString<TvRemoteCommandResponse>(blankCmdResp.second).error
            )

            // Exception inside command callback is caught and returned as ok=false
            val boomResp = httpRequest(
                "POST",
                "$baseUrl/remote/command",
                mapOf(TvRemoteProtocol.TOKEN_HEADER to token),
                body = TvRemoteProtocol.json.encodeToString(
                    TvRemoteCommandRequest(commandId = "c2", command = TvRemoteCommand.Toast("boom"))
                )
            )
            assertEquals(200, boomResp.first)
            val boomBody = TvRemoteProtocol.json.decodeFromString<TvRemoteCommandResponse>(boomResp.second)
            assertFalse(boomBody.ok)
            assertEquals("simulated_crash", boomBody.error)

            // Sign-out clears sessions immediately
            server.updateIdentity(null)
            assertEquals(0, server.activeSessions().size)
            assertEquals(401, httpRequest("GET", "$baseUrl/remote/state", mapOf(TvRemoteProtocol.TOKEN_HEADER to token)).first)
        }
    }

    @Test
    fun versionMismatchReturnsUnsupportedCommandForUnknownDiscriminatorsAndPreservesSession() {
        val userId = "user-ver-1"
        val tvDeviceId = "nuvio-tv-v1"
        val receivedCommands = mutableListOf<String>()

        withServer(
            deviceId = tvDeviceId,
            onCommand = { _, req ->
                receivedCommands += req.command.wireType
                TvRemoteCommandResponse(ok = true, commandId = req.commandId, type = req.command.wireType, message = "pong")
            }
        ) { server, baseUrl ->
            server.updateIdentity(ActiveTvIdentity(userId = userId, profileId = 1, profileName = "Main"))

            // 1. Newer mobile app (v1 protocol with extra future JSON fields in /remote/pair) pairs cleanly
            val nonce = "aabbccdd00112233"
            val proof = TvRemoteProtocol.pairingProof(userId, 1, tvDeviceId, "newer-phone", nonce)
            val newerPairJson = """
                {
                  "protocolVersion": 1,
                  "clientId": "newer-phone",
                  "clientName": "Future Phone",
                  "platform": "ios",
                  "profileId": 1,
                  "nonce": "$nonce",
                  "proof": "$proof",
                  "clientAppVersion": "9.4.0",
                  "supportedCapabilities": ["hdr10plus", "v2_gestures"]
                }
            """.trimIndent()
            val pairResp = httpRequest("POST", "$baseUrl/remote/pair", body = newerPairJson)
            assertEquals(200, pairResp.first)
            val token = requireNotNull(
                TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(pairResp.second).sessionToken
            )

            // 2. Incompatible protocol v2 pair attempt from another client returns 400 unsupported_protocol
            //    and does NOT disrupt the existing v1 paired client
            val v2PairJson = """
                {
                  "protocolVersion": 2,
                  "clientId": "v2-phone",
                  "profileId": 1,
                  "nonce": "$nonce",
                  "proof": "$proof"
                }
            """.trimIndent()
            val v2Resp = httpRequest("POST", "$baseUrl/remote/pair", body = v2PairJson)
            assertEquals(400, v2Resp.first)
            assertEquals(
                TvRemoteProtocol.ERROR_UNSUPPORTED_PROTOCOL,
                TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(v2Resp.second).error
            )
            assertEquals(1, server.activeSessions().size)

            // 3. Newer mobile sending an unknown future discriminator gets UNSUPPORTED_COMMAND
            //    directly from TvRemoteHttpServer WITHOUT invoking onCommand or invalidating the session
            val futureCmdJson = """
                {
                  "commandId": "cmd-future-1",
                  "command": {
                    "type": "set_future_hdr_mode",
                    "mode": "dolby_vision_iq"
                  },
                  "clientTimestampMs": 999999999
                }
            """.trimIndent()
            val futureResp = httpRequest(
                "POST",
                "$baseUrl/remote/command",
                headers = mapOf(TvRemoteProtocol.TOKEN_HEADER to token),
                body = futureCmdJson
            )
            assertEquals(200, futureResp.first)
            val futureParsed = TvRemoteProtocol.json.decodeFromString<TvRemoteCommandResponse>(futureResp.second)
            assertFalse(futureParsed.ok)
            assertEquals("set_future_hdr_mode", futureParsed.type)
            assertEquals(TvRemoteProtocol.ERROR_UNSUPPORTED_COMMAND, futureParsed.error)

            // 4. Subsequent supported command (with extra future keys on a data object command) succeeds
            val pingJson = """
                {
                  "commandId": "cmd-ping-2",
                  "command": {
                    "type": "ping",
                    "extraFutureFlag": true
                  }
                }
            """.trimIndent()
            val pingResp = httpRequest(
                "POST",
                "$baseUrl/remote/command",
                headers = mapOf(TvRemoteProtocol.TOKEN_HEADER to token),
                body = pingJson
            )
            assertEquals(200, pingResp.first)
            assertTrue(TvRemoteProtocol.json.decodeFromString<TvRemoteCommandResponse>(pingResp.second).ok)
            assertEquals(listOf("ping"), receivedCommands)
        }
    }

    @Test
    fun openLanPairingSupportsGuestTvAndCrossAccountWhileEnforcingDisableToggleAndLegacyCompat() {
        val tvDeviceId = "nuvio-tv-guest-lan"
        val pairedEvents = mutableListOf<PairedRemoteClient>()
        val commandClients = mutableListOf<Pair<String, TvRemoteAuthMode>>()

        withServer(
            deviceId = tvDeviceId,
            onCommand = { client, req ->
                commandClients += client.clientId to client.authMode
                TvRemoteCommandResponse(ok = true, commandId = req.commandId, type = req.command.wireType, message = "ok")
            },
            onClientPaired = { pairedEvents += it }
        ) { server, baseUrl ->
            // 1. Guest (signed-out) TV with open LAN pairing enabled
            server.updateIdentity(ActiveTvIdentity(userId = null, profileId = 1, profileName = "", lanPairingAllowed = true))

            val (infoCode, infoBody) = httpRequest("GET", "$baseUrl/remote/info")
            assertEquals(200, infoCode)
            val guestInfo = TvRemoteProtocol.json.decodeFromString<TvRemoteDeviceInfo>(infoBody)
            assertFalse(guestInfo.isSignedIn)
            assertTrue(guestInfo.lanPairingAllowed)
            assertEquals("", guestInfo.accountHash)

            // Account-mode pairing against a signed-out TV is rejected with 403 tv_not_signed_in
            val (acctCode, acctBody) = pairRequest(baseUrl, "user-1", tvDeviceId, "phone-acct", 1)
            assertEquals(403, acctCode)
            assertTrue(acctBody.contains("tv_not_signed_in"))

            // LAN-mode pairing succeeds without nonce/proof and fires onClientPaired
            val lanPairReq = TvRemotePairRequest(
                clientId = "phone-guest-1",
                clientName = "Guest Phone",
                platform = "android",
                authMode = TvRemoteAuthMode.LAN
            )
            val (lanCode, lanBody) = httpRequest(
                "POST",
                "$baseUrl/remote/pair",
                body = TvRemoteProtocol.json.encodeToString(lanPairReq)
            )
            assertEquals(200, lanCode)
            val lanResp = TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(lanBody)
            assertTrue(lanResp.ok)
            assertEquals(TvRemoteAuthMode.LAN, lanResp.authMode)
            assertFalse(lanResp.tv?.isSignedIn ?: true)
            assertEquals(1, pairedEvents.size)
            assertEquals(TvRemoteAuthMode.LAN, pairedEvents.single().authMode)

            val guestToken = requireNotNull(lanResp.sessionToken)
            val pingBody = TvRemoteProtocol.json.encodeToString(
                TvRemoteCommandRequest(commandId = "cmd-lan-1", command = TvRemoteCommand.Ping)
            )
            assertEquals(
                200,
                httpRequest("POST", "$baseUrl/remote/command", mapOf(TvRemoteProtocol.TOKEN_HEADER to guestToken), body = pingBody).first
            )
            assertEquals(listOf("phone-guest-1" to TvRemoteAuthMode.LAN), commandClients)

            // 2. Signed-in TV supports BOTH legacy account-mode clients (omitting authMode) and LAN clients
            val userId = "user-owner-1"
            server.updateIdentity(ActiveTvIdentity(userId = userId, profileId = 1, profileName = "Owner", lanPairingAllowed = true))
            // Previous guest session from signed-out identity was invalidated on sign-in
            assertEquals(401, httpRequest("GET", "$baseUrl/remote/state", mapOf(TvRemoteProtocol.TOKEN_HEADER to guestToken)).first)

            val ownerToken = requireNotNull(
                TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(
                    pairRequest(baseUrl, userId, tvDeviceId, "phone-owner", 1).second
                ).sessionToken
            )
            val crossAccountLanToken = requireNotNull(
                TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(
                    httpRequest(
                        "POST",
                        "$baseUrl/remote/pair",
                        body = TvRemoteProtocol.json.encodeToString(lanPairReq.copy(clientId = "phone-friend"))
                    ).second
                ).sessionToken
            )
            assertEquals(2, server.activeSessions().size)

            // 3. Disabling LAN pairing invalidates only LAN sessions while preserving owner's ACCOUNT session
            server.updateIdentity(ActiveTvIdentity(userId = userId, profileId = 1, profileName = "Owner", lanPairingAllowed = false))
            assertEquals(200, httpRequest("GET", "$baseUrl/remote/state", mapOf(TvRemoteProtocol.TOKEN_HEADER to ownerToken)).first)
            assertEquals(401, httpRequest("GET", "$baseUrl/remote/state", mapOf(TvRemoteProtocol.TOKEN_HEADER to crossAccountLanToken)).first)

            val (disabledCode, disabledBody) = httpRequest(
                "POST",
                "$baseUrl/remote/pair",
                body = TvRemoteProtocol.json.encodeToString(lanPairReq.copy(clientId = "phone-new-guest"))
            )
            assertEquals(403, disabledCode)
            assertTrue(disabledBody.contains(TvRemoteProtocol.ERROR_LAN_PAIRING_DISABLED))
        }
    }

    @Test
    fun pairedSessionTableIsBoundedUnderRepeatedOpenLanPairing() {
        withServer(deviceId = "nuvio-tv-session-cap") { server, baseUrl ->
            server.updateIdentity(ActiveTvIdentity(userId = null, profileId = 1, profileName = "", lanPairingAllowed = true))
            val total = TvRemoteHttpServer.MAX_PAIRED_SESSIONS + 4
            var lastToken: String? = null
            repeat(total) { i ->
                val (code, body) = httpRequest(
                    "POST",
                    "$baseUrl/remote/pair",
                    body = TvRemoteProtocol.json.encodeToString(
                        TvRemotePairRequest(
                            clientId = "flood-$i",
                            clientName = "Flood $i",
                            platform = "android",
                            authMode = TvRemoteAuthMode.LAN
                        )
                    )
                )
                assertEquals(200, code)
                lastToken = TvRemoteProtocol.json.decodeFromString<TvRemotePairResponse>(body).sessionToken
            }
            assertEquals(TvRemoteHttpServer.MAX_PAIRED_SESSIONS, server.activeSessions().size)
            assertTrue(server.activeSessions().any { it.sessionToken == lastToken })
        }
    }

    private fun withServer(
        deviceId: String,
        stateProvider: () -> TvRemotePlaybackState = { TvRemotePlaybackState() },
        onCommand: (PairedRemoteClient, TvRemoteCommandRequest) -> TvRemoteCommandResponse = { _, req ->
            TvRemoteCommandResponse(ok = true, commandId = req.commandId, type = req.command.wireType)
        },
        onSessionsChanged: (List<PairedRemoteClient>) -> Unit = {},
        onClientPaired: (PairedRemoteClient) -> Unit = {},
        block: (TvRemoteHttpServer, String) -> Unit
    ) {
        val server = TvRemoteHttpServer(
            deviceId = deviceId,
            deviceNameProvider = { "Living Room TV" },
            appVersion = "1.0.0-test",
            stateProvider = stateProvider,
            onCommand = onCommand,
            onSessionsChanged = onSessionsChanged,
            onClientPaired = onClientPaired,
            port = 0
        )
        server.start(5_000, false)
        try {
            block(server, "http://127.0.0.1:${server.listeningPort}")
        } finally {
            server.stop()
        }
    }

    private fun pairRequest(
        baseUrl: String,
        userId: String,
        tvDeviceId: String,
        clientId: String,
        profileId: Int,
        clientName: String = "Test Phone",
        nonce: String = "0011223344556677"
    ): Pair<Int, String> {
        val req = TvRemotePairRequest(
            clientId = clientId,
            clientName = clientName,
            platform = "android",
            profileId = profileId,
            nonce = nonce,
            proof = TvRemoteProtocol.pairingProof(userId, profileId, tvDeviceId, clientId, nonce)
        )
        return httpRequest(
            "POST",
            "$baseUrl/remote/pair",
            body = TvRemoteProtocol.json.encodeToString(req)
        )
    }

    private fun httpRequest(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null
    ): Pair<Int, String> {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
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
        val code = connection.responseCode
        val stream = if (code in 200..399) connection.inputStream else connection.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        connection.disconnect()
        return code to text
    }
}
