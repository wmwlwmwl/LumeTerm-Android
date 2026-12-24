package com.wmwlwmwl.lumeterm

import java.util.UUID

/** 与前台历史同额，按字节限：后台转录不再按块数无限堆 */
private const val MAX_TRANSCRIPT_BYTES = 2 * 1024 * 1024

/**
 * 后台→前台交接用的转录缓冲：输出与交接都落在 transcript 同一把锁上。
 * shell 读线程可能握着旧回调，交接后仍经这里转投前台，不丢块、不覆盖新输出。
 */
internal class TranscriptBuffer(val transcript: ArrayList<ByteArray>) {
    private var liveSink: ((ByteArray) -> Unit)? = null

    init {
        // 传入的就是前台 outputHistory：读线程可能同时在写，必须同锁裁剪
        synchronized(transcript) { trimTranscript() }
    }

    /** 后台期间进 transcript；恢复交接后统一转投前台 */
    fun onOutput(bytes: ByteArray) {
        synchronized(transcript) {
            val sink = liveSink
            if (sink != null) {
                sink(bytes)
            } else {
                transcript.add(bytes)
                trimTranscript()
            }
        }
    }

    /** 恢复时原子交接：交出历史并切到前台，之后到达的块一律走 onLive */
    fun handoff(onHistory: (List<ByteArray>) -> Unit, onLive: (ByteArray) -> Unit) {
        synchronized(transcript) {
            val history = ArrayList(transcript)
            transcript.clear()
            liveSink = onLive
            onHistory(history)
        }
    }

    private fun trimTranscript() {
        var total = transcript.sumOf { it.size }
        while (total > MAX_TRANSCRIPT_BYTES && transcript.isNotEmpty()) {
            total -= transcript.removeAt(0).size
        }
    }
}

object BackgroundSshSessions {
    /** 同时后台会话上限；满了拒绝新增，不踢旧会话 */
    const val MAX_SESSIONS = 5

    /**
     * transcript 直接用页面正在写的 outputHistory：挂后台换回调时新旧回调写同一列表、同一把锁，
     * 切换瞬间到达的输出不会漏。
     */
    class Entry(
        val sessionId: String,
        val conn: Connection,
        val shell: SshShellSession,
        transcript: ArrayList<ByteArray>,
    ) {
        private val buffer = TranscriptBuffer(transcript)
        fun onOutput(bytes: ByteArray) = buffer.onOutput(bytes)
        fun handoff(onHistory: (List<ByteArray>) -> Unit, onLive: (ByteArray) -> Unit) =
            buffer.handoff(onHistory, onLive)
    }

    private val sessions = linkedMapOf<String, Entry>()
    var requestedSessionId: String? = null

    @Synchronized
    fun count(): Int = sessions.size

    @Synchronized
    fun canAdd(): Boolean = sessions.size < MAX_SESSIONS

    /**
     * @return 新条目，已满时返回 null（不修改 map、不关 shell）
     */
    @Synchronized
    fun put(conn: Connection, shell: SshShellSession, transcript: ArrayList<ByteArray>): Entry? {
        if (sessions.size >= MAX_SESSIONS) return null
        val sessionId = UUID.randomUUID().toString()
        val entry = Entry(sessionId, conn, shell, transcript)
        sessions[sessionId] = entry
        return entry
    }

    @Synchronized
    fun get(sessionId: String): Entry? = sessions[sessionId]

    @Synchronized
    fun first(): Entry? = sessions.values.firstOrNull()

    @Synchronized
    fun all(): List<Entry> = sessions.values.toList()

    @Synchronized
    fun take(sessionId: String): Entry? = sessions.remove(sessionId)

    @Synchronized
    fun close(sessionId: String) {
        sessions.remove(sessionId)?.shell?.close()
    }
}
