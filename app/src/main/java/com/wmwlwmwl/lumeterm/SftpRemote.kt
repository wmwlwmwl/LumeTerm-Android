package com.wmwlwmwl.lumeterm

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpProgressMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.Vector
import java.util.concurrent.atomic.AtomicBoolean

data class RemoteEntry(
    val name: String,
    val isDir: Boolean,
    val isLink: Boolean,
    val size: Long,
    val modifiedAt: Long,
    val permissions: Int,
)

data class RemoteStat(val size: Long, val modifiedAt: Long)

class SftpRemote(
    private val store: LocalStore,
    private val conn: Connection,
    private val confirmHostKey: suspend (HostKeyConfirm) -> HostKeyAction,
    private val resolveText: (Int, Array<out Any>) -> String,
) : AutoCloseable {
    private var session: Session? = null
    private var channel: ChannelSftp? = null
    private val mutex = Mutex()
    private val closed = AtomicBoolean(false)

    private fun text(id: Int, vararg args: Any): String = resolveText(id, args)

    suspend fun connect(): String = withContext(Dispatchers.IO) {
        if (closed.get()) throw IllegalStateException(text(R.string.sftp_not_connected))
        runCatching { channel?.disconnect() }
        runCatching { session?.disconnect() }
        channel = null
        session = null
        var created: Session? = null
        val s = try {
            connectSshSession(store, conn, confirmHostKey, resolveText, onSessionCreated = { created = it })
        } catch (t: Throwable) {
            // 握手失败或期间页面关闭：connectSshSession 的 withContext 已取消，拿不到返回值，只能在这里断开
            runCatching { created?.disconnect() }
            throw t
        }
        if (closed.get()) {
            runCatching { s.disconnect() }
            throw IllegalStateException(text(R.string.sftp_not_connected))
        }
        try {
            val ch = s.openChannel("sftp") as ChannelSftp
            ch.connect(15000)
            session = s
            channel = ch
            val initial = conn.fileManagerInitPath.trim()
            if (initial.isNotEmpty()) runCatching { ch.cd(initial) }
            ch.pwd()
        } catch (t: Throwable) {
            runCatching { session?.disconnect() }
            runCatching { s.disconnect() }
            session = null
            channel = null
            throw t
        }
    }

    private suspend fun <T> withChannel(block: (ChannelSftp) -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            val ch = channel
            if (closed.get() || ch == null || !ch.isConnected) {
                throw IllegalStateException(text(R.string.sftp_not_connected))
            }
            block(ch)
        }
    }

    suspend fun list(path: String): List<RemoteEntry> = withChannel { ch ->
        @Suppress("UNCHECKED_CAST")
        val raw = ch.ls(path) as Vector<ChannelSftp.LsEntry>
        raw.asSequence()
            .filter { it.filename != "." && it.filename != ".." }
            .map { entry ->
                val attrs = entry.attrs
                val link = attrs.isLink
                val dir = if (link) {
                    runCatching { ch.stat(joinRemotePath(path, entry.filename)).isDir }.getOrDefault(false)
                } else {
                    attrs.isDir
                }
                RemoteEntry(
                    name = entry.filename,
                    isDir = dir,
                    isLink = link,
                    size = attrs.size,
                    modifiedAt = attrs.mTime.toLong() * 1000L,
                    permissions = attrs.permissions,
                )
            }
            .toList()
            .let(::sortRemoteEntries)
    }

    suspend fun exists(path: String): Boolean = withChannel { ch ->
        runCatching { ch.lstat(path) }.isSuccess
    }

    suspend fun stat(path: String): RemoteStat? = withChannel { ch ->
        runCatching { ch.stat(path) }.getOrNull()?.let { RemoteStat(it.size, it.mTime.toLong() * 1000L) }
    }

    suspend fun readBytes(path: String, maxBytes: Long): ByteArray = withChannel { ch ->
        val attrs = ch.stat(path)
        if (attrs.size > maxBytes) {
            throw FileTooLargeException("文件过大（${formatFileSize(attrs.size)}），暂不支持编辑")
        }
        ch.get(path).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(32 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > maxBytes) {
                    throw FileTooLargeException("文件过大（${formatFileSize(total)}），暂不支持编辑")
                }
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }
    }

    suspend fun writeBytes(path: String, bytes: ByteArray) = withChannel { ch ->
        // 符号链接编辑：写到真实目标，避免 rename 把链接本身替换成普通文件
        val target = runCatching { ch.realpath(path) }.getOrDefault(path)
        val tempPath = "$target.lumeterm.${System.nanoTime()}.tmp"
        val monitor = progressMonitor({ false }) {}
        try {
            ch.put(ByteArrayInputStream(bytes), tempPath, monitor, ChannelSftp.OVERWRITE)
            val renamed = runCatching { ch.rename(tempPath, target) }.isSuccess
            if (!renamed) {
                ch.put(ByteArrayInputStream(bytes), target, monitor, ChannelSftp.OVERWRITE)
                runCatching { ch.rm(tempPath) }
            }
        } catch (e: Exception) {
            runCatching { ch.rm(tempPath) }
            throw e
        }
    }

    suspend fun mkdir(path: String) = withChannel { ch -> ch.mkdir(path) }

    suspend fun mkdirs(path: String) = withChannel { ch -> ensureRemoteDirs(ch, path) }

    suspend fun rename(oldPath: String, newPath: String) = withChannel { ch -> ch.rename(oldPath, newPath) }

    suspend fun delete(path: String) = withChannel { ch ->
        if (path.isBlank() || path == "/") throw IllegalArgumentException("不能删除根目录")
        deleteRecursive(ch, path)
    }

    suspend fun uploadFile(
        remotePath: String,
        size: Long,
        openInput: () -> InputStream,
        cancelled: () -> Boolean,
        onProgress: (Long) -> Unit,
    ) = withChannel { ch ->
        openInput().use { input ->
            val monitor = progressMonitor(cancelled, onProgress)
            try {
                ch.put(input, remotePath, monitor, ChannelSftp.OVERWRITE)
            } catch (e: Exception) {
                if (cancelled()) throw CancellationException("cancelled")
                throw e
            }
        }
    }

    suspend fun downloadFile(
        remotePath: String,
        openOutput: () -> OutputStream,
        cancelled: () -> Boolean,
        onProgress: (Long) -> Unit,
    ) = withChannel { ch ->
        openOutput().use { output ->
            val monitor = progressMonitor(cancelled, onProgress)
            try {
                ch.get(remotePath, output, monitor)
            } catch (e: Exception) {
                if (cancelled()) throw CancellationException("cancelled")
                throw e
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { channel?.disconnect() }
        runCatching { session?.disconnect() }
        channel = null
        session = null
    }

    private fun ensureRemoteDirs(ch: ChannelSftp, path: String) {
        val parts = path.trim('/').split('/').filter { it.isNotEmpty() }
        var current = ""
        for (part in parts) {
            current += "/$part"
            val exists = runCatching { ch.stat(current).isDir }.getOrDefault(false)
            if (!exists) ch.mkdir(current)
        }
    }

    private fun deleteRecursive(ch: ChannelSftp, path: String) {
        val attrs = ch.lstat(path)
        when {
            attrs.isLink -> ch.rm(path)
            attrs.isDir -> {
                @Suppress("UNCHECKED_CAST")
                val children = ch.ls(path) as Vector<ChannelSftp.LsEntry>
                for (entry in children) {
                    if (entry.filename == "." || entry.filename == "..") continue
                    deleteRecursive(ch, joinRemotePath(path, entry.filename))
                }
                ch.rmdir(path)
            }
            else -> ch.rm(path)
        }
    }

    private fun progressMonitor(
        cancelled: () -> Boolean,
        onProgress: (Long) -> Unit,
    ) = object : SftpProgressMonitor {
        private var transferred = 0L
        override fun init(op: Int, src: String?, dest: String?, max: Long) {}
        override fun count(count: Long): Boolean {
            if (cancelled()) return false
            transferred += count
            onProgress(transferred)
            return true
        }
        override fun end() {}
    }
}

internal fun joinRemotePath(dir: String, name: String): String {
    if (dir.isEmpty() || dir == "/") return "/$name"
    return dir.trimEnd('/') + "/" + name
}

internal fun parentRemotePath(path: String): String {
    val trimmed = path.trimEnd('/')
    if (trimmed.isEmpty() || trimmed == "/") return "/"
    val index = trimmed.lastIndexOf('/')
    return if (index <= 0) "/" else trimmed.substring(0, index)
}

internal fun sortRemoteEntries(entries: List<RemoteEntry>): List<RemoteEntry> =
    entries.sortedWith(
        compareBy<RemoteEntry> { !it.isDir }
            .thenBy { it.name.lowercase() }
            .thenBy { it.name },
    )

internal fun sanitizeRemoteChildName(name: String): String =
    name.replace('/', '_').ifBlank { "file" }

internal fun formatFileSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble() / 1024.0
    var unit = 0
    while (value >= 1024.0 && unit < units.lastIndex) {
        value /= 1024.0
        unit++
    }
    return String.format(Locale.US, "%.1f %s", value, units[unit])
}

private val modifiedTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

internal fun formatModifiedTime(epochMillis: Long): String {
    if (epochMillis <= 0L) return ""
    return Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).format(modifiedTimeFormatter)
}
