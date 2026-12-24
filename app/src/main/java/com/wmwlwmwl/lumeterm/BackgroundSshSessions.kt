package com.wmwlwmwl.lumeterm

import java.util.UUID

/** 前台历史与后台转录共用的上限：按字节限制，超出从头部丢最旧块 */
private const val MAX_TRANSCRIPT_BYTES = 2 * 1024 * 1024

/**
 * 输出历史缓冲：ArrayDeque + 共享字节计数，2 MiB 上限从头部丢最旧块。
 * 前台页面与后台会话条目共用同一实例；所有写入（含读线程手里的旧回调）都经过这里，计数才准。
 */
class TranscriptBuffer {
    val chunks = ArrayDeque<ByteArray>()
    var totalBytes = 0
        private set
    private var liveSink: ((ByteArray) -> Unit)? = null

    /** 后台期间进历史；恢复交接后（含读线程仍握着的旧回调）统一转投前台，不在缝隙丢块 */
    fun onOutput(bytes: ByteArray) {
        synchronized(this) {
            val sink = liveSink
            if (sink != null) {
                sink(bytes)
            } else {
                add(bytes)
                trim()
            }
        }
    }

    /** 只追加不裁剪：块还没交付终端时裁掉会丢前缀 */
    fun add(bytes: ByteArray) {
        synchronized(this) {
            chunks.addLast(bytes)
            totalBytes += bytes.size
        }
    }

    /** 超出上限从头部丢最旧块；O(1) 摊还，不按块遍历求和 */
    fun trim() {
        synchronized(this) {
            while (totalBytes > MAX_TRANSCRIPT_BYTES && chunks.isNotEmpty()) {
                totalBytes -= chunks.removeFirst().size
            }
        }
    }

    /** 换掉全部内容（恢复后台会话时），顺带重置字节计数 */
    fun replaceAll(history: List<ByteArray>) {
        synchronized(this) {
            chunks.clear()
            totalBytes = 0
            history.forEach {
                chunks.addLast(it)
                totalBytes += it.size
            }
            trim()
        }
    }

    /** 恢复时原子交接：交出历史并切到前台，之后到达的块一律走 onLive */
    fun handoff(onHistory: (List<ByteArray>) -> Unit, onLive: (ByteArray) -> Unit) {
        synchronized(this) {
            val history = ArrayList(chunks)
            chunks.clear()
            totalBytes = 0
            liveSink = onLive
            onHistory(history)
        }
    }
}

object BackgroundSshSessions {
    /** 同时后台会话上限；满了拒绝新增，不踢旧会话 */
    const val MAX_SESSIONS = 5

    /**
     * transcript 直接用页面正在写的 outputHistory：挂后台换回调时新旧回调写同一缓冲、同一把锁，
     * 切换瞬间到达的输出不会漏。
     */
    class Entry(
        val sessionId: String,
        val conn: Connection,
        val shell: SshShellSession,
        val transcript: TranscriptBuffer,
    ) {
        fun onOutput(bytes: ByteArray) = transcript.onOutput(bytes)
        fun handoff(onHistory: (List<ByteArray>) -> Unit, onLive: (ByteArray) -> Unit) =
            transcript.handoff(onHistory, onLive)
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
    fun put(conn: Connection, shell: SshShellSession, transcript: TranscriptBuffer): Entry? {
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
