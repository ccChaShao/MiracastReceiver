package top.jast.miracastreceiver.dlna

/**
 * Queues DLNA playback commands arriving between SetAVTransportURI and PlayerActivity
 * becoming ready for that media session, preventing Seek/Play commands from being dropped
 * while the player Activity launches or recreates.
 */
class DlnaCommandQueue<T>(private val maxPending: Int = 64) {
    private var activeMediaSession: Long = -1L
    private var readyMediaSession: Long = -1L
    private val pending = ArrayDeque<T>()

    fun beginSession(mediaSessionId: Long) {
        activeMediaSession = mediaSessionId
        readyMediaSession = -1L
        pending.clear()
    }

    fun clear(mediaSessionId: Long? = null) {
        if (mediaSessionId != null && mediaSessionId != activeMediaSession) return
        activeMediaSession = -1L
        readyMediaSession = -1L
        pending.clear()
    }

    /**
     * Returns true if [command] can be dispatched immediately; false if it was queued
     * until the player reports ready or ignored because [mediaSessionId] is stale.
     */
    fun enqueueOrReady(mediaSessionId: Long, command: T): Boolean {
        if (mediaSessionId != activeMediaSession) return false
        if (readyMediaSession == mediaSessionId) return true
        if (pending.size >= maxPending) pending.removeFirst()
        pending.addLast(command)
        return false
    }

    fun markReady(mediaSessionId: Long): List<T> {
        if (mediaSessionId != activeMediaSession) return emptyList()
        readyMediaSession = mediaSessionId
        if (pending.isEmpty()) return emptyList()
        val drained = pending.toList()
        pending.clear()
        return drained
    }
}
