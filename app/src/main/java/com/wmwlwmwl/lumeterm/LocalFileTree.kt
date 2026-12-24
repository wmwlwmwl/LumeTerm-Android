package com.wmwlwmwl.lumeterm

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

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

    fun findChild(dir: File, name: String): File? = File(dir, name).takeIf { it.exists() }

    fun mkdir(dir: File, name: String): File {
        val target = File(dir, name)
        if (target.exists()) throw IOException("已存在同名文件或文件夹")
        if (!target.mkdir()) throw IOException("创建文件夹失败：$name")
        return target
    }

    fun ensureDir(dir: File, name: String): File {
        val target = File(dir, name)
        if (target.exists()) {
            if (!target.isDirectory) throw IOException("已存在同名文件：$name")
            return target
        }
        if (!target.mkdir()) throw IOException("创建文件夹失败：$name")
        return target
    }

    fun rename(file: File, newName: String): File {
        val parent = file.parentFile ?: throw IOException("无法重命名该目录")
        val target = File(parent, newName)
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

    fun openInput(file: File): InputStream = FileInputStream(file)

    fun createTempOutput(dir: File, name: String): File {
        val target = File(dir, name)
        if (target.exists() && target.isDirectory) throw IOException("已存在同名文件夹：$name")
        val temp = File(dir, ".$name.lumeterm.tmp")
        temp.delete()
        return temp
    }

    fun commitTemp(temp: File, target: File) {
        if (target.exists() && target.isDirectory) throw IOException("已存在同名文件夹：${target.name}")
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }
}

internal fun sortLocalEntries(entries: List<LocalEntry>): List<LocalEntry> =
    entries.sortedWith(
        compareBy<LocalEntry> { !it.isDir }
            .thenBy { it.name.lowercase() }
            .thenBy { it.name },
    )
