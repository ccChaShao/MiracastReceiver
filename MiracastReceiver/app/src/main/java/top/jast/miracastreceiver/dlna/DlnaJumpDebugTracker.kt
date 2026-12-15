package top.jast.miracastreceiver.dlna

import java.net.URI
import java.util.Locale

/**
 * Process-wide diagnostic tracker for DLNA mid-playback jumps back to 0:00.
 * Survives PlayerActivity recreation and SetAVTransportURI session replacements so
 * the TV overlay can display the exact trigger and recent event trail.
 */
object DlnaJumpDebugTracker {
    private const val MAX_EVENTS = 10
    private const val MIN_PREVIOUS_POSITION_MS = 10_000L
    private const val MAX_ZERO_TARGET_MS = 5_000L
    private const val NEAR_END_MARGIN_MS = 15_000L
    private const val RECENT_PLAYBACK_WINDOW_MS = 60_000L
    private const val TIP_DEBOUNCE_MS = 2_000L

    private data class EventEntry(val timestampMs: Long, val message: String)

    private val events = ArrayDeque<EventEntry>()
    private var lastUri: String = ""
    private var lastPositionMs: Long = 0L
    private var lastDurationMs: Long = 0L
    private var lastProgressAtMs: Long = 0L
    private var lastTipAtMs: Long = 0L
    private var exitedByLocalBack: Boolean = false

    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    @Synchronized
    fun resetForTest() {
        events.clear()
        lastUri = ""
        lastPositionMs = 0L
        lastDurationMs = 0L
        lastProgressAtMs = 0L
        lastTipAtMs = 0L
        exitedByLocalBack = false
        clockMs = { System.currentTimeMillis() }
    }

    @Synchronized
    fun recordEvent(message: String) {
        if (events.size >= MAX_EVENTS) events.removeFirst()
        events.addLast(EventEntry(clockMs(), message))
    }

    @Synchronized
    fun markLocalBackExit() {
        exitedByLocalBack = true
        recordEvent("ACT:LocalBackExit")
    }

    @Synchronized
    fun recordPlaybackProgress(uri: String, positionMs: Long, durationMs: Long) {
        if (uri.isNotBlank()) lastUri = uri
        if (positionMs > 0L) {
            lastPositionMs = positionMs
            lastProgressAtMs = clockMs()
            exitedByLocalBack = false
        }
        if (durationMs > 0L) {
            lastDurationMs = durationMs
        }
    }

    @Synchronized
    fun checkMediaStartJumpToZero(uri: String, initialPositionMs: Long, trigger: String): String? {
        val now = clockMs()
        val prevPos = lastPositionMs
        val prevDur = lastDurationMs
        val prevUri = lastUri
        val withinWindow = lastProgressAtMs > 0L && (now - lastProgressAtMs) in 0..RECENT_PLAYBACK_WINDOW_MS
        val wasMidPlayback = prevPos >= MIN_PREVIOUS_POSITION_MS &&
            (prevDur <= 0L || prevDur - prevPos > NEAR_END_MARGIN_MS)
        val shouldAlert = !exitedByLocalBack &&
            withinWindow &&
            wasMidPlayback &&
            initialPositionMs in 0L..MAX_ZERO_TARGET_MS &&
            (lastTipAtMs == 0L || now - lastTipAtMs >= TIP_DEBOUNCE_MS)

        val relation = classifyUriRelation(prevUri, uri)
        recordEvent("PLAY:start($trigger,$relation,init=${formatTime(initialPositionMs)})")
        if (uri.isNotBlank()) lastUri = uri
        exitedByLocalBack = false

        if (!shouldAlert) return null
        lastTipAtMs = now
        return buildTip(
            header = "$trigger ($relation)",
            fromMs = prevPos,
            toMs = initialPositionMs,
            durationMs = prevDur,
            nowMs = now
        )
    }

    @Synchronized
    fun checkInPlaceJumpToZero(
        fromPositionMs: Long,
        toPositionMs: Long,
        durationMs: Long,
        trigger: String
    ): String? {
        val now = clockMs()
        if (fromPositionMs < MIN_PREVIOUS_POSITION_MS || toPositionMs !in 0L..MAX_ZERO_TARGET_MS) {
            return null
        }
        recordEvent("JUMP:$trigger(${formatTime(fromPositionMs)}->${formatTime(toPositionMs)})")
        if (lastTipAtMs != 0L && now - lastTipAtMs < TIP_DEBOUNCE_MS) {
            return null
        }
        lastTipAtMs = now
        val effectiveDuration = if (durationMs > 0L) durationMs else lastDurationMs
        return buildTip(
            header = trigger,
            fromMs = fromPositionMs,
            toMs = toPositionMs,
            durationMs = effectiveDuration,
            nowMs = now
        )
    }

    internal fun classifyUriRelation(previousUri: String, currentUri: String): String {
        if (previousUri.isBlank() || currentUri.isBlank()) return "unknownUri"
        if (previousUri == currentUri) return "sameExactUri"
        val prevParsed = runCatching { URI(previousUri) }.getOrNull()
        val currParsed = runCatching { URI(currentUri) }.getOrNull()
        if (prevParsed != null && currParsed != null &&
            prevParsed.host.equals(currParsed.host, ignoreCase = true) &&
            prevParsed.path == currParsed.path
        ) {
            return "samePathDiffQuery"
        }
        return "differentUri"
    }

    private fun buildTip(
        header: String,
        fromMs: Long,
        toMs: Long,
        durationMs: Long,
        nowMs: Long
    ): String {
        val recent = events.takeLast(6)
        val durationPart = if (durationMs > 0L) " / ${formatTime(durationMs)}" else ""
        return buildString {
            append("[DEBUG 跳回0:00] ").append(header).append('\n')
            append("进度: ").append(formatTime(fromMs)).append(" -> ").append(formatTime(toMs)).append(durationPart)
            if (recent.isNotEmpty()) {
                append("\n最近事件:")
                for (entry in recent) {
                    val deltaSec = ((nowMs - entry.timestampMs).coerceAtLeast(0L)) / 1000.0
                    append('\n')
                    append(String.format(Locale.US, "-%.1fs %s", deltaSec, entry.message))
                }
            }
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = ms.coerceAtLeast(0L) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}
