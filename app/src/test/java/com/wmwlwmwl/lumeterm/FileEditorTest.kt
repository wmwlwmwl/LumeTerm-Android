package com.wmwlwmwl.lumeterm

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileEditorTest {
    @Test
    fun detectsLineEndings() {
        assertEquals(LineEnding.LF, detectLineEnding("a\nb\n"))
        assertEquals(LineEnding.CRLF, detectLineEnding("a\r\nb\r\n"))
        assertEquals(LineEnding.CR, detectLineEnding("a\rb\r"))
        assertEquals(LineEnding.LF, detectLineEnding("no newline"))
    }

    @Test
    fun normalizesAndRestoresLineEndings() {
        assertEquals("a\nb\n", normalizeLineEndings("a\r\nb\r"))
        assertEquals("a\r\nb\r\n", applyLineEnding("a\nb\n", LineEnding.CRLF))
        assertEquals("a\rb\r", applyLineEnding("a\nb\n", LineEnding.CR))
    }

    @Test
    fun decodesUtf8AndBom() {
        val plain = decodeText("你好\n".toByteArray(Charsets.UTF_8))
        assertEquals("你好\n", plain.text)
        assertEquals(Charsets.UTF_8, plain.charset)
        assertEquals(LineEnding.LF, plain.lineEnding)
        assertTrue(plain.bom.isEmpty())

        val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "你好".toByteArray(Charsets.UTF_8)
        val withBom = decodeText(bomBytes)
        assertEquals("你好", withBom.text)
        assertEquals(3, withBom.bom.size)
        assertContentEquals(bomBytes, encodeText(withBom.text, withBom.charset, withBom.lineEnding, withBom.bom))
    }

    @Test
    fun decodesUtf16WithBom() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "你好\n".toByteArray(Charsets.UTF_16LE)
        val decoded = decodeText(bytes)
        assertEquals("你好\n", decoded.text)
        assertEquals(Charsets.UTF_16LE, decoded.charset)
        assertContentEquals(bytes, encodeText(decoded.text, decoded.charset, decoded.lineEnding, decoded.bom))
    }

    @Test
    fun fallsBackToGb18030() {
        val bytes = byteArrayOf(0xD6.toByte(), 0xD0.toByte(), 0xCE.toByte(), 0xC4.toByte())
        val decoded = decodeText(bytes)
        assertEquals("中文", decoded.text)
        assertEquals("GB18030", decoded.charset.name())
        assertContentEquals(bytes, encodeText(decoded.text, decoded.charset, decoded.lineEnding, decoded.bom))
    }

    @Test
    fun rejectsBinary() {
        assertTrue(isProbablyBinary(byteArrayOf(1, 2, 0, 3)))
        assertTrue(isProbablyBinary(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)))
        assertFalse(isProbablyBinary("hello".toByteArray()))
        assertFalse(isProbablyBinary("你好\r\n世界\t!".toByteArray(Charsets.UTF_8)))
        assertFailsWith<UnsupportedTextFileException> { decodeText(byteArrayOf(1, 2, 0, 3)) }
        assertFailsWith<UnsupportedTextFileException> { decodeText(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)) }
    }

    @Test
    fun mapsFileExtensionsToTextMateScopes() {
        assertEquals("source.java", scopeNameFor("Main.java"))
        assertEquals("source.kotlin", scopeNameFor("build.gradle.kts"))
        assertEquals("source.python", scopeNameFor("script.PY"))
        assertEquals("text.xml", scopeNameFor("config.xml"))
        assertEquals("text.html.basic", scopeNameFor("index.html"))
        assertEquals("source.js", scopeNameFor("app.tsx"))
        assertEquals("text.html.markdown", scopeNameFor("README.md"))
        assertEquals("source.lua", scopeNameFor("init.lua"))
        assertEquals("source.shell", scopeNameFor("deploy.sh"))
        assertEquals("source.shell", scopeNameFor(".bashrc"))
        assertEquals("source.json", scopeNameFor("package.json"))
        assertEquals("source.ini", scopeNameFor("app.conf"))
        assertEquals("source.css", scopeNameFor("style.css"))
        assertEquals(null, scopeNameFor("notes.txt"))
        assertEquals(null, scopeNameFor("Makefile"))
        assertEquals("Shell", languageNameFor("deploy.sh"))
        assertEquals("HTML", languageNameFor("index.html"))
        assertEquals(null, languageNameFor("notes.txt"))
    }

    @Test
    fun rejectsUnencodableCharactersInsteadOfReplacing() {
        assertFailsWith<IOException> {
            encodeText("bad\uD800", Charsets.UTF_8, LineEnding.LF, ByteArray(0))
        }
    }

    private fun assumeFileKey(dir: File) {
        val probe = Files.createTempFile(dir.toPath(), "probe", ".tmp")
        val key = runCatching {
            Files.readAttributes(probe, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
        }.getOrNull()
        probe.toFile().delete()
        assumeTrue("当前文件系统不提供 fileKey", key != null)
    }

    @Test
    fun writesLocalFileAtomically() {
        val dir = Files.createTempDirectory("lumeterm-editor").toFile()
        try {
            assumeFileKey(dir)
            val file = File(dir, "a.txt")
            file.writeText("old")
            writeLocalTextFile(file, "new".toByteArray())
            assertEquals("new", file.readText())
            assertEquals(listOf("a.txt"), dir.listFiles().orEmpty().map { it.name })
            val stamp = localStamp(file)
            assertTrue(stamp != null && stamp.size == 3L)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun writesThroughLocalSymlinkTarget() {
        val dir = Files.createTempDirectory("lumeterm-editor-link").toFile()
        try {
            val target = File(dir, "real.txt").apply { writeText("old") }
            val link = File(dir, "link.txt")
            val created = runCatching { Files.createSymbolicLink(link.toPath(), target.toPath()) }.isSuccess
            assumeTrue("当前环境不支持创建符号链接", created)
            assumeFileKey(dir)
            writeLocalTextFile(link, "new".toByteArray())
            assertEquals("new", target.readText())
            assertTrue(Files.isSymbolicLink(link.toPath()))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun keepsDanglingSymlinkWhenTargetCannotBeResolved() {
        val dir = Files.createTempDirectory("lumeterm-editor-dangling").toFile()
        try {
            val link = File(dir, "link.txt")
            val created = runCatching {
                Files.createSymbolicLink(link.toPath(), File(dir, "missing.txt").toPath())
            }.isSuccess
            assumeTrue("当前环境不支持创建符号链接", created)
            assertFailsWith<IOException> { writeLocalTextFile(link, "new".toByteArray()) }
            assertTrue(Files.isSymbolicLink(link.toPath()))
            assertFalse(File(dir, "missing.txt").exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
