package com.wmwlwmwl.lumeterm

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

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
            val children = file.listFiles() ?: throw IOException("无法读取目录：${file.absolutePath}")
            for (child in children) delete(child)
        }
        if (!file.delete()) throw IOException("删除失败")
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
            // 独占创建占位文件（O_EXCL）原子占用目标名，再原子替换自己的占位，避免覆盖并发创建的目标
            val created = try {
                target.createNewFile()
            } catch (e: IOException) {
                temp.delete()
                throw IOException("无法替换文件，已保留原文件", e)
            }
            if (!created) {
                temp.delete()
                throw IOException("目标在传输期间被创建，已取消覆盖：${target.name}")
            }
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                target.delete()
                temp.delete()
                throw IOException("无法替换文件，已保留原文件", e)
            }
            return
        }
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            temp.delete()
            throw IOException("无法替换文件，已保留原文件", e)
        }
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
