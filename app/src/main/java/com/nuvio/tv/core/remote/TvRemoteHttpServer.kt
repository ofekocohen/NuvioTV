package com.nuvio.tv.core.remote

import fi.iki.elonen.NanoHTTPD
import kotlinx.serialization.encodeToString
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class NanoHttpdTvRemoteServerFactory @Inject constructor() : TvRemoteServerFactory {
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
    ): TvRemoteServer? = TvRemoteHttpServer.startOnAvailablePort(
        deviceId = deviceId,
        deviceNameProvider = deviceNameProvider,
        appVersion = appVersion,
        stateProvider = stateProvider,
        onCommand = onCommand,
        onSessionsChanged = onSessionsChanged,
        onClientPaired = onClientPaired,
        preferredPort = preferredPort,
        maxPreferredAttempts = maxPreferredAttempts
    )
}

internal class TvRemoteHttpServer(
    private val deviceId: String,
    private val deviceNameProvider: () -> String,
    private val appVersion: String,
    private val stateProvider: () -> TvRemotePlaybackState,
    private val onCommand: (PairedRemoteClient, TvRemoteCommandRequest) -> TvRemoteCommandResponse,
    private val onSessionsChanged: (List<PairedRemoteClient>) -> Unit = {},
    private val onClientPaired: (PairedRemoteClient) -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    port: Int = TvRemoteProtocol.DEFAULT_PREFERRED_PORT
) : NanoHTTPD(port), TvRemoteServer {

    override val boundPort: Int
        get() = listeningPort

    override val isRunning: Boolean
        get() = isAlive

    private val activeIdentityRef = AtomicReference<ActiveTvIdentity?>(null)
    private val sessionsByToken = ConcurrentHashMap<String, PairedRemoteClient>()

    override fun migrateSessionsToProfile(userId: String?, profileId: Int) {
        var changed = false
        sessionsByToken.replaceAll { _, client ->
            if (client.authMode == TvRemoteAuthMode.ACCOUNT &&
                client.userId == userId &&
                client.profileId != profileId
            ) {
                changed = true
                client.copy(profileId = profileId)
            } else {
                client
            }
        }
        if (changed) {
            notifySessionsChanged()
        }
    }

    override fun updateIdentity(identity: ActiveTvIdentity?) {
        val previous = activeIdentityRef.getAndSet(identity)
        if (identity == null) {
            clearSessions()
            return
        }
        if (previous != null && previous.userId != identity.userId) {
            clearSessions()
            return
        }
        val removedAny = sessionsByToken.entries.removeIf { (_, client) ->
            client.userId != identity.userId ||
                client.profileId != identity.profileId ||
                (client.authMode == TvRemoteAuthMode.LAN && !identity.lanPairingAllowed)
        }
        if (removedAny) {
            notifySessionsChanged()
        }
    }

    override fun clearSessions() {
        if (sessionsByToken.isNotEmpty()) {
            sessionsByToken.clear()
            notifySessionsChanged()
        }
    }

    override fun activeSessions(): List<PairedRemoteClient> = sessionsByToken.values.toList()

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri?.trimEnd('/').orEmpty()
        return when {
            session.method == Method.GET && uri == "/remote/info" -> handleInfo()
            session.method == Method.POST && uri == "/remote/pair" -> handlePair(session)
            session.method == Method.GET && uri == "/remote/state" -> handleState(session)
            session.method == Method.POST && uri == "/remote/command" -> handleCommand(session)
            session.method == Method.POST && uri == "/remote/unpair" -> handleUnpair(session)
            else -> jsonResponse(
                Response.Status.NOT_FOUND,
                TvRemoteProtocol.json.encodeToString(
                    TvRemoteCommandResponse(ok = false, error = "not_found")
                )
            )
        }
    }

    private fun handleInfo(): Response {
        val identity = activeIdentityRef.get()
            ?: return jsonResponse(
                Response.Status.SERVICE_UNAVAILABLE,
                TvRemoteProtocol.json.encodeToString(
                    TvRemoteStateResponse(ok = false, error = "tv_not_signed_in")
                )
            )
        return jsonResponse(
            Response.Status.OK,
            TvRemoteProtocol.json.encodeToString(buildDeviceInfo(identity))
        )
    }

    private fun handlePair(session: IHTTPSession): Response {
        val identity = activeIdentityRef.get()
            ?: return jsonResponse(
                Response.Status.SERVICE_UNAVAILABLE,
                TvRemoteProtocol.json.encodeToString(
                    TvRemotePairResponse(ok = false, error = "tv_not_signed_in")
                )
            )

        val request = readJsonBody<TvRemotePairRequest>(session)
            ?: return jsonResponse(
                Response.Status.BAD_REQUEST,
                TvRemoteProtocol.json.encodeToString(
                    TvRemotePairResponse(ok = false, error = "invalid_request")
                )
            )

        if (request.protocolVersion != TvRemoteProtocol.PROTOCOL_VERSION) {
            return jsonResponse(
                Response.Status.BAD_REQUEST,
                TvRemoteProtocol.json.encodeToString(
                    TvRemotePairResponse(ok = false, error = TvRemoteProtocol.ERROR_UNSUPPORTED_PROTOCOL)
                )
            )
        }

        if (request.clientId.isBlank()) {
            return jsonResponse(
                Response.Status.BAD_REQUEST,
                TvRemoteProtocol.json.encodeToString(
                    TvRemotePairResponse(ok = false, error = "missing_fields")
                )
            )
        }

        val resolvedAuthMode = when (request.authMode) {
            TvRemoteAuthMode.ACCOUNT -> {
                if (request.nonce.isBlank() || request.proof.isBlank()) {
                    return jsonResponse(
                        Response.Status.BAD_REQUEST,
                        TvRemoteProtocol.json.encodeToString(
                            TvRemotePairResponse(ok = false, error = "missing_fields")
                        )
                    )
                }
                val signedInUserId = identity.userId?.takeIf { it.isNotBlank() }
                    ?: return jsonResponse(
                        Response.Status.FORBIDDEN,
                        TvRemoteProtocol.json.encodeToString(
                            TvRemotePairResponse(ok = false, error = "tv_not_signed_in")
                        )
                    )
                if (request.profileId != identity.profileId) {
                    return jsonResponse(
                        Response.Status.FORBIDDEN,
                        TvRemoteProtocol.json.encodeToString(
                            TvRemotePairResponse(ok = false, error = "profile_mismatch")
                        )
                    )
                }
                val expectedProof = TvRemoteProtocol.pairingProof(
                    userId = signedInUserId,
                    profileId = identity.profileId,
                    tvDeviceId = deviceId,
                    clientId = request.clientId,
                    nonce = request.nonce
                )
                if (!TvRemoteProtocol.constantTimeEquals(expectedProof, request.proof.trim().lowercase())) {
                    return jsonResponse(
                        Response.Status.FORBIDDEN,
                        TvRemoteProtocol.json.encodeToString(
                            TvRemotePairResponse(ok = false, error = "identity_mismatch")
                        )
                    )
                }
                TvRemoteAuthMode.ACCOUNT
            }

            TvRemoteAuthMode.LAN -> {
                if (!identity.lanPairingAllowed) {
                    return jsonResponse(
                        Response.Status.FORBIDDEN,
                        TvRemoteProtocol.json.encodeToString(
                            TvRemotePairResponse(ok = false, error = TvRemoteProtocol.ERROR_LAN_PAIRING_DISABLED)
                        )
                    )
                }
                TvRemoteAuthMode.LAN
            }

            TvRemoteAuthMode.UNKNOWN -> {
                return jsonResponse(
                    Response.Status.BAD_REQUEST,
                    TvRemoteProtocol.json.encodeToString(
                        TvRemotePairResponse(ok = false, error = "unsupported_auth_mode")
                    )
                )
            }
        }

        val now = clockMs()
        val token = UUID.randomUUID().toString()
        val client = PairedRemoteClient(
            clientId = request.clientId.trim(),
            clientName = request.clientName.trim().ifBlank { "Nuvio Mobile" }.take(64),
            platform = request.platform.trim().ifBlank { "unknown" }.take(32),
            sessionToken = token,
            userId = identity.userId,
            profileId = identity.profileId,
            authMode = resolvedAuthMode,
            pairedAtMs = now,
            lastSeenAtMs = now
        )

        // Replace any previous session belonging to the same mobile installation.
        sessionsByToken.entries.removeIf { it.value.clientId == client.clientId }
        // Bound the session table: with open LAN pairing any peer can pair repeatedly under fresh
        // client ids, so evict the least recently seen sessions instead of growing without limit.
        while (sessionsByToken.size >= MAX_PAIRED_SESSIONS) {
            val stalest = sessionsByToken.entries.minByOrNull { it.value.lastSeenAtMs } ?: break
            sessionsByToken.remove(stalest.key)
        }
        sessionsByToken[token] = client
        notifySessionsChanged()
        onClientPaired(client)

        return jsonResponse(
            Response.Status.OK,
            TvRemoteProtocol.json.encodeToString(
                TvRemotePairResponse(
                    ok = true,
                    sessionToken = token,
                    authMode = resolvedAuthMode,
                    tv = buildDeviceInfo(identity),
                    state = stateProvider()
                )
            )
        )
    }

    private fun handleState(session: IHTTPSession): Response {
        val (identity, _) = authenticateSession(session)
            ?: return jsonResponse(
                Response.Status.UNAUTHORIZED,
                TvRemoteProtocol.json.encodeToString(
                    TvRemoteStateResponse(ok = false, error = "unauthorized")
                )
            )

        return jsonResponse(
            Response.Status.OK,
            TvRemoteProtocol.json.encodeToString(
                TvRemoteStateResponse(
                    ok = true,
                    tv = buildDeviceInfo(identity),
                    state = stateProvider()
                )
            )
        )
    }

    private fun handleCommand(session: IHTTPSession): Response {
        val (_, client) = authenticateSession(session)
            ?: return jsonResponse(
                Response.Status.UNAUTHORIZED,
                TvRemoteProtocol.json.encodeToString(
                    TvRemoteCommandResponse(ok = false, error = "unauthorized")
                )
            )

        val request = readJsonBody<TvRemoteCommandRequest>(session)
            ?: return jsonResponse(
                Response.Status.BAD_REQUEST,
                TvRemoteProtocol.json.encodeToString(
                    TvRemoteCommandResponse(ok = false, error = "invalid_request")
                )
            )

        val command = request.command
        if (command is TvRemoteCommand.Unknown) {
            if (command.rawType.isBlank()) {
                return jsonResponse(
                    Response.Status.BAD_REQUEST,
                    TvRemoteProtocol.json.encodeToString(
                        TvRemoteCommandResponse(
                            ok = false,
                            commandId = request.commandId,
                            error = TvRemoteProtocol.ERROR_MISSING_COMMAND_TYPE
                        )
                    )
                )
            }
            return jsonResponse(
                Response.Status.OK,
                TvRemoteProtocol.json.encodeToString(
                    TvRemoteCommandResponse(
                        ok = false,
                        commandId = request.commandId,
                        type = command.rawType,
                        error = TvRemoteProtocol.ERROR_UNSUPPORTED_COMMAND,
                        tvTimestampMs = clockMs(),
                        state = stateProvider()
                    )
                )
            )
        }

        val response = runCatching {
            onCommand(client, request)
        }.getOrElse { error ->
            TvRemoteCommandResponse(
                ok = false,
                commandId = request.commandId,
                type = command.wireType,
                error = error.message ?: "command_failed",
                tvTimestampMs = clockMs(),
                state = stateProvider()
            )
        }

        return jsonResponse(
            Response.Status.OK,
            TvRemoteProtocol.json.encodeToString(response)
        )
    }

    private fun handleUnpair(session: IHTTPSession): Response {
        val token = extractToken(session)
        if (token != null && sessionsByToken.remove(token) != null) {
            notifySessionsChanged()
        }
        return jsonResponse(
            Response.Status.OK,
            TvRemoteProtocol.json.encodeToString(TvRemoteUnpairResponse(ok = true))
        )
    }

    private fun authenticateSession(session: IHTTPSession): Pair<ActiveTvIdentity, PairedRemoteClient>? {
        val identity = activeIdentityRef.get() ?: return null
        val token = extractToken(session) ?: return null
        val existing = sessionsByToken[token] ?: return null
        if (existing.userId != identity.userId ||
            existing.profileId != identity.profileId ||
            (existing.authMode == TvRemoteAuthMode.LAN && !identity.lanPairingAllowed)
        ) {
            sessionsByToken.remove(token)
            notifySessionsChanged()
            return null
        }
        val updated = existing.copy(lastSeenAtMs = clockMs())
        sessionsByToken[token] = updated
        return identity to updated
    }

    private fun extractToken(session: IHTTPSession): String? {
        val direct = session.headers[TvRemoteProtocol.TOKEN_HEADER_LOWER]?.trim()
        if (!direct.isNullOrBlank()) return direct
        val auth = session.headers["authorization"]?.trim() ?: return null
        if (auth.startsWith("Bearer ", ignoreCase = true)) {
            return auth.substring(7).trim().takeIf { it.isNotBlank() }
        }
        return null
    }

    private inline fun <reified T> readJsonBody(session: IHTTPSession): T? {
        val bodyMap = HashMap<String, String>()
        return runCatching {
            session.parseBody(bodyMap)
            val raw = bodyMap["postData"]?.trim().orEmpty()
            if (raw.isEmpty()) return null
            TvRemoteProtocol.json.decodeFromString<T>(raw)
        }.getOrNull()
    }

    private fun buildDeviceInfo(identity: ActiveTvIdentity): TvRemoteDeviceInfo =
        TvRemoteDeviceInfo(
            protocolVersion = TvRemoteProtocol.PROTOCOL_VERSION,
            deviceId = deviceId,
            deviceName = deviceNameProvider(),
            appVersion = appVersion,
            accountHash = identity.accountHash,
            profileId = identity.profileId,
            profileName = identity.profileName,
            isSignedIn = identity.isSignedIn,
            lanPairingAllowed = identity.lanPairingAllowed
        )

    private fun jsonResponse(status: Response.IStatus, body: String): Response =
        newFixedLengthResponse(status, JSON_MIME, body).apply {
            setKeepAlive(false)
            addHeader("Connection", "close")
        }

    private fun notifySessionsChanged() {
        onSessionsChanged(sessionsByToken.values.toList())
    }

    companion object {
        private const val JSON_MIME = "application/json; charset=utf-8"
        internal const val MAX_PAIRED_SESSIONS = 16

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
        ): TvRemoteHttpServer? {
            val candidatePorts = (preferredPort until preferredPort + maxPreferredAttempts).toList() + 0
            for (port in candidatePorts) {
                val server = TvRemoteHttpServer(
                    deviceId = deviceId,
                    deviceNameProvider = deviceNameProvider,
                    appVersion = appVersion,
                    stateProvider = stateProvider,
                    onCommand = onCommand,
                    onSessionsChanged = onSessionsChanged,
                    onClientPaired = onClientPaired,
                    port = port
                )
                try {
                    server.start(SOCKET_READ_TIMEOUT, false)
                    if (server.listeningPort > 0) {
                        return server
                    }
                    server.stop()
                } catch (_: IOException) {
                    runCatching { server.stop() }
                }
            }
            return null
        }
    }
}
