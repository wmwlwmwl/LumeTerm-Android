package com.wmwlwmwl.lumeterm

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/** 目标可能已创建但内容未确认完整，需要保留待确认记录供用户核对 */
class PartialCommitException(message: String, cause: Throwable) : IOException(message, cause)

/** 临时文件在提交前被替换，不能按路径删除或提交 */
class TempReplacedException(message: String) : IOException(message)

class TempOutput(
    val file: File,
    val stream: OutputStream,
    val fileKey: Any,
    private val pin: FileDescriptor? = null,
) : Closeable {
    override fun close() {
        runCatching { stream.close() }
        pin?.let { runCatching { Os.close(it) } }
    }

    fun setMode(mode: Int) {
        pin?.let { Os.fchmod(it, mode) }
    }
}

/** 用户确认覆盖或保存时本地目标的属性快照；提交前复核目标仍是同一文件且权限未变 */
data class LocalTargetState(
    val fileKey: Any?,
    val size: Long,
    val modifiedAt: Long,
    val mode: Int?,
)

private data class FileIdentity(val dev: Long, val ino: Long)

private val isAndroidRuntime: Boolean =
    System.getProperty("java.vm.name")?.contains("Dalvik", ignoreCase = true) == true ||
        System.getProperty("java.vendor")?.contains("Android", ignoreCase = true) == true

/** 直接读 fd 的输入流，配合目录 fd 相对打开，避免按路径跟随被替换的祖先目录 */
private class FdInputStream(private val fd: FileDescriptor) : InputStream() {
    private var closed = false

    override fun read(): Int {
        val b = ByteArray(1)
        val count = read(b, 0, 1)
        return if (count < 0) -1 else b[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed) throw IOException("流已关闭")
        if (len == 0) return 0
        while (true) {
            try {
                val count = Os.read(fd, b, off, len)
                return if (count == 0) -1 else count
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                throw IOException("读取文件失败", e)
            } catch (e: InterruptedIOException) {
                continue
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            Os.close(fd)
        } catch (e: ErrnoException) {
            throw IOException("关闭文件失败", e)
        }
    }
}

/** 直接写 fd 的输出流，配合 fstat 取得的文件身份，避免按路径重新打开或读取身份 */
private class FdOutputStream(private val fd: FileDescriptor) : OutputStream() {
    private var closed = false

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (closed) throw IOException("流已关闭")
        var offset = off
        var remaining = len
        while (remaining > 0) {
            val written = try {
                Os.write(fd, b, offset, remaining)
            } catch (e: ErrnoException) {
                throw IOException("写入临时文件失败", e)
            } catch (e: InterruptedIOException) {
                continue
            }
            if (written <= 0) throw IOException("写入临时文件失败")
            offset += written
            remaining -= written
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            Os.close(fd)
        } catch (e: ErrnoException) {
            throw IOException("关闭临时文件失败", e)
        }
    }
}

data class LocalEntry(
    val path: String,
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val modifiedAt: Long,
    val isLink: Boolean = false,
    val fileKey: Any? = null,
)

object LocalFileTree {
    fun list(dir: File): List<LocalEntry> {
        if (Files.isSymbolicLink(dir.toPath())) throw IOException("不支持符号链接目录：${dir.name}")
        val children = dir.listFiles() ?: throw IOException("无法读取目录：${dir.absolutePath}")
        return sortLocalEntries(
            children.map { file ->
                LocalEntry(
                    path = file.absolutePath,
                    name = file.name,
                    isDir = file.isDirectory,
                    size = if (file.isFile) file.length() else 0L,
                    modifiedAt = file.lastModified(),
                    isLink = Files.isSymbolicLink(file.toPath()),
                    fileKey = fileIdentity(file),
                )
            },
        )
    }

    fun findChild(dir: File, name: String): File? = File(dir, requireSafeChildName(name)).takeIf { it.exists() }

    fun mkdir(dir: File, name: String): File {
        val target = File(dir, requireSafeChildName(name))
        if (target.exists()) throw IOException("已存在同名文件或文件夹")
        if (!target.mkdir()) throw IOException("创建文件夹失败：$name")
        return target
    }

    fun ensureDir(dir: File, name: String, exclusive: Boolean = false): File {
        val target = File(dir, requireSafeChildName(name))
        if (target.exists()) {
            if (Files.isSymbolicLink(target.toPath())) throw IOException("目标文件夹是符号链接，已拒绝写入：$name")
            if (!target.isDirectory) throw IOException("已存在同名文件：$name")
            if (exclusive) throw IOException("目标文件夹在传输期间被创建，已取消覆盖：$name")
            return target
        }
        if (!target.mkdir()) {
            if (exclusive && Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("目标文件夹在传输期间被创建，已取消覆盖：$name")
            }
            throw IOException("创建文件夹失败：$name")
        }
        return target
    }

    fun rename(file: File, newName: String): File {
        val parent = file.parentFile ?: throw IOException("无法重命名该目录")
        val target = File(parent, requireSafeChildName(newName))
        if (target.exists()) throw IOException("已存在同名文件或文件夹")
        if (!file.renameTo(target)) throw IOException("重命名失败")
        return target
    }

    fun delete(file: File) {
        if (Files.isSymbolicLink(file.toPath())) {
            if (!file.delete()) throw IOException("删除失败")
            return
        }
        if (file.isDirectory) {
            // shortcut: Java NIO 没有目录句柄相对删除，只能在列举后和删除每个子项前用 NOFOLLOW 属性与 fileKey 复核目录身份
            val key = directoryKey(file)
            val children = file.listFiles() ?: throw IOException("无法读取目录：${file.absolutePath}")
            requireSameDirectory(file, key)
            for (child in children) {
                requireSameDirectory(file, key)
                delete(child)
            }
        }
        if (!file.delete()) throw IOException("删除失败")
    }

    internal fun directoryKey(dir: File): Any? {
        if (isAndroidRuntime) {
            val stat = try {
                Os.lstat(dir.path)
            } catch (e: ErrnoException) {
                throw IOException("目录在操作过程中发生变化，已中止：${dir.name}", e)
            }
            if ((stat.st_mode and OsConstants.S_IFMT) != OsConstants.S_IFDIR) {
                throw IOException("目录在操作过程中发生变化，已中止：${dir.name}")
            }
            return FileIdentity(stat.st_dev, stat.st_ino)
        }
        val attrs = readDirAttributes(dir)
        if (attrs.isSymbolicLink || !attrs.isDirectory) throw IOException("目录在操作过程中发生变化，已中止：${dir.name}")
        return attrs.fileKey()
    }

    internal fun requireSameDirectory(dir: File, expectedKey: Any?) {
        if (isAndroidRuntime) {
            val stat = try {
                Os.lstat(dir.path)
            } catch (e: ErrnoException) {
                throw IOException("目录在操作过程中发生变化，已中止：${dir.name}", e)
            }
            if ((stat.st_mode and OsConstants.S_IFMT) != OsConstants.S_IFDIR) {
                throw IOException("目录在操作过程中发生变化，已中止：${dir.name}")
            }
            if (expectedKey != null && expectedKey != FileIdentity(stat.st_dev, stat.st_ino)) {
                throw IOException("目录在操作过程中发生变化，已中止：${dir.name}")
            }
            return
        }
        val attrs = readDirAttributes(dir)
        if (attrs.isSymbolicLink || !attrs.isDirectory) throw IOException("目录在操作过程中发生变化，已中止：${dir.name}")
        if (expectedKey != null && attrs.fileKey() != expectedKey) {
            throw IOException("目录在操作过程中发生变化，已中止：${dir.name}")
        }
    }

    private fun readDirAttributes(dir: File): BasicFileAttributes = try {
        Files.readAttributes(dir.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (e: IOException) {
        throw IOException("目录在操作过程中发生变化，已中止：${dir.name}", e)
    }

    private fun fileIdentity(file: File): Any? =
        if (isAndroidRuntime) {
            runCatching { Os.lstat(file.path) }.getOrNull()?.let { FileIdentity(it.st_dev, it.st_ino) }
        } else {
            runCatching {
                Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
            }.getOrNull()
        }

    /**
     * 打开目录句柄。Android 上用 O_NOFOLLOW 打开目录 fd 并核对 dev/ino，子项通过 /proc/self/fd/<fd>/<name>
     * 相对打开并再次核对身份，祖先目录被替换为符号链接也不会读取未选择目录的内容。
     * shortcut: android.system.Os 未暴露 openat，只能经 /proc/self/fd 路径相对打开；JVM 单测环境退回按路径复核
     */
    fun openDir(dir: File, expectedKey: Any? = null): LocalDirHandle {
        if (isAndroidRuntime) {
            if (expectedKey == null) throw IOException("无法确认目录身份，已中止：${dir.name}")
            val fd = try {
                Os.open(dir.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
            } catch (e: ErrnoException) {
                throw IOException("无法打开目录：${dir.name}", e)
            }
            val stat = try {
                Os.fstat(fd)
            } catch (e: ErrnoException) {
                runCatching { Os.close(fd) }
                throw IOException("无法打开目录：${dir.name}", e)
            }
            if ((stat.st_mode and OsConstants.S_IFMT) != OsConstants.S_IFDIR) {
                runCatching { Os.close(fd) }
                throw IOException("目录在操作过程中发生变化，已中止：${dir.name}")
            }
            if (expectedKey != FileIdentity(stat.st_dev, stat.st_ino)) {
                runCatching { Os.close(fd) }
                throw IOException("目录在操作过程中发生变化，已中止：${dir.name}")
            }
            val pfd = try {
                ParcelFileDescriptor.dup(fd)
            } catch (e: IOException) {
                runCatching { Os.close(fd) }
                throw IOException("无法打开目录：${dir.name}", e)
            }
            runCatching { Os.close(fd) }
            return LocalDirHandle(dir, pfd, expectedKey)
        }
        requireSameDirectory(dir, expectedKey)
        return LocalDirHandle(dir, null, expectedKey)
    }

    fun openInput(file: File): InputStream =
        Files.newInputStream(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)

    fun createTempOutput(dir: File, name: String): File {
        val target = File(dir, requireSafeChildName(name))
        if (Files.isSymbolicLink(target.toPath())) throw IOException("目标是符号链接，已拒绝覆盖：$name")
        if (target.exists() && target.isDirectory) throw IOException("已存在同名文件夹：$name")
        return File.createTempFile(".$name.", ".lumeterm.tmp", dir)
    }

    /**
     * 以 O_EXCL + NOFOLLOW 创建并打开临时文件，返回的流绑定本次创建的文件，不按路径重新打开。
     * Android 上用打开 fd 的 fstat 身份并保留一个 dup fd 钉住 inode，提交前按路径 lstat 复核；
     * JVM 单测环境退回按路径读取 fileKey（仅测试用）。
     */
    fun openTempOutput(dir: File, name: String): TempOutput {
        val target = File(dir, requireSafeChildName(name))
        if (Files.isSymbolicLink(target.toPath())) throw IOException("目标是符号链接，已拒绝覆盖：$name")
        if (target.exists() && target.isDirectory) throw IOException("已存在同名文件夹：$name")
        val temp = File(dir, ".lumeterm-${System.nanoTime()}-${UUID.randomUUID().toString().replace("-", "")}.tmp")
        if (isAndroidRuntime) {
            val fd = try {
                Os.open(
                    temp.path,
                    OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or
                        OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC,
                    OsConstants.S_IRUSR or OsConstants.S_IWUSR,
                )
            } catch (e: ErrnoException) {
                throw IOException("无法创建临时文件：$name", e)
            }
            val pin = try {
                Os.dup(fd)
            } catch (e: ErrnoException) {
                runCatching { Os.close(fd) }
                throw IOException("无法读取临时文件身份：$name，已保留临时文件请核对：${temp.name}", e)
            }
            val stat = try {
                Os.fstat(pin)
            } catch (e: ErrnoException) {
                runCatching { Os.close(fd) }
                runCatching { Os.close(pin) }
                throw IOException("无法读取临时文件身份：$name，已保留临时文件请核对：${temp.name}", e)
            }
            return TempOutput(temp, FdOutputStream(fd), FileIdentity(stat.st_dev, stat.st_ino), pin)
        }
        val out = Files.newOutputStream(
            temp.toPath(),
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        )
        val key = try {
            Files.readAttributes(temp.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
                ?: throw IOException("无法获取临时文件身份：$name")
        } catch (e: IOException) {
            runCatching { out.close() }
            throw IOException("无法读取临时文件身份：$name，已保留临时文件请核对：${temp.name}", e)
        }
        return TempOutput(temp, out, key)
    }

    private fun tempKeyOf(temp: File): Any? =
        if (isAndroidRuntime) {
            runCatching { Os.lstat(temp.path) }.getOrNull()
                ?.takeIf { (it.st_mode and OsConstants.S_IFMT) == OsConstants.S_IFREG }
                ?.let { FileIdentity(it.st_dev, it.st_ino) }
        } else {
            runCatching {
                Files.readAttributes(temp.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
            }.getOrNull()
        }

    /**
     * 仅在临时文件仍是本次创建的对象时按路径删除；身份不一致或无法确认时保留。
     * shortcut: 身份核对与删除之间仍有极小窗口，彻底消除需目录句柄相对删除（unlinkat）等平台能力
     */
    fun deleteTempIfOwned(temp: File, expectedKey: Any?): Boolean {
        if (expectedKey == null) return false
        if (tempKeyOf(temp) != expectedKey) return false
        return temp.delete()
    }

    private fun deleteTemp(temp: File, expectedKey: Any?) {
        if (expectedKey == null) temp.delete() else deleteTempIfOwned(temp, expectedKey)
    }

    /** 读取已有普通文件的权限位；不支持或读取失败返回 null */
    fun fileMode(file: File): Int? =
        if (isAndroidRuntime) {
            runCatching { Os.stat(file.path) }.getOrNull()
                ?.takeIf { (it.st_mode and OsConstants.S_IFMT) == OsConstants.S_IFREG }
                ?.let { it.st_mode and 0x1FF }
        } else {
            null
        }

    /** 读取已有普通文件的状态快照；不存在、符号链接（未要求跟随）或目录返回 null */
    fun targetState(file: File, followLinks: Boolean = false): LocalTargetState? {
        val path = if (followLinks && Files.isSymbolicLink(file.toPath())) {
            runCatching { file.toPath().toRealPath().toFile() }.getOrNull() ?: return null
        } else {
            file
        }
        if (isAndroidRuntime) {
            val stat = runCatching { Os.lstat(path.path) }.getOrNull() ?: return null
            if ((stat.st_mode and OsConstants.S_IFMT) != OsConstants.S_IFREG) return null
            return LocalTargetState(
                fileKey = FileIdentity(stat.st_dev, stat.st_ino),
                size = stat.st_size,
                modifiedAt = stat.st_mtime * 1000L,
                mode = stat.st_mode and 0x1FF,
            )
        }
        val attrs = try {
            Files.readAttributes(path.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (e: IOException) {
            return null
        }
        if (attrs.isSymbolicLink || !attrs.isRegularFile) return null
        return LocalTargetState(attrs.fileKey(), attrs.size(), attrs.lastModifiedTime().toMillis(), fileMode(path))
    }

    /** 尽力把临时文件权限恢复为原文件权限；失败时保留临时文件当前权限 */
    fun applyTempMode(output: TempOutput, mode: Int?) {
        if (mode == null) return
        runCatching { output.setMode(mode) }
    }

    fun commitTemp(
        temp: File,
        target: File,
        overwrite: Boolean = true,
        expectedKey: Any? = null,
        expectedTarget: LocalTargetState? = null,
        changedMessage: String = "目标在传输期间发生变化，已取消覆盖，请重试",
    ) {
        val parent = target.parentFile ?: throw IOException("无法写入该目录")
        requireSafeChildName(target.name)
        if (temp.parentFile?.canonicalFile != parent.canonicalFile) throw IOException("临时文件位置不正确")
        if (Files.isSymbolicLink(temp.toPath()) || !Files.isRegularFile(temp.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw TempReplacedException("临时文件已被替换，已取消提交")
        }
        if (expectedKey != null && tempKeyOf(temp) != expectedKey) {
            throw TempReplacedException("临时文件已被替换，已取消提交")
        }
        if (Files.isSymbolicLink(target.toPath())) throw IOException("目标是符号链接，已拒绝覆盖：${target.name}")
        if (target.exists() && target.isDirectory) throw IOException("已存在同名文件夹：${target.name}")
        if (!overwrite) {
            commitNoReplace(temp, target, expectedKey)
            return
        }
        if (expectedTarget == null) {
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                deleteTemp(temp, expectedKey)
                throw IOException("无法替换文件，已保留原文件", e)
            }
            return
        }
        commitConditionalReplace(temp, target, expectedKey, expectedTarget, changedMessage)
    }

    /**
     * 平台没有 renameat2 条件替换：先把目标原子移到随机备份名并核对仍是预期版本，再以不替换方式提交新文件。
     * 目标在提交期间被并发替换时不会覆盖继任对象，而是保留备份并报告冲突。
     * shortcut: 目标名在备份与提交之间短暂缺失；备份清理失败会留下隐藏备份文件；升级需 renameat2(RENAME_EXCHANGE) 等原子条件替换
     */
    private fun commitConditionalReplace(
        temp: File,
        target: File,
        expectedKey: Any?,
        expectedTarget: LocalTargetState,
        changedMessage: String,
    ) {
        if (targetState(target) != expectedTarget) throw IOException(changedMessage)
        val parent = target.parentFile ?: throw IOException("无法写入该目录")
        val backup = File(parent, ".lumeterm-${System.nanoTime()}-${UUID.randomUUID().toString().replace("-", "")}.bak")
        try {
            Files.move(target.toPath(), backup.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            if (targetState(target) != expectedTarget) throw IOException(changedMessage, e)
            throw IOException("无法替换文件，已保留原文件", e)
        }
        if (targetState(backup) != expectedTarget) {
            if (!restoreBackup(backup, target)) {
                throw IOException("目标在提交期间发生变化，已保留原文件与备份，请核对：${backup.name}")
            }
            throw IOException(changedMessage)
        }
        try {
            commitNoReplace(temp, target, expectedKey, keepTempOnConflict = true)
        } catch (e: PartialCommitException) {
            throw PartialCommitException("${e.message}；原文件备份：${backup.name}", e)
        } catch (e: Exception) {
            if (!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                if (!restoreBackup(backup, target)) {
                    throw IOException("无法替换文件，已保留原文件与备份，请核对：${backup.name}", e)
                }
                throw e
            }
            throw IOException("目标在提交期间被创建，已保留原文件备份，请核对：${backup.name}", e)
        }
        if (expectedTarget.fileKey != null) {
            runCatching { deleteTempIfOwned(backup, expectedTarget.fileKey) }
        } else {
            runCatching { Files.deleteIfExists(backup.toPath()) }
        }
    }

    private fun restoreBackup(backup: File, target: File): Boolean {
        if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        return runCatching {
            Files.move(backup.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }.isSuccess
    }

    /** 原子不替换提交：优先硬链接（link(2) 目标存在即 EEXIST），不支持硬链接的存储退回 CREATE_NEW 独占创建后复制 */
    private fun commitNoReplace(temp: File, target: File, expectedKey: Any?, keepTempOnConflict: Boolean = false) {
        val targetPath = target.toPath()
        try {
            Files.createLink(targetPath, temp.toPath())
            deleteTemp(temp, expectedKey)
            return
        } catch (e: FileAlreadyExistsException) {
            if (!keepTempOnConflict) deleteTemp(temp, expectedKey)
            throw IOException("目标在传输期间被创建，已取消覆盖：${target.name}", e)
        } catch (e: UnsupportedOperationException) {
            // 存储不支持硬链接，走独占创建
        } catch (e: IOException) {
            if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                if (!keepTempOnConflict) deleteTemp(temp, expectedKey)
                throw IOException("目标在传输期间被创建，已取消覆盖：${target.name}", e)
            }
        }
        commitExclusiveCopy(temp, target, expectedKey, keepTempOnConflict)
    }

    /**
     * CREATE_NEW（O_EXCL）原子占用目标名后复制内容。
     * Android 上以仅所有者读写（0600）创建目标，与硬链接提交权限一致，避免其他进程读到空文件或半截内容；
     * 复制完成后按钉住 fd 的 fstat 身份复核目标路径仍指向本次创建的文件，被替换时报告失败。
     * shortcut: 复制期间目标路径仍可能被替换，只能在完成后复核；失败时不按路径删除目标，保留并提示核对；升级需 renameat2(RENAME_NOREPLACE) 等原子不替换提交
     */
    internal fun commitExclusiveCopy(
        temp: File,
        target: File,
        expectedKey: Any? = null,
        keepTempOnConflict: Boolean = false,
    ) {
        val targetPath = target.toPath()
        if (isAndroidRuntime) {
            val tempMode = runCatching { Os.stat(temp.path) }.getOrNull()?.let { it.st_mode and 0x1FF }
            val fd = try {
                Os.open(
                    target.path,
                    OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or
                        OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC,
                    OsConstants.S_IRUSR or OsConstants.S_IWUSR,
                )
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EEXIST) {
                    if (!keepTempOnConflict) deleteTemp(temp, expectedKey)
                    throw IOException("目标在传输期间被创建，已取消覆盖：${target.name}", e)
                }
                deleteTemp(temp, expectedKey)
                throw IOException("无法替换文件，已保留原文件", e)
            }
            val pin = try {
                Os.dup(fd)
            } catch (e: ErrnoException) {
                runCatching { Os.close(fd) }
                deleteTemp(temp, expectedKey)
                if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                    throw PartialCommitException("目标已创建但内容未确认完整，请核对后手动处理：${target.name}", e)
                }
                throw IOException("无法替换文件，已保留原文件", e)
            }
            val createdStat = try {
                Os.fstat(pin)
            } catch (e: ErrnoException) {
                runCatching { Os.close(fd) }
                runCatching { Os.close(pin) }
                deleteTemp(temp, expectedKey)
                if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                    throw PartialCommitException("目标已创建但内容未确认完整，请核对后手动处理：${target.name}", e)
                }
                throw IOException("无法替换文件，已保留原文件", e)
            }
            try {
                Files.newInputStream(temp.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        var offset = 0
                        while (offset < read) {
                            val written = try {
                                Os.write(fd, buffer, offset, read - offset)
                            } catch (e: ErrnoException) {
                                throw IOException("无法替换文件，已保留原文件", e)
                            } catch (e: InterruptedIOException) {
                                continue
                            }
                            if (written <= 0) throw IOException("无法替换文件，已保留原文件")
                            offset += written
                        }
                    }
                }
            } catch (e: Exception) {
                runCatching { Os.close(fd) }
                runCatching { Os.close(pin) }
                deleteTemp(temp, expectedKey)
                if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                    throw PartialCommitException("目标已创建但内容未确认完整，请核对后手动处理：${target.name}", e)
                }
                throw IOException("无法替换文件，已保留原文件", e)
            }
            if (tempMode != null) runCatching { Os.fchmod(fd, tempMode) }
            try {
                Os.close(fd)
            } catch (e: ErrnoException) {
                runCatching { Os.close(pin) }
                deleteTemp(temp, expectedKey)
                throw PartialCommitException("目标已创建但内容未确认完整，请核对后手动处理：${target.name}", e)
            }
            val current = runCatching { Os.lstat(target.path) }.getOrNull()
            val stillOurs = current != null &&
                (current.st_mode and OsConstants.S_IFMT) == OsConstants.S_IFREG &&
                current.st_dev == createdStat.st_dev && current.st_ino == createdStat.st_ino
            runCatching { Os.close(pin) }
            deleteTemp(temp, expectedKey)
            if (!stillOurs) {
                throw IOException("目标在写入期间被替换，已取消提交：${target.name}")
            }
            return
        }
        try {
            Files.newOutputStream(targetPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { out ->
                Files.copy(temp.toPath(), out)
            }
        } catch (e: FileAlreadyExistsException) {
            if (!keepTempOnConflict) deleteTemp(temp, expectedKey)
            throw IOException("目标在传输期间被创建，已取消覆盖：${target.name}", e)
        } catch (e: IOException) {
            if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                if (!keepTempOnConflict) deleteTemp(temp, expectedKey)
                throw PartialCommitException("目标已创建但内容未确认完整，请核对后手动处理：${target.name}", e)
            }
            deleteTemp(temp, expectedKey)
            throw IOException("无法替换文件，已保留原文件", e)
        }
        deleteTemp(temp, expectedKey)
    }
}

class LocalDirHandle internal constructor(
    private val dir: File,
    private val pfd: ParcelFileDescriptor?,
    private val expectedKey: Any?,
) : Closeable {
    private var closed = false

    private fun requireOpen() {
        if (closed) throw IOException("目录已关闭：${dir.name}")
    }

    private fun procPath(): String = "/proc/self/fd/${pfd!!.fd}"

    fun list(): List<LocalEntry> {
        requireOpen()
        if (pfd != null) {
            val base = procPath()
            val names = File(base).list() ?: throw IOException("无法读取目录：${dir.absolutePath}")
            return sortLocalEntries(
                names.filter { it != "." && it != ".." }.map { name ->
                    val stat = try {
                        Os.lstat("$base/$name")
                    } catch (e: ErrnoException) {
                        throw IOException("无法读取目录：${dir.absolutePath}", e)
                    }
                    val mode = stat.st_mode and OsConstants.S_IFMT
                    LocalEntry(
                        path = File(dir, name).absolutePath,
                        name = name,
                        isDir = mode == OsConstants.S_IFDIR,
                        size = if (mode == OsConstants.S_IFREG) stat.st_size else 0L,
                        modifiedAt = stat.st_mtime * 1000L,
                        isLink = mode == OsConstants.S_IFLNK,
                        fileKey = FileIdentity(stat.st_dev, stat.st_ino),
                    )
                },
            )
        }
        LocalFileTree.requireSameDirectory(dir, expectedKey)
        val children = dir.listFiles() ?: throw IOException("无法读取目录：${dir.absolutePath}")
        return sortLocalEntries(
            children.map { file ->
                val attrs = try {
                    Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (e: IOException) {
                    throw IOException("无法读取目录：${dir.absolutePath}", e)
                }
                LocalEntry(
                    path = file.absolutePath,
                    name = file.name,
                    isDir = attrs.isDirectory,
                    size = if (attrs.isRegularFile) attrs.size() else 0L,
                    modifiedAt = attrs.lastModifiedTime().toMillis(),
                    isLink = attrs.isSymbolicLink,
                    fileKey = attrs.fileKey(),
                )
            },
        )
    }

    fun openFile(name: String, expectedKey: Any?): InputStream {
        requireOpen()
        val safeName = requireSafeChildName(name)
        if (pfd != null) {
            if (expectedKey == null) throw IOException("无法确认文件身份，已中止：$safeName")
            val path = "${procPath()}/$safeName"
            val pre = try {
                Os.lstat(path)
            } catch (e: ErrnoException) {
                throw IOException("无法读取文件：$safeName", e)
            }
            if ((pre.st_mode and OsConstants.S_IFMT) != OsConstants.S_IFREG) {
                throw IOException("文件在操作过程中发生变化，已中止：$safeName")
            }
            val fd = try {
                Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
            } catch (e: ErrnoException) {
                throw IOException("无法读取文件：$safeName", e)
            }
            val stat = try {
                Os.fstat(fd)
            } catch (e: ErrnoException) {
                runCatching { Os.close(fd) }
                throw IOException("无法读取文件：$safeName", e)
            }
            val mode = stat.st_mode and OsConstants.S_IFMT
            if (mode != OsConstants.S_IFREG) {
                runCatching { Os.close(fd) }
                throw IOException("文件在操作过程中发生变化，已中止：$safeName")
            }
            if (expectedKey != FileIdentity(stat.st_dev, stat.st_ino)) {
                runCatching { Os.close(fd) }
                throw IOException("文件在操作过程中发生变化，已中止：$safeName")
            }
            return FdInputStream(fd)
        }
        LocalFileTree.requireSameDirectory(dir, this.expectedKey)
        val file = File(dir, safeName)
        val attrs = try {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (e: IOException) {
            throw IOException("无法读取文件：$safeName", e)
        }
        if (attrs.isSymbolicLink || !attrs.isRegularFile) throw IOException("文件在操作过程中发生变化，已中止：$safeName")
        if (expectedKey != null && attrs.fileKey() != expectedKey) {
            throw IOException("文件在操作过程中发生变化，已中止：$safeName")
        }
        return Files.newInputStream(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
    }

    fun openDir(name: String, expectedKey: Any?): LocalDirHandle {
        requireOpen()
        val safeName = requireSafeChildName(name)
        if (pfd != null) {
            if (expectedKey == null) throw IOException("无法确认目录身份，已中止：$safeName")
            val path = "${procPath()}/$safeName"
            val pre = try {
                Os.lstat(path)
            } catch (e: ErrnoException) {
                throw IOException("无法读取目录：$safeName", e)
            }
            if ((pre.st_mode and OsConstants.S_IFMT) != OsConstants.S_IFDIR) {
                throw IOException("目录在操作过程中发生变化，已中止：$safeName")
            }
            val fd = try {
                Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
            } catch (e: ErrnoException) {
                throw IOException("无法读取目录：$safeName", e)
            }
            val stat = try {
                Os.fstat(fd)
            } catch (e: ErrnoException) {
                runCatching { Os.close(fd) }
                throw IOException("无法读取目录：$safeName", e)
            }
            val mode = stat.st_mode and OsConstants.S_IFMT
            if (mode != OsConstants.S_IFDIR) {
                runCatching { Os.close(fd) }
                throw IOException("目录在操作过程中发生变化，已中止：$safeName")
            }
            if (expectedKey != FileIdentity(stat.st_dev, stat.st_ino)) {
                runCatching { Os.close(fd) }
                throw IOException("目录在操作过程中发生变化，已中止：$safeName")
            }
            val childPfd = try {
                ParcelFileDescriptor.dup(fd)
            } catch (e: IOException) {
                runCatching { Os.close(fd) }
                throw IOException("无法读取目录：$safeName", e)
            }
            runCatching { Os.close(fd) }
            return LocalDirHandle(File(dir, safeName), childPfd, expectedKey)
        }
        LocalFileTree.requireSameDirectory(dir, this.expectedKey)
        val child = File(dir, safeName)
        val attrs = try {
            Files.readAttributes(child.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (e: IOException) {
            throw IOException("无法读取目录：$safeName", e)
        }
        if (attrs.isSymbolicLink || !attrs.isDirectory) throw IOException("目录在操作过程中发生变化，已中止：$safeName")
        if (expectedKey != null && attrs.fileKey() != expectedKey) {
            throw IOException("目录在操作过程中发生变化，已中止：$safeName")
        }
        return LocalDirHandle(child, null, expectedKey)
    }

    override fun close() {
        if (closed) return
        closed = true
        pfd?.let { runCatching { it.close() } }
    }
}

internal fun requireSafeChildName(name: String): String {
    val badSeparator = name.any { it == '/' || it == '\u0000' || (File.separatorChar == '\\' && it == '\\') }
    if (name.isEmpty() || name == "." || name == ".." || badSeparator) {
        throw IOException("名称不合法：$name")
    }
    return name
}

internal fun sortLocalEntries(entries: List<LocalEntry>): List<LocalEntry> =
    entries.sortedWith(
        compareBy<LocalEntry> { !it.isDir }
            .thenBy { it.name.lowercase() }
            .thenBy { it.name },
    )
