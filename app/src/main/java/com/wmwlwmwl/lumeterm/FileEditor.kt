package com.wmwlwmwl.lumeterm

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

const val MAX_EDIT_BYTES = 2 * 1024 * 1024

class FileTooLargeException(message: String) : IOException(message)

class UnsupportedTextFileException(message: String) : IOException(message)

enum class LineEnding(val value: String) {
    LF("\n"),
    CRLF("\r\n"),
    CR("\r"),
}

data class DecodedText(
    val text: String,
    val charset: Charset,
    val lineEnding: LineEnding,
    val bom: ByteArray,
)

data class FileStamp(val size: Long, val modifiedAt: Long)

fun isProbablyBinary(bytes: ByteArray): Boolean {
    val limit = minOf(bytes.size, 8192)
    var control = 0
    for (i in 0 until limit) {
        val b = bytes[i].toInt() and 0xFF
        if (b == 0) return true
        // UTF-8 多字节与 GB18030 双字节都不含 0x00–0x1F（除常见空白），控制字符占比高视为二进制
        if (b < 0x20 && b != 0x09 && b != 0x0A && b != 0x0D && b != 0x0C && b != 0x08) control++
    }
    return control * 10 > limit
}

fun scopeNameFor(fileName: String): String? {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "java" -> "source.java"
        "kt", "kts" -> "source.kotlin"
        "py", "pyw" -> "source.python"
        "xml", "svg", "plist" -> "text.xml"
        "html", "htm", "xhtml" -> "text.html.basic"
        "js", "mjs", "cjs", "jsx", "ts", "tsx" -> "source.js"
        "md", "markdown" -> "text.html.markdown"
        "lua" -> "source.lua"
        "sh", "bash", "zsh", "ksh", "bashrc", "zshrc", "bash_profile", "bash_aliases", "profile" -> "source.shell"
        "json", "jsonc" -> "source.json"
        "ini", "conf", "cfg", "properties" -> "source.ini"
        "css" -> "source.css"
        else -> null
    }
}

fun languageNameFor(fileName: String): String? = when (scopeNameFor(fileName)) {
    "source.java" -> "Java"
    "source.kotlin" -> "Kotlin"
    "source.python" -> "Python"
    "text.xml" -> "XML"
    "text.html.basic" -> "HTML"
    "source.js" -> "JavaScript"
    "text.html.markdown" -> "Markdown"
    "source.lua" -> "Lua"
    "source.shell" -> "Shell"
    "source.json" -> "JSON"
    "source.ini" -> "INI"
    "source.css" -> "CSS"
    else -> null
}

fun detectLineEnding(text: String): LineEnding {
    var crlf = 0
    var lf = 0
    var cr = 0
    var i = 0
    while (i < text.length) {
        when (text[i]) {
            '\r' -> if (i + 1 < text.length && text[i + 1] == '\n') {
                crlf++
                i++
            } else {
                cr++
            }
            '\n' -> lf++
        }
        i++
    }
    return when {
        crlf > 0 && crlf >= lf && crlf >= cr -> LineEnding.CRLF
        cr > 0 && cr > lf -> LineEnding.CR
        else -> LineEnding.LF
    }
}

fun normalizeLineEndings(text: String): String =
    text.replace("\r\n", "\n").replace('\r', '\n')

fun applyLineEnding(text: String, ending: LineEnding): String {
    val normalized = normalizeLineEndings(text)
    return if (ending == LineEnding.LF) normalized else normalized.replace("\n", ending.value)
}

private fun strictDecode(bytes: ByteArray, offset: Int, charset: Charset): String? {
    val decoder = charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return try {
        decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
    } catch (e: CharacterCodingException) {
        null
    }
}

fun decodeText(bytes: ByteArray): DecodedText {
    val bomCharset: Charset?
    val bom: ByteArray
    val offset: Int
    when {
        bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() -> {
            bomCharset = StandardCharsets.UTF_8
            bom = bytes.copyOfRange(0, 3)
            offset = 3
        }
        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> {
            bomCharset = StandardCharsets.UTF_16LE
            bom = bytes.copyOfRange(0, 2)
            offset = 2
        }
        bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> {
            bomCharset = StandardCharsets.UTF_16BE
            bom = bytes.copyOfRange(0, 2)
            offset = 2
        }
        else -> {
            bomCharset = null
            bom = ByteArray(0)
            offset = 0
        }
    }
    // UTF-16 文本天然含 0 字节，不能按二进制判断
    if (bomCharset != StandardCharsets.UTF_16LE && bomCharset != StandardCharsets.UTF_16BE && isProbablyBinary(bytes)) {
        throw UnsupportedTextFileException("二进制文件不支持编辑")
    }
    val candidates = if (bomCharset != null) {
        listOf(bomCharset)
    } else {
        listOf(StandardCharsets.UTF_8, Charset.forName("GB18030"))
    }
    for (candidate in candidates) {
        val decoded = strictDecode(bytes, offset, candidate)
        if (decoded != null) {
            val ending = detectLineEnding(decoded)
            return DecodedText(normalizeLineEndings(decoded), candidate, ending, bom)
        }
    }
    throw UnsupportedTextFileException("无法识别文件编码")
}

fun encodeText(text: String, charset: Charset, lineEnding: LineEnding, bom: ByteArray): ByteArray {
    val encoder = charset.newEncoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    val buffer = try {
        encoder.encode(CharBuffer.wrap(applyLineEnding(text, lineEnding)))
    } catch (e: CharacterCodingException) {
        throw IOException("当前编码 ${charset.displayName()} 无法保存部分字符")
    }
    val body = ByteArray(buffer.remaining())
    buffer.get(body)
    if (bom.isEmpty()) return body
    return bom + body
}

fun readLocalTextFile(file: File): Pair<ByteArray, FileStamp> {
    if (!file.exists() || !file.isFile) throw IOException("文件不存在")
    if (file.length() > MAX_EDIT_BYTES) {
        throw FileTooLargeException("文件过大（${formatFileSize(file.length())}），暂不支持编辑")
    }
    val before = FileStamp(file.length(), file.lastModified())
    val bytes = file.readBytes()
    if (bytes.size > MAX_EDIT_BYTES) {
        throw FileTooLargeException("文件过大（${formatFileSize(bytes.size.toLong())}），暂不支持编辑")
    }
    if (localStamp(file) != before) throw IOException("文件在读取过程中被修改，请重试")
    return bytes to before
}

fun localStamp(file: File): FileStamp? =
    if (file.exists()) FileStamp(file.length(), file.lastModified()) else null

fun writeLocalTextFile(file: File, bytes: ByteArray) {
    // 符号链接编辑：写到真实目标，避免 rename 把链接本身替换成普通文件
    val target = if (Files.isSymbolicLink(file.toPath())) {
        runCatching { file.toPath().toRealPath().toFile() }
            .getOrElse { throw IOException("无法解析符号链接目标，已保留原文件", it) }
    } else {
        file
    }
    val parent = target.parentFile ?: throw IOException("无法写入该目录")
    val temp = File(parent, ".lumeterm-${System.nanoTime()}-${java.util.UUID.randomUUID().toString().replace("-", "")}.tmp")
    var tempOwned = true
    try {
        // 以 O_EXCL + NOFOLLOW 创建并打开，流绑定本次创建的 inode，不按路径重新打开
        val out = Files.newOutputStream(
            temp.toPath(),
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        )
        // shortcut: Java NIO 无法从打开的流读取文件身份，fileKey 在打开后立即按路径读取；打开与读取之间的极小窗口需 renameat2 等能力才能消除
        val key = runCatching {
            Files.readAttributes(temp.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
        }.getOrNull()
        out.use { it.write(bytes) }
        val currentKey = runCatching {
            Files.readAttributes(temp.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
        }.getOrNull()
        if (key != null && currentKey != key) {
            tempOwned = false
            throw TempReplacedException("临时文件已被替换，已取消保存")
        }
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            throw IOException("无法替换文件，已保留原文件", e)
        }
    } catch (e: Exception) {
        if (tempOwned) temp.delete()
        throw e
    }
}
