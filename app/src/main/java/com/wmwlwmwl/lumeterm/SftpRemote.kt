package com.wmwlwmwl.lumeterm

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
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

data class RemoteStat(val size: Long, val modifiedAt: Long, val isDir: Boolean = false)

class SftpRemote(
    private val store: LocalStore,
    private val conn: Connection,
    private val confirmHostKey: suspend (HostKeyConfirm) -> HostKeyAction,
    private val resolveText: (Int, Array<out Any>) -> String,
) : AutoCloseable {
    private var session: Session? = null
    private var channel: ChannelSftp? = null
    private val mutex = Mutex()
    private val lifecycleLock = Any()
    private val closed = AtomicBoolean(false)

    private fun text(id: Int, vararg args: Any): String = resolveText(id, args)

    suspend fun connect(): String = withContext(Dispatchers.IO) {
        synchronized(lifecycleLock) {
            if (closed.get()) throw IllegalStateException(text(R.string.sftp_not_connected))
            runCatching { channel?.disconnect() }
            runCatching { session?.disconnect() }
            channel = null
            session = null
        }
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
        val ch = try {
            val opened = s.openChannel("sftp") as ChannelSftp
            opened.connect(15000)
            opened
        } catch (t: Throwable) {
            runCatching { s.disconnect() }
            throw t
        }
        synchronized(lifecycleLock) {
            if (closed.get()) {
                runCatching { ch.disconnect() }
                runCatching { s.disconnect() }
                throw IllegalStateException(text(R.string.sftp_not_connected))
            }
            session = s
            channel = ch
        }
        try {
            val initial = conn.fileManagerInitPath.trim()
            if (initial.isNotEmpty()) runCatching { ch.cd(initial) }
            ch.pwd()
        } catch (t: Throwable) {
            synchronized(lifecycleLock) {
                if (channel === ch) channel = null
                if (session === s) session = null
            }
            runCatching { ch.disconnect() }
            runCatching { s.disconnect() }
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
        val raw = ch.ls(quoteRemotePath(path)) as Vector<ChannelSftp.LsEntry>
        raw.asSequence()
            .filter { it.filename != "." && it.filename != ".." }
            .map { entry ->
                val attrs = entry.attrs
                val link = attrs.isLink
                val dir = if (link) {
                    runCatching { ch.stat(quoteRemotePath(joinRemotePath(path, entry.filename))).isDir }.getOrDefault(false)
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
        runCatching { ch.lstat(quoteRemotePath(path)) }.isSuccess
    }

    suspend fun stat(path: String): RemoteStat? = withChannel { ch ->
        try {
            val attrs = ch.stat(quoteRemotePath(path))
            RemoteStat(attrs.size, attrs.mTime.toLong() * 1000L, attrs.isDir)
        } catch (e: SftpException) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
        }
    }

    suspend fun readBytes(path: String, maxBytes: Long): ByteArray = withChannel { ch ->
        val attrs = ch.stat(quoteRemotePath(path))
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
        val originalPerms = runCatching { ch.stat(quoteRemotePath(target)).permissions }.getOrNull()
        val tempPath = "$target.lumeterm.${System.nanoTime()}.tmp"
        val monitor = progressMonitor({ false }) {}
        try {
            ch.put(ByteArrayInputStream(bytes), quoteRemotePath(tempPath), monitor, ChannelSftp.OVERWRITE)
            if (originalPerms != null) {
                runCatching { ch.chmod(originalPerms, quoteRemotePath(tempPath)) }.getOrElse {
                    throw IOException("无法保留原文件权限，已取消保存")
                }
            }
            try {
                ch.rename(quoteRemotePath(tempPath), quoteRemotePath(target))
            } catch (e: Exception) {
                throw replaceFailure(e)
            }
        } catch (e: Exception) {
            runCatching { ch.rm(quoteRemotePath(tempPath)) }
            throw e
        }
    }

    suspend fun mkdir(path: String) = withChannel { ch -> ch.mkdir(path) }

    suspend fun mkdirs(path: String) = withChannel { ch -> ensureRemoteDirs(ch, path) }

    suspend fun rename(oldPath: String, newPath: String) = withChannel { ch ->
        ch.rename(quoteRemotePath(oldPath), quoteRemotePath(newPath))
    }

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
        if (cancelled()) throw CancellationException("cancelled")
        val target = runCatching { ch.realpath(remotePath) }.getOrDefault(remotePath)
        val originalPerms = runCatching { ch.stat(quoteRemotePath(target)).permissions }.getOrNull()
        val tempPath = "$target.lumeterm.${System.nanoTime()}.tmp"
        val monitor = progressMonitor(cancelled, onProgress)
        try {
            openInput().use { input ->
                ch.put(input, quoteRemotePath(tempPath), monitor, ChannelSftp.OVERWRITE)
            }
            if (cancelled()) throw CancellationException("cancelled")
            if (originalPerms != null) {
                runCatching { ch.chmod(originalPerms, quoteRemotePath(tempPath)) }.getOrElse {
                    throw IOException("无法保留原文件权限，已取消上传")
                }
            }
            if (cancelled()) throw CancellationException("cancelled")
            try {
                ch.rename(quoteRemotePath(tempPath), quoteRemotePath(target))
            } catch (e: Exception) {
                throw replaceFailure(e)
            }
        } catch (e: Exception) {
            runCatching { ch.rm(quoteRemotePath(tempPath)) }
            if (cancelled()) throw CancellationException("cancelled")
            throw e
        }
    }

    suspend fun downloadFile(
        remotePath: String,
        openOutput: () -> OutputStream,
        cancelled: () -> Boolean,
        onProgress: (Long) -> Unit,
    ) = withChannel { ch ->
        if (cancelled()) throw CancellationException("cancelled")
        openOutput().use { output ->
            val monitor = progressMonitor(cancelled, onProgress)
            try {
                ch.get(remotePath, output, monitor)
                if (cancelled()) throw CancellationException("cancelled")
            } catch (e: Exception) {
                if (cancelled()) throw CancellationException("cancelled")
                throw e
            }
        }
    }

    override fun close() {
        val ch: ChannelSftp?
        val s: Session?
        synchronized(lifecycleLock) {
            if (!closed.compareAndSet(false, true)) return
            ch = channel
            s = session
            channel = null
            session = null
        }
        runCatching { ch?.disconnect() }
        runCatching { s?.disconnect() }
    }

    private fun ensureRemoteDirs(ch: ChannelSftp, path: String) {
        val parts = path.trim('/').split('/').filter { it.isNotEmpty() }
        var current = ""
        for (part in parts) {
            current += "/$part"
            val exists = runCatching { ch.stat(quoteRemotePath(current)).isDir }.getOrDefault(false)
            if (!exists) ch.mkdir(current)
        }
    }

    private fun deleteRecursive(ch: ChannelSftp, path: String) {
        val attrs = ch.lstat(quoteRemotePath(path))
        when {
            attrs.isLink -> ch.rm(quoteRemotePath(path))
            attrs.isDir -> {
                @Suppress("UNCHECKED_CAST")
                val children = ch.ls(quoteRemotePath(path)) as Vector<ChannelSftp.LsEntry>
                for (entry in children) {
                    if (entry.filename == "." || entry.filename == "..") continue
                    deleteRecursive(ch, joinRemotePath(path, entry.filename))
                }
                ch.rmdir(quoteRemotePath(path))
            }
            else -> ch.rm(quoteRemotePath(path))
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

/** JSch 的 ls/stat/lstat/rename/rm/rmdir/chmod/put 会把路径当通配符并去掉反斜杠转义，字面路径需先转义 */
internal fun quoteRemotePath(path: String): String = buildString(path.length) {
    for (c in path) {
        if (c == '\\' || c == '*' || c == '?') append('\\')
        append(c)
    }
}

/** 区分服务器明确拒绝 rename（原文件保留）与连接中断（替换结果未知） */
internal fun replaceFailure(e: Exception): IOException {
    val unknown = e !is SftpException ||
        e.cause != null ||
        e.message.orEmpty().let {
            it.contains("not connected", ignoreCase = true) ||
                it.contains("channel is down", ignoreCase = true) ||
                it.contains("session is down", ignoreCase = true)
        }
    return if (unknown) {
        IOException("替换结果未知：连接中断，请重新连接后核对文件内容", e)
    } else {
        IOException("服务器不支持原子替换，已保留原文件", e)
    }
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

internal fun sanitizeRemoteChildName(name: String): String {
    val cleaned = name.replace('/', '_').replace('\\', '_').replace("\u0000", "")
    return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") "file" else cleaned
}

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
