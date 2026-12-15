package top.jast.miracastreceiver.dlna

import timber.log.Timber
import kotlin.math.abs
import java.util.regex.Pattern

/**
 * DLNA 媒体渲染器状态管理
 */
class DlnaMediaRenderer {

    enum class TransportState {
        STOPPED,
        PLAYING,
        PAUSED_PLAYBACK,
        TRANSITIONING,
        NO_MEDIA_PRESENT
    }

    data class MediaState(
        var uri: String = "",
        var metadata: String = "",
        var transportState: TransportState = TransportState.NO_MEDIA_PRESENT,
        var volume: Int = 50,
        var muted: Boolean = false,
        var position: Long = 0L,
        var duration: Long = 0L,
        var playlist: List<String> = emptyList(),
        var currentIndex: Int = 0,
        var playbackSpeed: Float = 1f,
        var nextUri: String = "",
        var nextMetadata: String = ""
    )

    private var state = MediaState()
    private var mediaSessionId = 0L
    private var pendingSeekPositionMs: Long? = null
    private var pendingSeekRequestedAtMs: Long = 0L
    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    companion object {
        private const val PENDING_SEEK_GRACE_MS = 5_000L
        private const val PENDING_SEEK_MATCH_TOLERANCE_MS = 5_000L
    }

    @Synchronized
    fun getMediaSessionId(): Long = mediaSessionId

    var onSetUri: ((String, String) -> Unit)? = null
    var onPlay: (() -> Unit)? = null
    var onPause: (() -> Unit)? = null
    var onStop: (() -> Unit)? = null
    var onSeek: ((Long) -> Unit)? = null
    var onSpeedChanged: ((Float) -> Unit)? = null
    var onQualityUriChanged: ((String) -> Unit)? = null
    var onVolumeChanged: ((Int) -> Unit)? = null
    var onMuteChanged: ((Boolean) -> Unit)? = null

    @Synchronized
    fun setAVTransportURI(uri: String, metadata: String) {
        val decodedUri = decodeXmlEntities(uri).trim()
        if (decodedUri.isBlank()) {
            DlnaJumpDebugTracker.recordEvent("DLNA:SetURI_empty_ignored")
            Timber.w("DLNA SetAVTransportURI ignored empty URI")
            return
        }
        val isActivePlayback = state.transportState == TransportState.PLAYING ||
            state.transportState == TransportState.PAUSED_PLAYBACK ||
            state.transportState == TransportState.TRANSITIONING
        if (decodedUri == state.uri && isActivePlayback) {
            if (metadata.isNotBlank()) {
                state.metadata = metadata
            }
            DlnaJumpDebugTracker.recordEvent("DLNA:SetURI_dup_kept")
            Timber.i("DLNA SetAVTransportURI duplicate active URI kept at ${state.position}ms: $decodedUri")
            return
        }
        val relation = DlnaJumpDebugTracker.classifyUriRelation(state.uri, decodedUri)
        DlnaJumpDebugTracker.recordEvent("DLNA:SetURI($relation,prev=${state.transportState.name})")
        mediaSessionId++
        state.uri = decodedUri
        state.metadata = metadata
        state.playlist = parsePlaylist(state.uri, metadata)
        state.currentIndex = state.playlist.indexOf(state.uri).takeIf { it >= 0 } ?: 0
        state.position = 0L
        state.duration = 0L
        state.nextUri = ""
        state.nextMetadata = ""
        pendingSeekPositionMs = null
        state.transportState = TransportState.STOPPED
        Timber.i("DLNA SetAVTransportURI: ${state.uri}, playlist size=${state.playlist.size}")
        onSetUri?.invoke(state.uri, metadata)
    }

    @Synchronized
    fun setNextAVTransportURI(uri: String, metadata: String) {
        if (state.uri.isBlank()) return
        val decoded = decodeXmlEntities(uri).trim()
        state.nextUri = decoded
        state.nextMetadata = if (decoded.isBlank()) "" else metadata
        Timber.i("DLNA SetNextAVTransportURI queued: ${state.nextUri}")
    }

    @Synchronized
    fun advanceToNextUri(sessionId: Long): Boolean {
        if (sessionId != mediaSessionId || state.nextUri.isBlank()) return false
        DlnaJumpDebugTracker.recordEvent("DLNA:AdvanceNextURI")
        val upcomingUri = state.nextUri
        val upcomingMetadata = state.nextMetadata
        setAVTransportURI(upcomingUri, upcomingMetadata)
        return true
    }

    @Synchronized
    fun play() {
        if (state.uri.isNotBlank()) {
            state.transportState = TransportState.PLAYING
            Timber.i("DLNA Play")
            onPlay?.invoke()
        }
    }

    @Synchronized
    fun pause() {
        if (state.uri.isBlank()) return
        state.transportState = TransportState.PAUSED_PLAYBACK
        Timber.i("DLNA Pause")
        onPause?.invoke()
    }

    @Synchronized
    fun stop() {
        pendingSeekPositionMs = null
        DlnaJumpDebugTracker.recordEvent("DLNA:Stop")
        setStopped()
        Timber.i("DLNA Stop")
        onStop?.invoke()
    }

    @Synchronized
    fun seek(target: String, unit: String = "REL_TIME") {
        if (state.uri.isBlank()) return
        val normalizedUnit = unit.trim().uppercase()
        if (normalizedUnit.isNotEmpty() && normalizedUnit != "REL_TIME" && normalizedUnit != "ABS_TIME") {
            Timber.w("DLNA Seek ignored unsupported unit: $unit target=$target")
            return
        }
        val position = parseTimeToMs(target)
        if (position == null) {
            Timber.w("DLNA Seek ignored invalid target: $target")
            return
        }
        val previousPosition = state.position
        state.position = position
        pendingSeekPositionMs = position
        pendingSeekRequestedAtMs = clockMs()
        DlnaJumpDebugTracker.recordEvent("DLNA:Seek($unit,$target)")
        Timber.i("DLNA Seek: unit=$unit target=$target -> $position ms (from=$previousPosition ms)")
        onSeek?.invoke(position)
    }

    fun setPlaybackSpeed(speed: String) {
        val value = speed.toFloatOrNull()?.coerceIn(0.25f, 4f) ?: 1f
        state.playbackSpeed = value
        Timber.i("DLNA SetSpeed: $value")
        onSpeedChanged?.invoke(value)
    }

    @Synchronized
    fun setQualityUri(uri: String) {
        if (state.uri.isBlank()) return
        val decoded = decodeXmlEntities(uri)
        if (decoded.isNotBlank()) {
            state.uri = decoded
            Timber.i("DLNA SetQualityURI: $decoded")
            onQualityUriChanged?.invoke(decoded)
        }
    }

    fun setVolume(volume: Int) {
        state.volume = volume.coerceIn(0, 100)
        Timber.i("DLNA SetVolume: ${state.volume}")
        onVolumeChanged?.invoke(state.volume)
    }

    fun setMute(muted: Boolean) {
        state.muted = muted
        Timber.i("DLNA SetMute: $muted")
        onMuteChanged?.invoke(muted)
    }

    @Synchronized
    fun getState(): MediaState = state.copy()

    @Synchronized
    fun onPlayerStopped(sessionId: Long, releaseMedia: Boolean): Boolean {
        if (sessionId != mediaSessionId) return false
        pendingSeekPositionMs = null
        if (releaseMedia) {
            // A previously active sender must observe an explicit Stop when the
            // TV exits or another protocol takes over. Some controllers keep
            // their playing UI when we jump straight to NO_MEDIA_PRESENT.
            state = MediaState(transportState = TransportState.STOPPED,
                volume = state.volume, muted = state.muted)
            mediaSessionId++
        } else {
            updatePosition(0L, 0L)
            setStopped()
        }
        return releaseMedia
    }

    @Synchronized
    fun onPlayerPosition(
        sessionId: Long,
        position: Long,
        duration: Long,
        isPlaying: Boolean,
        isBuffering: Boolean = false
    ): Boolean {
        if (sessionId != mediaSessionId || state.uri.isBlank()) return false
        val previousTransportState = state.transportState
        val effectivePosition = resolveReportedPosition(position)
        val effectiveDuration = if (duration > 0L) duration else state.duration
        updatePosition(effectivePosition, effectiveDuration)
        when {
            isPlaying -> setPlaying()
            isBuffering -> setTransitioning()
            else -> setPaused()
        }
        return state.transportState != previousTransportState
    }

    private fun resolveReportedPosition(reportedPosition: Long): Long {
        val pendingTarget = pendingSeekPositionMs ?: return reportedPosition
        val elapsed = clockMs() - pendingSeekRequestedAtMs
        if (abs(reportedPosition - pendingTarget) <= PENDING_SEEK_MATCH_TOLERANCE_MS) {
            pendingSeekPositionMs = null
            return reportedPosition
        }
        if (elapsed in 0..PENDING_SEEK_GRACE_MS) {
            return pendingTarget
        }
        pendingSeekPositionMs = null
        return reportedPosition
    }

    fun updatePosition(position: Long, duration: Long) {
        state.position = position
        state.duration = duration
    }

    fun setPlaying() {
        state.transportState = TransportState.PLAYING
    }

    fun setTransitioning() {
        state.transportState = TransportState.TRANSITIONING
    }

    fun setStopped() {
        if (state.uri.isNotBlank() || state.transportState != TransportState.NO_MEDIA_PRESENT) {
            state.transportState = TransportState.STOPPED
        }
    }

    fun setPaused() {
        state.transportState = TransportState.PAUSED_PLAYBACK
    }

    private fun parseTimeToMs(time: String): Long? {
        val cleaned = time.trim()
        if (cleaned.isEmpty() || cleaned.equals("NOT_IMPLEMENTED", ignoreCase = true) || cleaned.startsWith("-")) {
            return null
        }
        val unsigned = cleaned.removePrefix("+")
        return try {
            val parts = unsigned.split(":")
            val totalSeconds = when (parts.size) {
                3 -> {
                    val hours = parts[0].toLongOrNull() ?: return null
                    val minutes = parts[1].toLongOrNull() ?: return null
                    val seconds = parts[2].toDoubleOrNull() ?: return null
                    if (hours < 0 || minutes < 0 || seconds < 0.0 || !seconds.isFinite()) return null
                    hours * 3600.0 + minutes * 60.0 + seconds
                }
                2 -> {
                    val minutes = parts[0].toLongOrNull() ?: return null
                    val seconds = parts[1].toDoubleOrNull() ?: return null
                    if (minutes < 0 || seconds < 0.0 || !seconds.isFinite()) return null
                    minutes * 60.0 + seconds
                }
                1 -> {
                    val seconds = unsigned.toDoubleOrNull() ?: return null
                    if (seconds < 0.0 || !seconds.isFinite()) return null
                    seconds
                }
                else -> return null
            }
            (totalSeconds * 1000.0).toLong()
        } catch (e: Exception) {
            Timber.e(e, "Error parsing time: $time")
            null
        }
    }

    private fun decodeXmlEntities(value: String): String {
        return value
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
    }

    private fun parsePlaylist(currentUri: String, metadata: String): List<String> {
        val uris = mutableListOf<String>()
        // 如果有播放列表元数据，尝试解析
        if (metadata.contains("<container") || metadata.contains("playlist", ignoreCase = true)) {
            // 简单解析 DIDL-Lite 中的多个 item
            val itemPattern = Pattern.compile("<item[^>]*>.*?<res[^>]*>([^<]+)</res>.*?</item>", Pattern.DOTALL)
            val matcher = itemPattern.matcher(metadata)
            while (matcher.find()) {
                matcher.group(1)?.trim()?.let { uri ->
                    if (uri.isNotBlank()) uris.add(decodeXmlEntities(uri))
                }
            }
        }
        // 如果没有找到播放列表，至少包含当前 URI
        return if (uris.isEmpty()) listOf(currentUri) else uris
    }
}

/**
 * SOAP 请求解析工具
 */
object SoapParser {
    fun extractAction(soapAction: String?): String {
        if (soapAction.isNullOrBlank()) return ""
        return soapAction
            .trim('"')
            .substringAfterLast('#')
            .trim()
    }

    fun extractTagValue(xml: String, tagName: String): String {
        val escaped = Pattern.quote(tagName)
        val selfClosing = Pattern.compile(
            "<(?:[^:>\\s]+:)?$escaped(?:\\s+[^>]*)?/>",
            Pattern.DOTALL or Pattern.CASE_INSENSITIVE
        )
        val patterns = listOf(
            Pattern.compile(
                "<$escaped(?:\\s+[^>]*)?>(.*?)</$escaped>",
                Pattern.DOTALL or Pattern.CASE_INSENSITIVE
            ),
            Pattern.compile(
                "<[^:>\\s]+:$escaped(?:\\s+[^>]*)?>(.*?)</[^:>\\s]+:$escaped>",
                Pattern.DOTALL or Pattern.CASE_INSENSITIVE
            )
        )

        for (pattern in patterns) {
            val matcher = pattern.matcher(xml)
            if (matcher.find()) {
                return unwrapCdata(matcher.group(1)?.trim().orEmpty())
            }
        }

        if (selfClosing.matcher(xml).find()) {
            return ""
        }

        return ""
    }

    private fun unwrapCdata(value: String): String {
        val trimmed = value.trim()
        return if (trimmed.startsWith("<![CDATA[") && trimmed.endsWith("]]>")) {
            trimmed.removePrefix("<![CDATA[").removeSuffix("]]>").trim()
        } else {
            trimmed
        }
    }

    fun escapeXml(value: String): String {
        return value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    fun formatTime(ms: Long): String {
        val totalSeconds = ms / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return String.format("%02d:%02d:%02d", hours, minutes, seconds)
    }
}
