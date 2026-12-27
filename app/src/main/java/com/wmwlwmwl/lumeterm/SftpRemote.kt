package com.wmwlwmwl.lumeterm

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpATTRS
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
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.Vector
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class RemoteEntry(
    val name: String,
    val isDir: Boolean,
    val isLink: Boolean,
    val size: Long,
    val modifiedAt: Long,
    val permissions: Int,
    val uid: Int = -1,
    val gid: Int = -1,
)

data class RemoteStat(val size: Long, val modifiedAt: Long, val isDir: Boolean = false, val isLink: Boolean = false)

/** 用户确认覆盖或保存时目标的属性与内容指纹快照；提交前复核目标仍是同一版本，避免覆盖预检后被换入或改写的继任文件 */
data class RemoteTargetState(
    val size: Long,
    val modifiedAt: Long,
    val permissions: Int,
    val uid: Int,
    val gid: Int,
    val contentHash: String? = null,
) {
    companion object {
        fun from(attrs: SftpATTRS) = RemoteTargetState(
            size = attrs.size,
            modifiedAt = attrs.mTime.toLong() * 1000L,
            permissions = attrs.permissions,
            uid = attrs.getUId(),
            gid = attrs.getGId(),
        )
    }
}

internal fun sha256Hex(bytes: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { String.format(Locale.US, "%02x", it) }

private const val DEFAULT_FILE_PERMS = 0x180 // 0600，新文件保守权限
private const val STAGING_DIR_PERMS = 0x1C0 // 0700
private const val RENAME_HASH_LIMIT = 1024L * 1024L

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
    @Volatile private var remotePendingIdentity = pendingCommitIdentity(conn, null)
    @Volatile private var activeRemoteIdentity: String? = null
    private val pendingCommitIdentities = ConcurrentHashMap<String, String>()
    private val sessionGenerationCounter = AtomicInteger(0)

    fun pendingIdentity(): String = remotePendingIdentity

    fun sessionGeneration(): Int = sessionGenerationCounter.get()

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
            remotePendingIdentity = pendingCommitIdentity(conn, hostKeyId(s))
            sessionGenerationCounter.incrementAndGet()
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

    fun isConnected(): Boolean = synchronized(lifecycleLock) {
        !closed.get() && channel?.isConnected == true && session?.isConnected == true
    }

    private suspend fun <T> withChannel(expectedGeneration: Int? = null, block: (ChannelSftp) -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            val (ch, identity) = synchronized(lifecycleLock) {
                if (expectedGeneration != null && sessionGenerationCounter.get() != expectedGeneration) {
                    throw IllegalStateException(text(R.string.sftp_not_connected))
                }
                val current = channel
                if (closed.get() || current == null || !current.isConnected) {
                    throw IllegalStateException(text(R.string.sftp_not_connected))
                }
                current to remotePendingIdentity
            }
            activeRemoteIdentity = identity
            try {
                block(ch)
            } finally {
                activeRemoteIdentity = null
            }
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
                    uid = attrs.getUId(),
                    gid = attrs.getGId(),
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

    /** 读取普通目标文件的属性与内容指纹；符号链接、目录、特殊文件或不存在返回 null */
    suspend fun targetState(
        path: String,
        cancelled: () -> Boolean = { false },
        bestEffortHash: Boolean = false,
    ): RemoteTargetState? = withChannel { ch ->
        val attrs = lstatOrNull(ch, path)?.takeIf { it.isReg && !it.isLink && !it.isDir } ?: return@withChannel null
        val hash = if (bestEffortHash) {
            try {
                hashChannel(ch, path, cancelled)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        } else {
            hashChannel(ch, path, cancelled)
        }
        RemoteTargetState.from(attrs).copy(contentHash = hash)
    }

    /** 跟随符号链接读取目标属性（不含内容指纹），供编辑器加载与保存前复核真实目标 */
    suspend fun statState(path: String): RemoteTargetState? = withChannel { ch ->
        try {
            val attrs = ch.stat(quoteRemotePath(path))
            if (!attrs.isReg) null else RemoteTargetState.from(attrs)
        } catch (e: SftpException) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
        }
    }

    suspend fun contentHash(path: String): String? = withChannel { ch -> hashChannel(ch, path) }

    private fun hashChannel(ch: ChannelSftp, path: String, cancelled: () -> Boolean = { false }): String? = try {
        if (cancelled()) throw CancellationException("cancelled")
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        ch.get(quoteRemotePath(path)).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (cancelled()) throw CancellationException("cancelled")
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    } catch (e: SftpException) {
        if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
    }

    private fun verifyTargetState(
        ch: ChannelSftp,
        target: String,
        expected: RemoteTargetState,
        message: String,
        checkHash: Boolean = true,
        cancelled: () -> Boolean = { false },
    ) {
        val current = lstatOrNull(ch, target)
        if (current == null || !current.isReg || current.isLink || current.isDir ||
            RemoteTargetState.from(current) != expected.copy(contentHash = null)
        ) {
            throw IOException(message)
        }
        if (checkHash && expected.contentHash != null && hashChannel(ch, target, cancelled) != expected.contentHash) {
            throw IOException(message)
        }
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

    /** 返回本次提交凭据，页面收到结果后用它调用 [acknowledgeCommit] */
    suspend fun writeBytes(
        path: String,
        bytes: ByteArray,
        force: Boolean = false,
        expectedTarget: RemoteTargetState? = null,
    ): String = withChannel { ch ->
        // 符号链接编辑：写到真实目标，避免 rename 把链接本身替换成普通文件
        val target = runCatching { ch.realpath(path) }.getOrDefault(path)
        if (expectedTarget != null) {
            verifyTargetState(ch, target, expectedTarget, "目标在保存期间发生变化，已取消保存，请重试")
        }
        val monitor = progressMonitor({ false }) {}
        var stagingDir: String? = null
        var tempPath: String? = null
        try {
            val created = createStagingTemp(ch, target)
            val dir = created.first
            val temp = created.second
            stagingDir = dir
            tempPath = temp
            ch.put(ByteArrayInputStream(bytes), quoteRemotePath(temp), monitor, ChannelSftp.OVERWRITE)
            // 写入后重读目标所有者与权限，保留原有访问语义；提交前再复核，被并发修改则中止
            val latest = lstatOrNull(ch, target)
            if (latest == null) {
                // 仅用户明确确认强制保存时允许重新创建已删除的文件
                if (expectedTarget != null) throw IOException("目标在保存期间发生变化，已取消保存，请重试")
                if (!force) throw IOException("目标文件不存在，已取消保存")
                chmodOrFail(ch, temp, DEFAULT_FILE_PERMS, "无法保留原文件权限，已取消保存")
            } else {
                if (latest.isLink || latest.isDir) throw IOException("目标已变为符号链接或文件夹，已取消保存")
                if (expectedTarget != null) {
                    verifyTargetState(ch, target, expectedTarget, "目标在保存期间发生变化，已取消保存，请重试")
                }
                applyOwnerAndPerms(ch, temp, latest, "无法保留原文件所有者或权限，已取消保存")
            }
            // shortcut: 目标属性/内容指纹复核与 rename 不是原子的比较后替换，两步之间仍可能被并发修改；SFTP 无 CAS 原语
            val beforeCommit = lstatOrNull(ch, target)
            if (beforeCommit?.isLink == true || beforeCommit?.isDir == true) {
                throw IOException("目标已变为符号链接或文件夹，已取消保存")
            }
            if (expectedTarget != null) {
                verifyTargetState(ch, target, expectedTarget, "目标在保存期间发生变化，已取消保存，请重试")
            }
            if (!sameFileState(latest, beforeCommit)) throw IOException("目标在保存期间发生变化，已取消保存，请重试")
            val commitId = markPendingCommitBlocking(target, PENDING_SIDE_REMOTE)
            try {
                ch.rename(quoteRemotePath(temp), quoteRemotePath(target))
            } catch (e: Exception) {
                if (isServerRejection(e)) removePendingCommit(commitId) else LocalStore.clearPendingCommitActive(commitId)
                throw replaceFailure(e)
            }
            // 记录由调用方在收到保存结果后确认；页面销毁或进程中断时保留记录供下次核对
            tempPath = null
            runCatching { ch.rmdir(quoteRemotePath(dir)) }
            stagingDir = null
            commitId
        } catch (e: Exception) {
            val dir = stagingDir
            val temp = tempPath
            if (dir != null && temp != null) cleanupStaging(ch, dir, temp)
            throw e
        }
    }

    suspend fun mkdir(path: String, expectedGeneration: Int? = null) = withChannel(expectedGeneration) { ch ->
        val name = path.substringAfterLast('/')
        val parent = parentRemotePath(path)
        val resolvedParent = runCatching { ch.realpath(parent) }.getOrDefault(parent)
        ch.mkdir(joinRemotePath(resolvedParent, name))
    }

    suspend fun mkdirs(path: String, exclusive: Boolean = false) = withChannel { ch ->
        ensureRemoteDirs(ch, path, exclusive)
    }

    suspend fun createFile(path: String, expectedGeneration: Int? = null) = withChannel(expectedGeneration) { ch ->
        val name = path.substringAfterLast('/')
        val parent = parentRemotePath(path)
        val resolvedParent = runCatching { ch.realpath(parent) }.getOrDefault(parent)
        val target = joinRemotePath(resolvedParent, name)
        if (lstatOrNull(ch, target) != null) throw IOException("已存在同名文件或文件夹：$name")
        val created = createStagingTemp(ch, target)
        val dir = created.first
        val temp = created.second
        try {
            ch.put(ByteArrayInputStream(ByteArray(0)), quoteRemotePath(temp), ChannelSftp.OVERWRITE)
            chmodOrFail(ch, temp, DEFAULT_FILE_PERMS, "无法设置新文件权限，已取消创建")
            val commitId = markPendingCommitBlocking(target, PENDING_SIDE_REMOTE)
            try {
                // hardlink@openssh.com 由服务器执行 link(2)，目标存在时原子失败，不会替换或截断已有文件
                ch.hardlink(quoteRemotePath(temp), quoteRemotePath(target))
            } catch (e: Exception) {
                val rejected = isServerRejection(e)
                if (rejected) removePendingCommit(commitId) else LocalStore.clearPendingCommitActive(commitId)
                if (rejected) {
                    val exists = runCatching { lstatOrNull(ch, target) }.getOrNull() != null
                    if (exists) throw IOException("已存在同名文件或文件夹：$name", e)
                    throw IOException("服务器不支持不覆盖创建文件，已取消", e)
                }
                throw IOException("创建文件结果未知，请核对：$name", e)
            }
            removePendingCommit(commitId)
            val tempRemoved = runCatching { ch.rm(quoteRemotePath(temp)) }.isSuccess
            val dirRemoved = runCatching { ch.rmdir(quoteRemotePath(dir)) }.isSuccess
            if (!tempRemoved || !dirRemoved) {
                throw IOException("文件已创建，但暂存文件未能清理，请手动清理：$temp")
            }
        } catch (e: Exception) {
            cleanupStaging(ch, dir, temp)
            throw e
        }
    }

    suspend fun verifyDirectory(path: String) = withChannel { ch -> requireRemoteDir(ch, path) }

    suspend fun ownerNames(uid: Int, gid: Int): Pair<String?, String?> = withChannel { ch ->
        readIdName(ch, "/etc/passwd", uid) to readIdName(ch, "/etc/group", gid)
    }

    private fun readIdName(ch: ChannelSftp, path: String, id: Int): String? = runCatching {
        val out = ByteArrayOutputStream()
        ch.get(quoteRemotePath(path), out)
        out.toString(Charsets.UTF_8.name()).lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .firstOrNull { line ->
                val parts = line.split(':')
                parts.size > 2 && parts[2].toIntOrNull() == id
            }?.substringBefore(':')
    }.getOrNull()

    suspend fun chmod(path: String, mode: Int, uid: Int? = null, gid: Int? = null, expectedGeneration: Int? = null) = withChannel(expectedGeneration) { ch ->
        if (mode !in 0..0x1FF) throw IOException("无效权限：${mode.toString(8)}")
        val attrs = lstatOrNull(ch, path) ?: throw IOException("文件不存在")
        if (attrs.isLink) throw IOException("不支持修改符号链接权限")
        if (!attrs.isReg) throw IOException("暂不支持修改文件夹或特殊文件权限")
        // 在 0700 暂存目录内创建硬链接固定目标 inode，后续 chown/chgrp/chmod 与回滚都作用于该私有名称
        // shortcut: SFTP v3 无 fd 级 SETSTAT；lstat 与 hardlink 之间仍可能被替换为同属性文件，升级需服务端 fd 级操作
        val created = createStagingTemp(ch, path)
        val dir = created.first
        val pin = created.second
        val commitId = try {
            markPendingCommitBlocking(dir, PENDING_SIDE_REMOTE, note = PENDING_NOTE_PIN)
        } catch (e: Exception) {
            cleanupStaging(ch, dir, pin)
            throw e
        }
        try {
            ch.hardlink(quoteRemotePath(path), quoteRemotePath(pin))
        } catch (e: Exception) {
            val rejected = isServerRejection(e)
            val pinExists = runCatching { lstatOrNull(ch, pin) }.getOrNull() != null
            if (rejected && !pinExists) {
                removePendingCommit(commitId)
                cleanupStaging(ch, dir, pin)
                throw IOException("服务器不支持安全修改权限（无法固定目标对象），已取消", e)
            }
            LocalStore.clearPendingCommitActive(commitId)
            if (pinExists) {
                throw IOException("无法固定目标对象，临时链接可能已存在，请核对并手动删除：$pin（目录：$dir）", e)
            }
            throw IOException("创建权限修改临时链接结果未知，请核对并手动删除：$pin（目录：$dir）", e)
        }
        var failure: Throwable? = null
        var expectedUid = attrs.getUId()
        var expectedGid = attrs.getGId()
        var expectedMode = attrs.permissions and 0xFFF
        try {
            val pinned = lstatOrNull(ch, pin) ?: throw IOException("无法确认目标对象，已取消")
            if (!samePinnedFile(attrs, pinned)) throw IOException("目标在修改权限前发生变化，已取消")
            val originalUid = pinned.getUId()
            val originalGid = pinned.getGId()
            val originalMode = pinned.permissions and 0xFFF
            val targetUid = uid
            val targetGid = gid
            val changeUid = targetUid != null && targetUid != originalUid
            val changeGid = targetGid != null && targetGid != originalGid
            val changeMode = (mode and 0x1FF) != (originalMode and 0x1FF)
            expectedUid = if (changeUid) targetUid ?: originalUid else originalUid
            expectedGid = if (changeGid) targetGid ?: originalGid else originalGid
            expectedMode = if (changeMode) mode else originalMode
            var uidTouched = false
            var gidTouched = false
            var modeTouched = false
            try {
                if (changeUid) {
                    uidTouched = true
                    ch.chown(targetUid ?: originalUid, quoteRemotePath(pin))
                }
                if (changeGid) {
                    gidTouched = true
                    ch.chgrp(targetGid ?: originalGid, quoteRemotePath(pin))
                }
                if (changeMode) {
                    modeTouched = true
                    ch.chmod(mode, quoteRemotePath(pin))
                }
            } catch (e: Exception) {
                if (uidTouched) runCatching { ch.chown(originalUid, quoteRemotePath(pin)) }
                if (gidTouched) runCatching { ch.chgrp(originalGid, quoteRemotePath(pin)) }
                if (modeTouched) runCatching { ch.chmod(originalMode, quoteRemotePath(pin)) }
                val finalAttrs = runCatching { lstatOrNull(ch, pin) }.getOrNull()
                val restored = finalAttrs != null &&
                    finalAttrs.getUId() == originalUid &&
                    finalAttrs.getGId() == originalGid &&
                    (finalAttrs.permissions and 0xFFF) == originalMode
                expectedUid = originalUid
                expectedGid = originalGid
                expectedMode = originalMode
                if (restored) throw IOException("无法修改权限或属主属组，已恢复原状态", e)
                val actual = finalAttrs?.let {
                    "当前 uid=${it.getUId()} gid=${it.getGId()} 权限=${(it.permissions and 0xFFF).toString(8).padStart(4, '0')}"
                } ?: "无法读取当前状态"
                throw IOException("无法修改权限或属主属组，部分修改可能已生效，请重新读取实际状态（$actual）", e)
            }
        } catch (e: Throwable) {
            failure = e
        }
        val current = runCatching { lstatOrNull(ch, pin) }.getOrNull()
        val pinStillOurs = current != null && current.isReg && !current.isLink &&
            current.size == attrs.size && current.mTime == attrs.mTime &&
            current.getUId() == expectedUid && current.getGId() == expectedGid &&
            (current.permissions and 0xFFF) == expectedMode
        val pinRemoved = if (pinStillOurs) runCatching { ch.rm(quoteRemotePath(pin)) }.isSuccess else false
        val dirRemoved = if (pinRemoved) runCatching { ch.rmdir(quoteRemotePath(dir)) }.isSuccess else false
        val cleanupOk = pinRemoved && dirRemoved
        val error = failure
        if (error != null) {
            if (cleanupOk) {
                removePendingCommit(commitId)
                throw error
            }
            LocalStore.clearPendingCommitActive(commitId)
            throw IOException("${error.message}；临时文件未能删除，请核对：$pin（目录：$dir）", error)
        }
        if (!cleanupOk) {
            LocalStore.clearPendingCommitActive(commitId)
            throw IOException("权限已修改，但临时文件未能删除，请核对：$pin（目录：$dir）")
        }
        removePendingCommit(commitId)
    }

    suspend fun rename(oldPath: String, newPath: String, expectedGeneration: Int? = null) = withChannel(expectedGeneration) { ch ->
        val oldAttrs = lstatOrNull(ch, oldPath) ?: throw IOException("文件不存在")
        val newName = newPath.substringAfterLast('/')
        if (oldAttrs.isLink) throw IOException("不支持重命名符号链接：${oldPath.substringAfterLast('/')}")
        if (!oldAttrs.isDir && !oldAttrs.isReg) throw IOException("不支持重命名特殊文件：${oldPath.substringAfterLast('/')}")
        if (lstatOrNull(ch, newPath) != null) throw IOException("已存在同名文件或文件夹：$newName")
        if (oldAttrs.isDir) {
            // 目录无法硬链接：先用 mkdir 原子占位，再 rename 覆盖自己的空目录占位；目标被他人替换时 rename 失败
            val commitId = markPendingCommitBlocking(newPath, PENDING_SIDE_REMOTE)
            try {
                ch.mkdir(newPath)
            } catch (e: Exception) {
                if (isServerRejection(e)) {
                    removePendingCommit(commitId)
                    if (runCatching { lstatOrNull(ch, newPath) }.getOrNull() != null) {
                        throw IOException("已存在同名文件或文件夹：$newName", e)
                    }
                    throw e
                }
                val noted = updatePendingCommitNote(commitId, newPath, PENDING_NOTE_PLACEHOLDER)
                LocalStore.clearPendingCommitActive(commitId)
                val note = if (noted) "" else "；待确认记录说明更新失败，请按新名称核对"
                throw IOException("创建占位目录结果未知，新名称可能已创建，请核对：$newName$note", e)
            }
            val marker = joinRemotePath(newPath, ".lumeterm-placeholder-${randomHex(8)}")
            try {
                ch.put(ByteArrayInputStream(ByteArray(0)), quoteRemotePath(marker), ChannelSftp.OVERWRITE)
            } catch (e: Exception) {
                val noted = updatePendingCommitNote(commitId, newPath, PENDING_NOTE_PLACEHOLDER)
                LocalStore.clearPendingCommitActive(commitId)
                val note = if (noted) "" else "；待确认记录说明更新失败，请按新名称核对"
                throw IOException("无法创建占位标记，已取消重命名，请核对：$newName$note", e)
            }
            if (runCatching { lstatOrNull(ch, marker) }.getOrNull() == null) {
                val noted = updatePendingCommitNote(commitId, newPath, PENDING_NOTE_PLACEHOLDER)
                LocalStore.clearPendingCommitActive(commitId)
                val note = if (noted) "" else "；待确认记录说明更新失败，请按新名称核对"
                throw IOException("占位目录已被替换，已取消重命名：$newName$note")
            }
            try {
                ch.rm(quoteRemotePath(marker))
            } catch (e: Exception) {
                val noted = updatePendingCommitNote(commitId, newPath, PENDING_NOTE_PLACEHOLDER)
                LocalStore.clearPendingCommitActive(commitId)
                val note = if (noted) "" else "；待确认记录说明更新失败，请按新名称核对"
                throw IOException("无法清理占位标记，已取消重命名：$newName$note", e)
            }
            // shortcut: SFTP v3 无原子不替换目录重命名；mkdir 至 rename 之间的同名路径可被替换为空目录，随机标记检查不能证明占位归属，rename 会替换该空目录，升级需服务端原子不替换重命名
            try {
                ch.rename(quoteRemotePath(oldPath), quoteRemotePath(newPath))
            } catch (e: Exception) {
                if (isServerRejection(e)) {
                    // 不自动 rmdir：SFTP v3 无对象身份，无法确认新名称仍是本次占位，保留记录让用户核对并手动删除
                    val noted = updatePendingCommitNote(commitId, newPath, PENDING_NOTE_PLACEHOLDER)
                    LocalStore.clearPendingCommitActive(commitId)
                    val note = if (noted) "" else "；待确认记录说明更新失败，请按新名称核对"
                    throw IOException("重命名被拒绝，新名称占位目录可能仍在，请核对并手动删除：$newName$note", e)
                }
                LocalStore.clearPendingCommitActive(commitId)
                throw IOException("重命名结果未知，新名称可能已创建，请核对：$newName", e)
            }
            removePendingCommit(commitId)
        } else {
            // 文件：hardlink 原子不替换创建新名称；再把旧名称原子移到随机临时名并核对，避免删除并发保存的新版本
            // shortcut: 仅对不超过 1 MiB 的文件在副作用前读取并复核内容指纹；更大文件在修改名称前明确拒绝，避免普通重命名隐式下载整个文件
            if (oldAttrs.size > RENAME_HASH_LIMIT) {
                throw IOException("文件超过 1 MiB，重命名需要内容校验，已取消")
            }
            val oldHash = try {
                hashChannel(ch, oldPath) ?: throw IOException("无法读取文件内容，已取消重命名")
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException("无法读取文件内容，已取消重命名", e)
            }
            // shortcut: SFTP v3 无 renameat2(RENAME_NOREPLACE)，用 hardlink 占新名 + rename 旧名到随机临时名再核对；临时名碰撞窗口极小，升级需服务端原子不替换重命名
            var tempPath: String? = null
            for (i in 0 until 4) {
                val candidate = joinRemotePath(parentRemotePath(oldPath), ".lumeterm-rename-${randomHex(8)}.tmp")
                if (lstatOrNull(ch, candidate) == null) {
                    tempPath = candidate
                    break
                }
            }
            val temp = tempPath ?: throw IOException("无法选择临时名称，已取消重命名")
            val commitId = markPendingCommitBlocking(newPath, PENDING_SIDE_REMOTE, oldPath = oldPath, tempPath = temp)
            try {
                ch.hardlink(quoteRemotePath(oldPath), quoteRemotePath(newPath))
            } catch (e: Exception) {
                val rejected = isServerRejection(e)
                val newExists = runCatching { lstatOrNull(ch, newPath) }.getOrNull() != null
                if (newExists) {
                    LocalStore.clearPendingCommitActive(commitId)
                    throw IOException("已存在同名文件或文件夹：$newName", e)
                }
                if (rejected) removePendingCommit(commitId) else LocalStore.clearPendingCommitActive(commitId)
                if (rejected) throw IOException("服务器不支持不覆盖重命名，已保留原文件", e)
                throw IOException("重命名结果未知，新名称可能已创建，请核对：$newName", e)
            }
            try {
                ch.rename(quoteRemotePath(oldPath), quoteRemotePath(temp))
            } catch (e: Exception) {
                LocalStore.clearPendingCommitActive(commitId)
                if (isServerRejection(e)) {
                    val oldExists = runCatching { lstatOrNull(ch, oldPath) != null }.getOrDefault(false)
                    if (oldExists) {
                        throw IOException("重命名失败，已保留原文件与新名称，请核对：$newName", e)
                    }
                }
                throw IOException("重命名结果未知，新名称可能已创建，请核对：$newName", e)
            }
            val same = try {
                sameRemoteFile(ch, temp, newPath, oldHash)
            } catch (e: Exception) {
                LocalStore.clearPendingCommitActive(commitId)
                throw IOException("重命名结果未知，新名称可能已创建，请核对：$newName", e)
            }
            if (!same) {
                val linked = runCatching { ch.hardlink(quoteRemotePath(temp), quoteRemotePath(oldPath)) }.isSuccess
                LocalStore.clearPendingCommitActive(commitId)
                if (linked) {
                    val removedTemp = runCatching { ch.rm(quoteRemotePath(temp)) }.isSuccess
                    if (removedTemp) {
                        throw IOException("旧名称在重命名期间被修改，已保留新旧两个名称，请核对：$newName")
                    }
                    throw IOException("旧名称在重命名期间被修改，已保留新旧两个名称及临时名称，请核对：$temp 与 $newName")
                }
                throw IOException("旧名称在重命名期间被修改，已保留临时名称，请核对：$temp 与 $newName")
            }
            try {
                ch.rm(quoteRemotePath(temp))
            } catch (e: Exception) {
                LocalStore.clearPendingCommitActive(commitId)
                if (isServerRejection(e)) {
                    throw IOException("重命名已创建新名称，但临时名称未能删除，请核对：$temp 与 $newName", e)
                }
                throw IOException("重命名结果未知，新名称可能已创建，请核对：$newName", e)
            }
            removePendingCommit(commitId)
        }
    }

    suspend fun delete(path: String, expectedGeneration: Int? = null) = withChannel(expectedGeneration) { ch ->
        if (path.isBlank() || path == "/") throw IllegalArgumentException("不能删除根目录")
        deleteRecursive(ch, path)
    }

    /** 返回本次提交凭据，页面收到结果后用它调用 [acknowledgeCommit] */
    suspend fun uploadFile(
        remotePath: String,
        size: Long,
        openInput: () -> InputStream,
        cancelled: () -> Boolean,
        onProgress: (Long) -> Unit,
        overwrite: Boolean = true,
        expectedTarget: RemoteTargetState? = null,
        onWarning: (String) -> Unit = {},
    ): String = withChannel { ch ->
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
        if (overwrite && expectedTarget != null) {
            verifyTargetState(ch, target, expectedTarget, "目标在传输期间发生变化，已取消覆盖，请重试", cancelled = cancelled)
        }
        val monitor = progressMonitor(cancelled, onProgress)
        var stagingDir: String? = null
        var tempPath: String? = null
        var stagingCommitId: String? = null
        var commitAttempted = false
        try {
            val created = createStagingTemp(ch, target)
            val dir = created.first
            val temp = created.second
            stagingDir = dir
            tempPath = temp
            stagingCommitId = markPendingCommitBlocking(dir, PENDING_SIDE_REMOTE, tempPath = temp, note = PENDING_NOTE_STAGING)
            if (cancelled()) throw CancellationException("cancelled")
            openInput().use { input ->
                ch.put(input, quoteRemotePath(temp), monitor, ChannelSftp.OVERWRITE)
            }
            if (cancelled()) throw CancellationException("cancelled")
            // 写入后重读目标所有者与权限，保留原有访问语义；提交前再复核，被并发修改则中止
            val latest = lstatOrNull(ch, target)
            if (latest?.isLink == true) throw IOException("目标是符号链接，已拒绝覆盖：$name")
            if (latest?.isDir == true) throw IOException("已存在同名文件夹：$name")
            if (!overwrite && latest != null) throw IOException("目标在传输期间被创建，已取消覆盖：$name")
            if (overwrite && expectedTarget != null) {
                verifyTargetState(ch, target, expectedTarget, "目标在传输期间发生变化，已取消覆盖，请重试", checkHash = false, cancelled = cancelled)
            }
            if (latest != null) {
                applyOwnerAndPerms(ch, temp, latest, "无法保留原文件所有者或权限，已取消上传")
            } else {
                chmodOrFail(ch, temp, DEFAULT_FILE_PERMS, "无法保留原文件权限，已取消上传")
            }
            if (cancelled()) throw CancellationException("cancelled")
            // shortcut: 目标属性/内容指纹复核与 rename 不是原子的比较后替换，两步之间仍可能被并发修改；SFTP 无 CAS 原语
            val beforeCommit = lstatOrNull(ch, target)
            if (beforeCommit?.isLink == true) throw IOException("目标是符号链接，已拒绝覆盖：$name")
            if (beforeCommit?.isDir == true) throw IOException("已存在同名文件夹：$name")
            if (!overwrite && beforeCommit != null) throw IOException("目标在传输期间被创建，已取消覆盖：$name")
            if (overwrite && expectedTarget != null) {
                verifyTargetState(ch, target, expectedTarget, "目标在传输期间发生变化，已取消覆盖，请重试", cancelled = cancelled)
            }
            if (!sameFileState(latest, beforeCommit)) {
                throw IOException("目标在传输期间发生变化，已取消上传，请重试")
            }
            if (cancelled()) throw CancellationException("cancelled")
            val commitId = markPendingCommitBlocking(target, PENDING_SIDE_REMOTE)
            if (cancelled()) {
                removePendingCommit(commitId)
                throw CancellationException("cancelled")
            }
            commitAttempted = true
            try {
                if (overwrite) {
                    ch.rename(quoteRemotePath(temp), quoteRemotePath(target))
                } else {
                    // 禁止覆盖：hardlink@openssh.com 由服务器执行 link(2)，目标存在时原子失败，不会替换目标
                    ch.hardlink(quoteRemotePath(temp), quoteRemotePath(target))
                }
            } catch (e: Exception) {
                val rejected = isServerRejection(e)
                if (rejected) removePendingCommit(commitId) else LocalStore.clearPendingCommitActive(commitId)
                if (!overwrite && rejected) {
                    val targetExists = runCatching { lstatOrNull(ch, target) }.getOrNull() != null
                    if (targetExists) throw IOException("目标在传输期间被创建，已取消覆盖：$name", e)
                    throw IOException("服务器无法保证不覆盖提交，已保留原文件", e)
                }
                throw replaceFailure(e)
            }
            // 已知成功：在同一不可取消段内确认记录，避免调用方恢复时被取消而留下误报
            removePendingCommit(commitId)
            val cleaned = cleanupStaging(ch, dir, temp)
            val stagingId = stagingCommitId
            if (cleaned) {
                stagingId?.let {
                    if (!removePendingCommit(it) && !removePendingCommit(it)) {
                        onWarning(text(R.string.sftp_commit_record_clear_failed))
                    }
                }
            } else {
                stagingId?.let { LocalStore.clearPendingCommitActive(it) }
                onWarning("已上传，但暂存文件未能删除，请手动清理：$temp（目录：$dir）")
            }
            stagingCommitId = null
            stagingDir = null
            tempPath = null
            commitId
        } catch (e: Exception) {
            val dir = stagingDir
            val temp = tempPath
            var leftover: String? = null
            if (dir != null && temp != null) {
                val cleaned = cleanupStaging(ch, dir, temp)
                val stagingId = stagingCommitId
                if (stagingId != null) {
                    if (cleaned) {
                        if (!removePendingCommit(stagingId) && !removePendingCommit(stagingId)) {
                            onWarning(text(R.string.sftp_commit_record_clear_failed))
                        }
                    } else {
                        LocalStore.clearPendingCommitActive(stagingId)
                    }
                }
                if (!cleaned) leftover = "暂存文件未能清理，请核对：$temp（目录：$dir）"
            }
            // 提交已发出后即使收到取消请求，也必须把结果（成功/未知/失败）交给调用方，不能改抛取消
            if (cancelled() && !commitAttempted) {
                if (leftover != null) onWarning(leftover)
                throw CancellationException("cancelled")
            }
            if (leftover != null && e is IOException) throw IOException("${e.message}；$leftover", e)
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

    private fun lstatOrNull(ch: ChannelSftp, path: String): SftpATTRS? = try {
        ch.lstat(quoteRemotePath(path))
    } catch (e: SftpException) {
        if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
    }

    /** 先建 0700 暂存目录再在其中写随机名数据文件，避免内容在设置权限前被其他用户读取或抢占固定文件名 */
    private fun createStagingTemp(ch: ChannelSftp, targetPath: String): Pair<String, String> {
        val stagingDir = stagingDirName(targetPath, System.nanoTime(), randomHex(8))
        ch.mkdir(stagingDir)
        try {
            chmodOrFail(ch, stagingDir, STAGING_DIR_PERMS, "无法设置暂存目录权限，已取消操作")
        } catch (e: Exception) {
            runCatching { ch.rmdir(quoteRemotePath(stagingDir)) }
            throw e
        }
        return stagingDir to joinRemotePath(stagingDir, "d${randomHex(8)}")
    }

    private fun cleanupStaging(ch: ChannelSftp, stagingDir: String, tempPath: String): Boolean {
        val tempGone = runCatching { ch.rm(quoteRemotePath(tempPath)) }.isSuccess ||
            runCatching { lstatOrNull(ch, tempPath) == null }.getOrDefault(false)
        val dirGone = runCatching { ch.rmdir(quoteRemotePath(stagingDir)) }.isSuccess ||
            runCatching { lstatOrNull(ch, stagingDir) == null }.getOrDefault(false)
        return tempGone && dirGone
    }

    private fun chmodOrFail(ch: ChannelSftp, path: String, perms: Int, message: String) {
        try {
            ch.chmod(perms, quoteRemotePath(path))
        } catch (e: Exception) {
            throw IOException(message, e)
        }
    }

    private fun ensureRemoteDirs(ch: ChannelSftp, path: String, exclusive: Boolean) {
        val name = path.substringAfterLast('/')
        if (name.isEmpty()) return
        val parent = parentRemotePath(path)
        val resolvedParent = runCatching { ch.realpath(parent) }.getOrDefault(parent)
        if (lstatOrNull(ch, resolvedParent) == null) ensureRemoteDirs(ch, resolvedParent, exclusive = false)
        val target = joinRemotePath(resolvedParent, name)
        val attrs = lstatOrNull(ch, target)
        when {
            attrs == null -> try {
                ch.mkdir(target)
            } catch (e: SftpException) {
                if (lstatOrNull(ch, target) != null) {
                    throw IOException("目标文件夹在传输期间被创建，已取消覆盖：$name", e)
                }
                throw e
            }
            attrs.isLink -> throw IOException("目标文件夹是符号链接，已拒绝写入：$name")
            !attrs.isDir -> throw IOException("已存在同名文件：$name")
            exclusive -> throw IOException("目标文件夹在传输期间被创建，已取消覆盖：$name")
        }
    }

    suspend fun markPendingCommit(target: String, side: String = PENDING_SIDE_LOCAL): String =
        withContext(Dispatchers.IO) { markPendingCommitBlocking(target, side) }

    suspend fun acknowledgeCommit(commitId: String): Boolean = withContext(Dispatchers.IO) {
        // 落盘失败时立即重试一次；仍失败由调用方警告，并在下次启动核对时再次清理
        removePendingCommit(commitId) || removePendingCommit(commitId)
    }

    private fun markPendingCommitBlocking(
        target: String,
        side: String,
        oldPath: String = "",
        tempPath: String = "",
        note: String = "",
    ): String {
        val identity = if (side == PENDING_SIDE_LOCAL) PENDING_LOCAL_IDENTITY else activeRemoteIdentity ?: remotePendingIdentity
        val id = UUID.randomUUID().toString()
        // 先标记活动再持久化：新页面在记录落盘后、标记前确认时不会误删尚未完成的提交记录
        LocalStore.markPendingCommitActive(id)
        val saved = runCatching {
            store.addPendingCommit(identity, PendingCommit(id, side, target, oldPath, tempPath, note))
        }.getOrDefault(false)
        if (!saved) {
            LocalStore.clearPendingCommitActive(id)
            runCatching { store.removePendingCommit(identity, id) }
            throw IOException("无法记录待确认提交，已取消操作")
        }
        pendingCommitIdentities[id] = identity
        return id
    }

    private fun updatePendingCommit(
        commitId: String,
        target: String,
        oldPath: String = "",
        tempPath: String = "",
        note: String = "",
    ): Boolean = runCatching {
        val identity = pendingCommitIdentities[commitId] ?: remotePendingIdentity
        store.updatePendingCommit(
            identity,
            PendingCommit(commitId, PENDING_SIDE_REMOTE, target, oldPath, tempPath, note),
        )
    }.getOrDefault(false)

    private fun updatePendingCommitNote(commitId: String, target: String, note: String): Boolean =
        updatePendingCommit(commitId, target, note = note)

    private fun removePendingCommit(commitId: String): Boolean {
        val recorded = pendingCommitIdentities[commitId]
        val local = runCatching { store.removePendingCommit(PENDING_LOCAL_IDENTITY, commitId) }.getOrDefault(false)
        val remote = runCatching { store.removePendingCommit(remotePendingIdentity, commitId) }.getOrDefault(false)
        val recordedRemoved = recorded?.let { runCatching { store.removePendingCommit(it, commitId) }.getOrDefault(false) } ?: true
        if (recorded != null && recordedRemoved) pendingCommitIdentities.remove(commitId, recorded)
        return local && remote && recordedRemoved
    }

    /** 提交前把暂存文件的所有者、所属组与权限恢复为目标文件的值；仅修改不一致的字段，任一步失败都中止提交 */
    private fun applyOwnerAndPerms(ch: ChannelSftp, temp: String, attrs: SftpATTRS, message: String) {
        try {
            val current = lstatOrNull(ch, temp) ?: throw IOException("暂存文件不存在")
            if (current.getUId() != attrs.getUId()) ch.chown(attrs.getUId(), quoteRemotePath(temp))
            if (current.getGId() != attrs.getGId()) ch.chgrp(attrs.getGId(), quoteRemotePath(temp))
            ch.chmod(attrs.permissions, quoteRemotePath(temp))
        } catch (e: Exception) {
            throw IOException(message, e)
        }
    }

    private fun samePinnedFile(a: SftpATTRS, b: SftpATTRS): Boolean =
        a.isReg && b.isReg && !a.isLink && !b.isLink &&
            a.size == b.size && a.mTime == b.mTime &&
            a.permissions == b.permissions && a.getUId() == b.getUId() && a.getGId() == b.getGId()

    private fun sameFileState(a: SftpATTRS?, b: SftpATTRS?): Boolean {
        if (a == null || b == null) return a == null && b == null
        return a.permissions == b.permissions && a.getUId() == b.getUId() && a.getGId() == b.getGId()
    }

    /** SFTP v3 属性无 inode：比较属性，小文件再比较内容指纹，确认两个名称仍指向同一版本 */
    private fun sameRemoteFile(ch: ChannelSftp, a: String, b: String, expectedHash: String): Boolean {
        val attrsA = lstatOrNull(ch, a) ?: return false
        val attrsB = lstatOrNull(ch, b) ?: return false
        if (!attrsA.isReg || !attrsB.isReg || attrsA.isLink || attrsB.isLink || attrsA.isDir || attrsB.isDir) return false
        if (attrsA.size != attrsB.size || attrsA.mTime != attrsB.mTime ||
            attrsA.permissions != attrsB.permissions || attrsA.getUId() != attrsB.getUId() || attrsA.getGId() != attrsB.getGId()
        ) {
            return false
        }
        val hashA = runCatching { hashChannel(ch, a) }.getOrNull() ?: return false
        val hashB = runCatching { hashChannel(ch, b) }.getOrNull() ?: return false
        return hashA == expectedHash && hashB == expectedHash
    }

    private fun deleteRecursive(ch: ChannelSftp, path: String) {
        val attrs = ch.lstat(quoteRemotePath(path))
        when {
            attrs.isLink -> ch.rm(quoteRemotePath(path))
            attrs.isDir -> {
                // shortcut: SFTP 没有目录句柄相对删除，只能在列举后和删除每个子项前重新 lstat；SFTP v3 属性无 inode，只能检测链接/非目录替换
                @Suppress("UNCHECKED_CAST")
                val children = ch.ls(quoteRemotePath(path)) as Vector<ChannelSftp.LsEntry>
                requireRemoteDir(ch, path)
                for (entry in children) {
                    if (entry.filename == "." || entry.filename == "..") continue
                    requireRemoteDir(ch, path)
                    deleteRecursive(ch, joinRemotePath(path, entry.filename))
                }
                ch.rmdir(quoteRemotePath(path))
            }
            else -> ch.rm(quoteRemotePath(path))
        }
    }

    /** shortcut: SFTP v3 属性不含 inode，只能检测目录被替换为链接或非目录，无法识别同名普通目录替换 */
    private fun requireRemoteDir(ch: ChannelSftp, path: String) {
        val attrs = ch.lstat(quoteRemotePath(path))
        if (attrs.isLink || !attrs.isDir) {
            throw IOException("目录在操作过程中发生变化，已中止：${path.substringAfterLast('/')}")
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

/** 待确认提交按原 SSH 主机、端口、账号与主机密钥归属，不随可编辑的连接配置 ID 或服务端换机变化 */
internal fun pendingCommitIdentity(conn: Connection, hostKeyId: String?): String {
    val base = "${conn.host}:${conn.port}:${conn.username}"
    return if (hostKeyId.isNullOrBlank()) base else "$base|$hostKeyId"
}

private fun hostKeyId(session: Session): String? = runCatching {
    val key = session.hostKey?.key ?: return@runCatching null
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
    digest.joinToString("") { String.format(Locale.US, "%02x", it) }
}.getOrNull()

internal fun joinRemotePath(dir: String, name: String): String {
    if (dir.isEmpty() || dir == "/") return "/$name"
    return dir.trimEnd('/') + "/" + name
}

private val stagingRandom = SecureRandom()

private fun randomHex(byteCount: Int): String {
    val bytes = ByteArray(byteCount)
    stagingRandom.nextBytes(bytes)
    return bytes.joinToString("") { String.format(Locale.US, "%02x", it) }
}

/** 暂存目录放在目标父目录下，固定短名，避免目标基名接近 255 字节时 mkdir 失败 */
internal fun stagingDirName(targetPath: String, nanoTime: Long, randomHex: String): String =
    joinRemotePath(parentRemotePath(targetPath), ".lumeterm-$nanoTime-$randomHex.tmpdir")

/** JSch 的 ls/stat/lstat/rename/rm/rmdir/chmod/put 会把路径当通配符并去掉反斜杠转义，字面路径需先转义 */
internal fun quoteRemotePath(path: String): String = buildString(path.length) {
    for (c in path) {
        if (c == '\\' || c == '*' || c == '?') append('\\')
        append(c)
    }
}

/** 服务器明确拒绝（收到非空状态消息且无底层 cause），区别于连接中断/异常响应 */
internal fun isServerRejection(e: Exception): Boolean {
    val message = e.message.orEmpty().trim()
    return e is SftpException &&
        e.cause == null &&
        message.isNotEmpty() &&
        !message.contains("not connected", ignoreCase = true) &&
        !message.contains("channel is down", ignoreCase = true) &&
        !message.contains("session is down", ignoreCase = true)
}

class ReplaceResultUnknownException(message: String, cause: Throwable) : IOException(message, cause)

/** 区分服务器明确拒绝 rename（原文件保留）与连接中断/异常响应（替换结果未知） */
internal fun replaceFailure(e: Exception): IOException =
    if (isServerRejection(e)) {
        IOException("服务器不支持原子替换，已保留原文件", e)
    } else {
        ReplaceResultUnknownException("替换结果未知：连接中断或服务器响应异常，请重新连接后核对文件内容", e)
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
