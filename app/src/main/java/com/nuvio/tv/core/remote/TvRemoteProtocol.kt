package com.nuvio.tv.core.remote

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.modules.SerializersModule
import java.security.MessageDigest

object TvRemoteProtocol {
    const val PROTOCOL_VERSION = 1
    const val MDNS_SERVICE_TYPE = "_nuvio-remote._tcp."
    const val MDNS_SERVICE_NAME_PREFIX = "NuvioTV-"
    const val DEFAULT_PREFERRED_PORT = 41820
    const val TOKEN_HEADER = "X-Nuvio-Remote-Token"
    const val TOKEN_HEADER_LOWER = "x-nuvio-remote-token"

    const val TXT_VERSION = "v"
    const val TXT_DEVICE_ID = "id"
    const val TXT_DEVICE_NAME = "name"
    const val TXT_USER_HASH = "uh"
    const val TXT_PROFILE_ID = "p"
    const val TXT_PROFILE_NAME = "pn"
    const val TXT_APP_VERSION = "ver"
    const val TXT_LAN_PAIRING = "lan"

    const val SUBTITLE_OFFSET_MIN_MS = -180_000
    const val SUBTITLE_OFFSET_MAX_MS = 180_000
    const val AUDIO_DELAY_MIN_MS = -5_000
    const val AUDIO_DELAY_MAX_MS = 5_000
    const val AUDIO_AMP_MIN_DB = 0
    const val AUDIO_AMP_MAX_DB = 15
    const val PLAYBACK_SPEED_MIN = 0.25f
    const val PLAYBACK_SPEED_MAX = 2.0f
    const val TOAST_MESSAGE_MAX_LENGTH = 120

    const val ERROR_UNSUPPORTED_COMMAND = "UNSUPPORTED_COMMAND"
    const val ERROR_UNSUPPORTED_PROTOCOL = "unsupported_protocol"
    const val ERROR_MISSING_COMMAND_TYPE = "missing_command_type"
    const val ERROR_NO_ACTIVE_PLAYER = "no_active_player"
    const val ERROR_PROFILE_SWITCH_REQUIRES_ACCOUNT = "profile_switch_requires_account"
    const val ERROR_PROFILE_LOCKED = "profile_locked"
    const val ERROR_LAN_PAIRING_DISABLED = "lan_pairing_disabled"

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        classDiscriminator = "type"
        serializersModule = SerializersModule {
            polymorphicDefaultDeserializer(TvRemoteCommand::class) { className ->
                UnknownTvRemoteCommandDeserializer(className.orEmpty())
            }
        }
    }

    /**
     * Short privacy-preserving fingerprint of the signed-in account ID for mDNS TXT discovery.
     * Raw user IDs are never broadcast over the local network.
     */
    fun accountHash(userId: String): String =
        sha256Hex("nuvio-remote:v1:user:${userId.trim()}").take(16)

    /**
     * Deterministic pairing proof demonstrating both TV and Mobile hold the same signed-in
     * [userId] and active [profileId] without transmitting raw user IDs over LAN HTTP.
     */
    fun pairingProof(
        userId: String,
        profileId: Int,
        tvDeviceId: String,
        clientId: String,
        nonce: String
    ): String = sha256Hex(
        "nuvio-remote:v1:pair:${userId.trim()}:$profileId:${tvDeviceId.trim()}:${clientId.trim()}:${nonce.trim()}"
    )

    fun constantTimeEquals(a: String, b: String): Boolean {
        val left = a.toByteArray(Charsets.UTF_8)
        val right = b.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(left, right)
    }

    fun sanitizeTxtValue(value: String, maxBytes: Int): String {
        val cleaned = value.trim()
            .replace("\r", " ")
            .replace("\n", " ")
        if (cleaned.isEmpty()) return ""
        var end = cleaned.length
        while (end > 0 && cleaned.substring(0, end).toByteArray(Charsets.UTF_8).size > maxBytes) {
            end--
        }
        return cleaned.substring(0, end)
    }

    fun buildServiceName(deviceId: String): String {
        val suffix = deviceId.trim()
            .filter { it.isLetterOrDigit() }
            .takeLast(6)
            .ifEmpty { "device" }
        return "$MDNS_SERVICE_NAME_PREFIX$suffix"
    }

    fun baseUrl(host: String, port: Int): String {
        val trimmed = host.trim().removeSurrounding("[", "]")
        val formattedHost = if (':' in trimmed) "[$trimmed]" else trimmed
        return "http://$formattedHost:$port"
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (byte in digest) {
                val unsigned = byte.toInt() and 0xFF
                append("0123456789abcdef"[unsigned ushr 4])
                append("0123456789abcdef"[unsigned and 0x0F])
            }
        }
    }
}

open class FallbackEnumSerializer<T : Enum<T>>(
    serialName: String,
    private val wireValueOf: (T) -> String,
    private val fromWireValue: (String) -> T
) : KSerializer<T> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor(serialName, PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: T) {
        encoder.encodeString(wireValueOf(value))
    }

    override fun deserialize(decoder: Decoder): T =
        fromWireValue(decoder.decodeString())
}

@Serializable(with = TvRemoteScreenSerializer::class)
enum class TvRemoteScreen(val wireValue: String) {
    @SerialName("home")
    HOME("home"),

    @SerialName("detail")
    DETAIL("detail"),

    @SerialName("stream")
    STREAM("stream"),

    @SerialName("player")
    PLAYER("player"),

    @SerialName("profile_selection")
    PROFILE_SELECTION("profile_selection"),

    @SerialName("unknown")
    UNKNOWN("unknown");

    companion object {
        fun fromWireValue(value: String): TvRemoteScreen {
            val normalized = value.trim().lowercase()
            return entries.firstOrNull { it.wireValue == normalized } ?: UNKNOWN
        }
    }
}

object TvRemoteScreenSerializer : FallbackEnumSerializer<TvRemoteScreen>(
    serialName = "TvRemoteScreen",
    wireValueOf = { it.wireValue },
    fromWireValue = TvRemoteScreen::fromWireValue
)

@Serializable(with = TvRemoteSubtitleSourceSerializer::class)
enum class TvRemoteSubtitleSource(val wireValue: String) {
    @SerialName("off")
    OFF("off"),

    @SerialName("internal")
    INTERNAL("internal"),

    @SerialName("addon")
    ADDON("addon"),

    @SerialName("unknown")
    UNKNOWN("unknown");

    companion object {
        fun fromWireValue(value: String): TvRemoteSubtitleSource {
            val normalized = value.trim().lowercase()
            return entries.firstOrNull { it.wireValue == normalized } ?: UNKNOWN
        }
    }
}

object TvRemoteSubtitleSourceSerializer : FallbackEnumSerializer<TvRemoteSubtitleSource>(
    serialName = "TvRemoteSubtitleSource",
    wireValueOf = { it.wireValue },
    fromWireValue = TvRemoteSubtitleSource::fromWireValue
)

@Serializable(with = TvRemoteNightModeSerializer::class)
enum class TvRemoteNightMode(val wireValue: String) {
    @SerialName("off")
    OFF("off"),

    @SerialName("light")
    LIGHT("light"),

    @SerialName("medium")
    MEDIUM("medium"),

    @SerialName("strong")
    STRONG("strong"),

    @SerialName("unknown")
    UNKNOWN("unknown");

    companion object {
        fun fromWireValue(value: String): TvRemoteNightMode {
            val normalized = value.trim().lowercase()
            return entries.firstOrNull { it.wireValue == normalized } ?: UNKNOWN
        }
    }
}

object TvRemoteNightModeSerializer : FallbackEnumSerializer<TvRemoteNightMode>(
    serialName = "TvRemoteNightMode",
    wireValueOf = { it.wireValue },
    fromWireValue = TvRemoteNightMode::fromWireValue
)

@Serializable(with = TvRemotePanelSerializer::class)
enum class TvRemotePanel(val wireValue: String) {
    @SerialName("sources")
    SOURCES("sources"),

    @SerialName("episodes")
    EPISODES("episodes"),

    @SerialName("party")
    PARTY("party"),

    @SerialName("chapters")
    CHAPTERS("chapters"),

    @SerialName("stream_info")
    STREAM_INFO("stream_info"),

    @SerialName("dismiss")
    DISMISS("dismiss"),

    @SerialName("unknown")
    UNKNOWN("unknown");

    companion object {
        fun fromWireValue(value: String): TvRemotePanel {
            val normalized = value.trim().lowercase()
            return entries.firstOrNull { it.wireValue == normalized } ?: UNKNOWN
        }
    }
}

object TvRemotePanelSerializer : FallbackEnumSerializer<TvRemotePanel>(
    serialName = "TvRemotePanel",
    wireValueOf = { it.wireValue },
    fromWireValue = TvRemotePanel::fromWireValue
)

@Serializable(with = TvRemoteChapterSkipDirectionSerializer::class)
enum class TvRemoteChapterSkipDirection(val wireValue: String) {
    @SerialName("next")
    NEXT("next"),

    @SerialName("previous")
    PREVIOUS("previous"),

    @SerialName("unknown")
    UNKNOWN("unknown");

    companion object {
        fun fromWireValue(value: String): TvRemoteChapterSkipDirection {
            val normalized = value.trim().lowercase()
            return entries.firstOrNull { it.wireValue == normalized } ?: UNKNOWN
        }
    }
}

object TvRemoteChapterSkipDirectionSerializer :
    FallbackEnumSerializer<TvRemoteChapterSkipDirection>(
        serialName = "TvRemoteChapterSkipDirection",
        wireValueOf = { it.wireValue },
        fromWireValue = TvRemoteChapterSkipDirection::fromWireValue
    )

@Serializable(with = TvRemoteAuthModeSerializer::class)
enum class TvRemoteAuthMode(val wireValue: String) {
    @SerialName("account")
    ACCOUNT("account"),

    @SerialName("lan")
    LAN("lan"),

    @SerialName("unknown")
    UNKNOWN("unknown");

    companion object {
        fun fromWireValue(value: String): TvRemoteAuthMode {
            val normalized = value.trim().lowercase()
            return entries.firstOrNull { it.wireValue == normalized } ?: UNKNOWN
        }
    }
}

object TvRemoteAuthModeSerializer : FallbackEnumSerializer<TvRemoteAuthMode>(
    serialName = "TvRemoteAuthMode",
    wireValueOf = { it.wireValue },
    fromWireValue = TvRemoteAuthMode::fromWireValue
)

private class UnknownTvRemoteCommandDeserializer(
    private val rawType: String
) : DeserializationStrategy<TvRemoteCommand.Unknown> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("TvRemoteCommand.Unknown")

    override fun deserialize(decoder: Decoder): TvRemoteCommand.Unknown {
        if (decoder is JsonDecoder) {
            decoder.decodeJsonElement()
        } else {
            decoder.decodeSerializableValue(JsonObject.serializer())
        }
        return TvRemoteCommand.Unknown(rawType = rawType)
    }
}

@Serializable
sealed interface TvRemoteCommand {
    val wireType: String

    @Serializable
    @SerialName("ping")
    data object Ping : TvRemoteCommand {
        override val wireType: String get() = "ping"
    }

    @Serializable
    @SerialName("toast")
    data class Toast(
        val message: String = ""
    ) : TvRemoteCommand {
        override val wireType: String get() = "toast"
    }

    @Serializable
    @SerialName("play_pause")
    data class PlayPause(
        val paused: Boolean? = null
    ) : TvRemoteCommand {
        override val wireType: String get() = "play_pause"
    }

    @Serializable
    @SerialName("seek")
    data class Seek(
        val positionMs: Long? = null,
        val deltaMs: Long? = null
    ) : TvRemoteCommand {
        override val wireType: String get() = "seek"
    }

    @Serializable
    @SerialName("select_subtitle")
    data class SelectSubtitle(
        val source: TvRemoteSubtitleSource = TvRemoteSubtitleSource.UNKNOWN,
        val trackIndex: Int? = null,
        val id: String? = null,
        val url: String? = null
    ) : TvRemoteCommand {
        override val wireType: String get() = "select_subtitle"
    }

    @Serializable
    @SerialName("set_subtitle_offset")
    data class SetSubtitleOffset(
        val offsetMs: Int? = null,
        val deltaMs: Int? = null,
        val reset: Boolean = false
    ) : TvRemoteCommand {
        override val wireType: String get() = "set_subtitle_offset"
    }

    @Serializable
    @SerialName("cast_media")
    data class CastMedia(
        val media: TvRemoteCastRequest? = null
    ) : TvRemoteCommand {
        override val wireType: String get() = "cast_media"
    }

    @Serializable
    @SerialName("select_audio")
    data class SelectAudio(
        val trackIndex: Int? = null
    ) : TvRemoteCommand {
        override val wireType: String get() = "select_audio"
    }

    @Serializable
    @SerialName("set_audio_delay")
    data class SetAudioDelay(
        val delayMs: Int? = null,
        val deltaMs: Int? = null,
        val reset: Boolean = false
    ) : TvRemoteCommand {
        override val wireType: String get() = "set_audio_delay"
    }

    @Serializable
    @SerialName("set_audio_amp")
    data class SetAudioAmp(
        val db: Int? = null
    ) : TvRemoteCommand {
        override val wireType: String get() = "set_audio_amp"
    }

    @Serializable
    @SerialName("set_night_mode")
    data class SetNightMode(
        val mode: TvRemoteNightMode? = null,
        val enabled: Boolean? = null
    ) : TvRemoteCommand {
        override val wireType: String get() = "set_night_mode"
    }

    @Serializable
    @SerialName("set_playback_speed")
    data class SetPlaybackSpeed(
        val speed: Float? = null
    ) : TvRemoteCommand {
        override val wireType: String get() = "set_playback_speed"
    }

    @Serializable
    @SerialName("select_chapter")
    data class SelectChapter(
        val index: Int? = null,
        val skip: TvRemoteChapterSkipDirection? = null
    ) : TvRemoteCommand {
        override val wireType: String get() = "select_chapter"
    }

    @Serializable
    @SerialName("toggle_aspect_ratio")
    data object ToggleAspectRatio : TvRemoteCommand {
        override val wireType: String get() = "toggle_aspect_ratio"
    }

    @Serializable
    @SerialName("switch_engine")
    data object SwitchEngine : TvRemoteCommand {
        override val wireType: String get() = "switch_engine"
    }

    @Serializable
    @SerialName("toggle_stream_info")
    data object ToggleStreamInfo : TvRemoteCommand {
        override val wireType: String get() = "toggle_stream_info"
    }

    @Serializable
    @SerialName("toggle_stats_hud")
    data object ToggleStatsHud : TvRemoteCommand {
        override val wireType: String get() = "toggle_stats_hud"
    }

    @Serializable
    @SerialName("skip_intro")
    data object SkipIntro : TvRemoteCommand {
        override val wireType: String get() = "skip_intro"
    }

    @Serializable
    @SerialName("play_next_episode")
    data object PlayNextEpisode : TvRemoteCommand {
        override val wireType: String get() = "play_next_episode"
    }

    @Serializable
    @SerialName("select_episode")
    data class SelectEpisode(
        val videoId: String? = null,
        val season: Int? = null,
        val episode: Int? = null
    ) : TvRemoteCommand {
        override val wireType: String get() = "select_episode"
    }

    @Serializable
    @SerialName("open_tv_panel")
    data class OpenTvPanel(
        val panel: TvRemotePanel = TvRemotePanel.UNKNOWN
    ) : TvRemoteCommand {
        override val wireType: String get() = "open_tv_panel"
    }

    @Serializable
    @SerialName("activate_profile")
    data class ActivateProfile(
        val profileId: Int? = null
    ) : TvRemoteCommand {
        override val wireType: String get() = "activate_profile"
    }

    @Serializable
    @SerialName("__unknown__")
    data class Unknown(
        val rawType: String = ""
    ) : TvRemoteCommand {
        override val wireType: String get() = rawType
    }
}

data class ActiveTvIdentity(
    val userId: String? = null,
    val profileId: Int = 1,
    val profileName: String = "",
    val lanPairingAllowed: Boolean = true
) {
    val isSignedIn: Boolean get() = !userId.isNullOrBlank()
    val accountHash: String = userId?.takeIf { it.isNotBlank() }?.let(TvRemoteProtocol::accountHash).orEmpty()
}

data class PairedRemoteClient(
    val clientId: String,
    val clientName: String,
    val platform: String,
    val sessionToken: String,
    val userId: String?,
    val profileId: Int,
    val authMode: TvRemoteAuthMode = TvRemoteAuthMode.ACCOUNT,
    val pairedAtMs: Long,
    val lastSeenAtMs: Long
)

@Serializable
data class TvRemoteCastRequest(
    val contentId: String,
    val contentType: String,
    val videoId: String,
    val title: String,
    val poster: String? = null,
    val backdrop: String? = null,
    val logo: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val episodeTitle: String? = null,
    val startFromBeginning: Boolean = false,
    val streamUrl: String? = null,
    val streamName: String? = null,
    val streamDescription: String? = null,
    val headers: Map<String, String>? = null,
    val addonName: String? = null,
    val addonLogo: String? = null,
    val filename: String? = null,
    val videoHash: String? = null,
    val videoSize: Long? = null,
    val bingeGroup: String? = null,
    val infoHash: String? = null,
    val fileIdx: Int? = null,
    val sources: List<String>? = null,
    val contentLanguage: String? = null,
    val streamType: String? = null,
    val clearKeys: String? = null,
    val profileId: Int? = null
) {
    val resolvedDirectStreamUrl: String?
        get() = streamUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: infoHash?.trim()?.takeIf { it.isNotEmpty() }?.let { "torrent://$it" }
}

@Serializable
data class TvRemoteSubtitleOption(
    val id: String,
    val source: TvRemoteSubtitleSource = TvRemoteSubtitleSource.UNKNOWN,
    val label: String,
    val language: String = "",
    val detail: String = "",
    val trackIndex: Int? = null,
    val url: String? = null,
    val isSelected: Boolean = false
)

@Serializable
data class TvRemoteAudioOption(
    val index: Int,
    val label: String,
    val language: String = "",
    val detail: String = "",
    val isSelected: Boolean = false
)

@Serializable
data class TvRemoteChapterOption(
    val index: Int,
    val title: String,
    val startMs: Long,
    val isCurrent: Boolean = false
)

@Serializable
data class TvRemoteEpisodeOption(
    val videoId: String,
    val season: Int,
    val episode: Int,
    val title: String,
    val isCurrent: Boolean = false
)

@Serializable
data class TvRemoteDeviceInfo(
    val protocolVersion: Int = TvRemoteProtocol.PROTOCOL_VERSION,
    val deviceId: String,
    val deviceName: String,
    val appVersion: String = "",
    val accountHash: String = "",
    val profileId: Int = 1,
    val profileName: String = "",
    val isSignedIn: Boolean = true,
    val lanPairingAllowed: Boolean = false
)

@Serializable
data class TvRemotePlaybackState(
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val screen: TvRemoteScreen = TvRemoteScreen.HOME,
    val activeTitle: String? = null,
    val subtitleTitle: String? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val contentId: String? = null,
    val contentType: String? = null,
    val videoId: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val subtitleOffsetMs: Int = 0,
    val subtitlesOff: Boolean = true,
    val activeSubtitleLabel: String? = null,
    val subtitlesLoading: Boolean = false,
    val subtitles: List<TvRemoteSubtitleOption> = emptyList(),
    val currentStreamName: String? = null,
    val currentStreamAddon: String? = null,
    val audioTracks: List<TvRemoteAudioOption> = emptyList(),
    val activeAudioLabel: String? = null,
    val audioDelayMs: Int = 0,
    val audioAmplificationDb: Int = 0,
    val audioAmplificationAvailable: Boolean = false,
    val nightMode: TvRemoteNightMode = TvRemoteNightMode.OFF,
    val nightModeAvailable: Boolean = false,
    val playbackSpeed: Float = 1f,
    val aspectModeLabel: String? = null,
    val playerEngineLabel: String? = null,
    val chapters: List<TvRemoteChapterOption> = emptyList(),
    val episodes: List<TvRemoteEpisodeOption> = emptyList(),
    val hasNextEpisode: Boolean = false,
    val nextEpisodeLabel: String? = null,
    val hasSkipIntro: Boolean = false,
    val partyCode: String? = null,
    val partyMemberCount: Int = 0,
    val showStreamInfo: Boolean = false,
    val statsHudEnabled: Boolean = false,
    val statsHudAvailable: Boolean = false,
    val updatedAtMs: Long = 0L
)

@Serializable
data class TvRemotePairRequest(
    val protocolVersion: Int = TvRemoteProtocol.PROTOCOL_VERSION,
    val clientId: String,
    val clientName: String = "Nuvio Mobile",
    val platform: String = "unknown",
    val profileId: Int = 1,
    val nonce: String = "",
    val proof: String = "",
    val authMode: TvRemoteAuthMode = TvRemoteAuthMode.ACCOUNT
)

@Serializable
data class TvRemotePairResponse(
    val ok: Boolean,
    val error: String? = null,
    val sessionToken: String? = null,
    val authMode: TvRemoteAuthMode = TvRemoteAuthMode.ACCOUNT,
    val tv: TvRemoteDeviceInfo? = null,
    val state: TvRemotePlaybackState? = null
)

@Serializable
data class TvRemoteCommandRequest(
    val commandId: String,
    val command: TvRemoteCommand
)

@Serializable
data class TvRemoteCommandResponse(
    val ok: Boolean,
    val commandId: String = "",
    val type: String = "",
    val message: String? = null,
    val error: String? = null,
    val tvTimestampMs: Long = 0L,
    val state: TvRemotePlaybackState? = null
)

@Serializable
data class TvRemoteStateResponse(
    val ok: Boolean,
    val tv: TvRemoteDeviceInfo? = null,
    val state: TvRemotePlaybackState? = null,
    val error: String? = null
)

@Serializable
data class TvRemoteUnpairResponse(
    val ok: Boolean
)
