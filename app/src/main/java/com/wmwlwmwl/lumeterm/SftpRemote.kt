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

data class RemoteStat(val size: Long, val modifiedAt: Long, val isDir: Boolean = false, val isLink: Boolean = false)

private const val DEFAULT_FILE_PERMS = 0x180 // 0600，新文件保守权限
private const val STAGING_DIR_PERMS = 0x1C0 // 0700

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

    suspend fun lstat(path: String): RemoteStat? = withChannel { ch ->
        lstatOrNull(ch, path)?.let { RemoteStat(it.size, it.mTime.toLong() * 1000L, it.isDir, it.isLink) }
    }

    suspend fun readBytes(path: String, maxBytes: Long): ByteArray = withChannel { ch ->
        val attrs = ch.stat(quoteRemotePath(path))
        if (attrs.size > maxBytes) {
            throw FileTooLargeException("文件过大（${formatFileSize(attrs.size)}），暂不支持编辑")
        }
        ch.get(quoteRemotePath(path)).use { input ->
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
        val finalPerms = lstatOrNull(ch, target)?.permissions ?: DEFAULT_FILE_PERMS
        val monitor = progressMonitor({ false }) {}
        var stagingDir: String? = null
        var tempPath: String? = null
        try {
            val created = createStagingTemp(ch, target, monitor)
            val dir = created.first
            val temp = created.second
            stagingDir = dir
            tempPath = temp
            ch.put(ByteArrayInputStream(bytes), quoteRemotePath(temp), monitor, ChannelSftp.OVERWRITE)
            chmodOrFail(ch, temp, finalPerms, "无法保留原文件权限，已取消保存")
            try {
                ch.rename(quoteRemotePath(temp), quoteRemotePath(target))
            } catch (e: Exception) {
                throw replaceFailure(e)
            }
            tempPath = null
            runCatching { ch.rmdir(quoteRemotePath(dir)) }
            stagingDir = null
        } catch (e: Exception) {
            val dir = stagingDir
            if (dir != null) cleanupStaging(ch, dir, tempPath ?: "$dir/data")
            throw e
        }
    }

    suspend fun mkdir(path: String) = withChannel { ch ->
        val name = path.substringAfterLast('/')
        val parent = parentRemotePath(path)
        val resolvedParent = runCatching { ch.realpath(parent) }.getOrDefault(parent)
        ch.mkdir(joinRemotePath(resolvedParent, name))
    }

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
        overwrite: Boolean = true,
    ) = withChannel { ch ->
        if (cancelled()) throw CancellationException("cancelled")
        // 允许已导航的父目录本身是符号链接（解析到实际目录），但拒绝覆盖同名链接或目录
        val name = remotePath.substringAfterLast('/')
        val parent = parentRemotePath(remotePath)
        val resolvedParent = runCatching { ch.realpath(parent) }.getOrDefault(parent)
        val target = joinRemotePath(resolvedParent, name)
        val existing = lstatOrNull(ch, target)
        if (existing?.isLink == true) throw IOException("目标是符号链接，已拒绝覆盖：$name")
        if (existing?.isDir == true) throw IOException("已存在同名文件夹：$name")
        if (!overwrite && existing != null) throw IOException("目标在传输期间被创建，已取消覆盖：$name")
        val finalPerms = existing?.permissions ?: DEFAULT_FILE_PERMS
        val monitor = progressMonitor(cancelled, onProgress)
        var stagingDir: String? = null
        var tempPath: String? = null
        try {
            val created = createStagingTemp(ch, target, monitor)
            val dir = created.first
            val temp = created.second
            stagingDir = dir
            tempPath = temp
            if (cancelled()) throw CancellationException("cancelled")
            openInput().use { input ->
                ch.put(input, quoteRemotePath(temp), monitor, ChannelSftp.OVERWRITE)
            }
            if (cancelled()) throw CancellationException("cancelled")
            chmodOrFail(ch, temp, finalPerms, "无法保留原文件权限，已取消上传")
            if (cancelled()) throw CancellationException("cancelled")
            if (!overwrite && lstatOrNull(ch, target) != null) {
                throw IOException("目标在传输期间被创建，已取消覆盖：$name")
            }
            try {
                ch.rename(quoteRemotePath(temp), quoteRemotePath(target))
            } catch (e: Exception) {
                throw replaceFailure(e)
            }
            tempPath = null
            runCatching { ch.rmdir(quoteRemotePath(dir)) }
            stagingDir = null
        } catch (e: Exception) {
            val dir = stagingDir
            if (dir != null) cleanupStaging(ch, dir, tempPath ?: "$dir/data")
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
                ch.get(quoteRemotePath(remotePath), output, monitor)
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

    private fun lstatOrNull(ch: ChannelSftp, path: String): com.jcraft.jsch.SftpATTRS? = try {
        ch.lstat(quoteRemotePath(path))
    } catch (e: SftpException) {
        if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
    }

    /** 先建 0700 暂存目录再在其中写数据文件，避免内容在设置权限前被其他用户读取 */
    private fun createStagingTemp(ch: ChannelSftp, targetPath: String, monitor: SftpProgressMonitor): Pair<String, String> {
        val stagingDir = "$targetPath.lumeterm.${System.nanoTime()}.tmpdir"
        ch.mkdir(stagingDir)
        try {
            chmodOrFail(ch, stagingDir, STAGING_DIR_PERMS, "无法设置暂存目录权限，已取消操作")
        } catch (e: Exception) {
            runCatching { ch.rmdir(quoteRemotePath(stagingDir)) }
            throw e
        }
        return stagingDir to "$stagingDir/data"
    }

    private fun cleanupStaging(ch: ChannelSftp, stagingDir: String, tempPath: String) {
        runCatching { ch.rm(quoteRemotePath(tempPath)) }
        runCatching { ch.rmdir(quoteRemotePath(stagingDir)) }
    }

    private fun chmodOrFail(ch: ChannelSftp, path: String, perms: Int, message: String) {
        try {
            ch.chmod(perms, quoteRemotePath(path))
        } catch (e: Exception) {
            throw IOException(message, e)
        }
    }

    private fun ensureRemoteDirs(ch: ChannelSftp, path: String) {
        val name = path.substringAfterLast('/')
        if (name.isEmpty()) return
        val parent = parentRemotePath(path)
        val resolvedParent = runCatching { ch.realpath(parent) }.getOrDefault(parent)
        if (lstatOrNull(ch, resolvedParent) == null) ensureRemoteDirs(ch, resolvedParent)
        val target = joinRemotePath(resolvedParent, name)
        val attrs = lstatOrNull(ch, target)
        when {
            attrs == null -> ch.mkdir(target)
            attrs.isLink -> throw IOException("目标文件夹是符号链接，已拒绝写入：$name")
            !attrs.isDir -> throw IOException("已存在同名文件：$name")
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

/** 区分服务器明确拒绝 rename（原文件保留）与连接中断/异常响应（替换结果未知） */
internal fun replaceFailure(e: Exception): IOException {
    val message = e.message.orEmpty().trim()
    val serverRejected = e is SftpException &&
        e.cause == null &&
        message.isNotEmpty() &&
        !message.contains("not connected", ignoreCase = true) &&
        !message.contains("channel is down", ignoreCase = true) &&
        !message.contains("session is down", ignoreCase = true)
    return if (serverRejected) {
        IOException("服务器不支持原子替换，已保留原文件", e)
    } else {
        IOException("替换结果未知：连接中断或服务器响应异常，请重新连接后核对文件内容", e)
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
