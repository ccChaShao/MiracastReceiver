package top.jast.miracastreceiver.dlna

import androidx.media3.common.PlaybackException

object DlnaPlaybackRecovery {
    const val MAX_RECOVERY_ATTEMPTS = 3
    const val HEALTHY_PLAYBACK_RESET_MS = 30_000L
    private const val MIN_DURATION_FOR_PREMATURE_END_MS = 60_000L
    private const val MIN_POSITION_FOR_PREMATURE_END_MS = 5_000L
    private const val PREMATURE_END_REMAINING_THRESHOLD_MS = 15_000L

    fun shouldRecoverPrematureEnd(
        isSeekable: Boolean,
        isLive: Boolean,
        positionMs: Long,
        durationMs: Long,
        attemptsUsed: Int
    ): Boolean {
        if (!isSeekable || isLive || attemptsUsed >= MAX_RECOVERY_ATTEMPTS) return false
        if (durationMs < MIN_DURATION_FOR_PREMATURE_END_MS) return false
        if (positionMs < MIN_POSITION_FOR_PREMATURE_END_MS) return false
        return durationMs - positionMs > PREMATURE_END_REMAINING_THRESHOLD_MS
    }

    fun isRecoverableIoError(errorCode: Int, httpResponseCode: Int? = null): Boolean {
        return when (errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> true
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                httpResponseCode == 408 || httpResponseCode == 429 || (httpResponseCode != null && httpResponseCode in 500..599)
            else -> false
        }
    }

    fun retryDelayMs(attemptNumber: Int): Long {
        return when (attemptNumber) {
            1 -> 1_000L
            2 -> 2_000L
            else -> 4_000L
        }
    }
}
