package com.wmwlwmwl.lumeterm

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

data class LocalEntry(
    val path: String,
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val modifiedAt: Long,
    val isLink: Boolean = false,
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

    fun ensureDir(dir: File, name: String): File {
        val target = File(dir, requireSafeChildName(name))
        if (target.exists()) {
            if (Files.isSymbolicLink(target.toPath())) throw IOException("目标文件夹是符号链接，已拒绝写入：$name")
            if (!target.isDirectory) throw IOException("已存在同名文件：$name")
            return target
        }
        if (!target.mkdir()) throw IOException("创建文件夹失败：$name")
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

    private fun directoryKey(dir: File): Any? {
        val attrs = readDirAttributes(dir)
        if (attrs.isSymbolicLink || !attrs.isDirectory) throw IOException("目录在删除过程中发生变化，已中止删除：${dir.name}")
        return attrs.fileKey()
    }

    private fun requireSameDirectory(dir: File, expectedKey: Any?) {
        val attrs = readDirAttributes(dir)
        if (attrs.isSymbolicLink || !attrs.isDirectory) throw IOException("目录在删除过程中发生变化，已中止删除：${dir.name}")
        if (expectedKey != null && attrs.fileKey() != expectedKey) {
            throw IOException("目录在删除过程中发生变化，已中止删除：${dir.name}")
        }
    }

    private fun readDirAttributes(dir: File): BasicFileAttributes = try {
        Files.readAttributes(dir.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (e: IOException) {
        throw IOException("目录在删除过程中发生变化，已中止删除：${dir.name}", e)
    }

    fun openInput(file: File): InputStream =
        Files.newInputStream(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)

    fun createTempOutput(dir: File, name: String): File {
        val target = File(dir, requireSafeChildName(name))
        if (Files.isSymbolicLink(target.toPath())) throw IOException("目标是符号链接，已拒绝覆盖：$name")
        if (target.exists() && target.isDirectory) throw IOException("已存在同名文件夹：$name")
        return File.createTempFile(".$name.", ".lumeterm.tmp", dir)
    }

    fun commitTemp(temp: File, target: File, overwrite: Boolean = true) {
        val parent = target.parentFile ?: throw IOException("无法写入该目录")
        requireSafeChildName(target.name)
        if (temp.parentFile?.canonicalFile != parent.canonicalFile) throw IOException("临时文件位置不正确")
        if (Files.isSymbolicLink(target.toPath())) throw IOException("目标是符号链接，已拒绝覆盖：${target.name}")
        if (target.exists() && target.isDirectory) throw IOException("已存在同名文件夹：${target.name}")
        if (!overwrite) {
            commitNoReplace(temp, target)
            return
        }
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            temp.delete()
            throw IOException("无法替换文件，已保留原文件", e)
        }
    }

    /** 原子不替换提交：优先硬链接（link(2) 目标存在即 EEXIST），不支持硬链接的存储退回 CREATE_NEW 独占创建后复制 */
    private fun commitNoReplace(temp: File, target: File) {
        val targetPath = target.toPath()
        try {
            Files.createLink(targetPath, temp.toPath())
            temp.delete()
            return
        } catch (e: FileAlreadyExistsException) {
            temp.delete()
            throw IOException("目标在传输期间被创建，已取消覆盖：${target.name}", e)
        } catch (e: UnsupportedOperationException) {
            // 存储不支持硬链接，走独占创建
        } catch (e: IOException) {
            if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                temp.delete()
                throw IOException("目标在传输期间被创建，已取消覆盖：${target.name}", e)
            }
        }
        commitExclusiveCopy(temp, target)
    }

    /** CREATE_NEW（O_EXCL）原子占用目标名后复制内容；失败时只删除仍是本次创建的文件 */
    internal fun commitExclusiveCopy(temp: File, target: File) {
        val targetPath = target.toPath()
        try {
            Files.newOutputStream(targetPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { out ->
                val createdKey = runCatching {
                    Files.readAttributes(targetPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
                }.getOrNull()
                try {
                    Files.copy(temp.toPath(), out)
                } catch (e: IOException) {
                    val currentKey = runCatching {
                        Files.readAttributes(targetPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
                    }.getOrNull()
                    if (createdKey != null && createdKey == currentKey) target.delete()
                    throw e
                }
            }
        } catch (e: FileAlreadyExistsException) {
            temp.delete()
            throw IOException("目标在传输期间被创建，已取消覆盖：${target.name}", e)
        } catch (e: IOException) {
            temp.delete()
            throw IOException("无法替换文件，已保留原文件", e)
        }
        temp.delete()
    }
}

internal fun requireSafeChildName(name: String): String {
    if (name.isEmpty() || name == "." || name == ".." || name.any { it == '/' || it == '\\' || it == '\u0000' }) {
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
