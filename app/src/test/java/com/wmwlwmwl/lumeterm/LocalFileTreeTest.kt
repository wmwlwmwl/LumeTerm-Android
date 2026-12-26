package com.wmwlwmwl.lumeterm

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalFileTreeTest {
    @Test
    fun listsCreatesRenamesAndDeletes() {
        val root = Files.createTempDirectory("lumeterm-local-tree").toFile()
        try {
            File(root, "b.txt").writeText("hello")
            File(root, "sub").mkdir()
            File(root, "sub/child.txt").writeText("child")

            val entries = LocalFileTree.list(root)
            assertEquals(listOf("sub", "b.txt"), entries.map { it.name })
            assertEquals(5L, entries.first { it.name == "b.txt" }.size)

            val created = LocalFileTree.mkdir(root, "newdir")
            assertTrue(created.isDirectory)
            assertFailsWith<Exception> { LocalFileTree.mkdir(root, "newdir") }

            val renamed = LocalFileTree.rename(File(root, "b.txt"), "c.txt")
            assertTrue(renamed.exists())
            assertFalse(File(root, "b.txt").exists())
            assertFailsWith<Exception> { LocalFileTree.rename(File(root, "c.txt"), "sub") }

            LocalFileTree.delete(File(root, "sub"))
            assertFalse(File(root, "sub").exists())
            assertTrue(File(root, "c.txt").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun createsEmptyFileWithoutOverwriting() {
        val root = Files.createTempDirectory("lumeterm-local-create-file").toFile()
        try {
            val created = LocalFileTree.createFile(root, "empty.txt")
            assertTrue(created.exists())
            assertEquals(0L, created.length())
            assertFailsWith<Exception> { LocalFileTree.createFile(root, "empty.txt") }

            File(root, "existing.txt").writeText("keep")
            assertFailsWith<Exception> { LocalFileTree.createFile(root, "existing.txt") }
            assertEquals("keep", File(root, "existing.txt").readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun writesAndOverwritesLocalFiles() {
        val root = Files.createTempDirectory("lumeterm-local-write").toFile()
        try {
            val firstTemp = LocalFileTree.createTempOutput(root, "a.txt")
            firstTemp.writeText("first")
            LocalFileTree.commitTemp(firstTemp, File(root, "a.txt"))
            assertEquals("first", File(root, "a.txt").readText())

            val secondTemp = LocalFileTree.createTempOutput(root, "a.txt")
            secondTemp.writeText("second")
            LocalFileTree.commitTemp(secondTemp, File(root, "a.txt"))
            assertEquals("second", File(root, "a.txt").readText())
            assertFalse(secondTemp.exists())

            val dir = LocalFileTree.ensureDir(root, "folder")
            assertTrue(dir.isDirectory)
            assertEquals(dir, LocalFileTree.ensureDir(root, "folder"))
            assertFailsWith<Exception> { LocalFileTree.ensureDir(root, "folder", exclusive = true) }
            val exclusiveDir = LocalFileTree.ensureDir(root, "fresh-folder", exclusive = true)
            assertTrue(exclusiveDir.isDirectory)
            assertFailsWith<Exception> { LocalFileTree.createTempOutput(root, "folder") }
            assertFailsWith<Exception> { LocalFileTree.commitTemp(File(root, "missing.tmp"), dir) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsSymlinkTargets() {
        val root = Files.createTempDirectory("lumeterm-local-link").toFile()
        val outside = Files.createTempDirectory("lumeterm-local-outside").toFile()
        try {
            val link = File(root, "link")
            val created = runCatching { Files.createSymbolicLink(link.toPath(), outside.toPath()) }.isSuccess
            assumeTrue("当前环境不支持创建符号链接", created)
            assertFailsWith<Exception> { LocalFileTree.ensureDir(root, "link") }
            assertFailsWith<Exception> { LocalFileTree.createTempOutput(root, "link") }
            val temp = File(root, "t.tmp").apply { writeText("x") }
            assertFailsWith<Exception> { LocalFileTree.commitTemp(temp, link) }
            assertTrue(temp.exists())
            assertFailsWith<Exception> { LocalFileTree.list(link) }
            val fileLink = File(root, "file-link.txt")
            Files.createSymbolicLink(fileLink.toPath(), File(outside, "secret.txt").toPath())
            File(outside, "secret.txt").writeText("secret")
            assertFailsWith<Exception> { LocalFileTree.openInput(fileLink).use { it.readBytes() } }
            val outsideFile = File(outside, "keep.txt").apply { writeText("keep") }
            LocalFileTree.delete(link)
            assertFalse(link.exists())
            assertTrue(outsideFile.exists())
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    private fun hasFileKey(dir: File): Boolean {
        val probe = Files.createTempFile(dir.toPath(), "probe", ".tmp")
        val key = runCatching {
            Files.readAttributes(probe, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
        }.getOrNull()
        probe.toFile().delete()
        return key != null
    }

    @Test
    fun opensTempOutputExclusivelyAndCommits() {
        val root = Files.createTempDirectory("lumeterm-local-temp").toFile()
        try {
            assumeTrue("当前文件系统不提供 fileKey", hasFileKey(root))
            val opened = LocalFileTree.openTempOutput(root, "a.txt")
            opened.stream.use { it.write("data".toByteArray()) }
            LocalFileTree.commitTemp(opened.file, File(root, "a.txt"), overwrite = false, expectedKey = opened.fileKey)
            assertEquals("data", File(root, "a.txt").readText())
            assertFalse(opened.file.exists())
            opened.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsReplacedTempFileWithoutDeletingIt() {
        val root = Files.createTempDirectory("lumeterm-local-replaced").toFile()
        try {
            assumeTrue("当前文件系统不提供 fileKey", hasFileKey(root))
            val opened = LocalFileTree.openTempOutput(root, "a.txt")
            opened.stream.close()
            val replacement = File(root, "replacement.tmp").apply { writeText("replacement") }
            Files.move(replacement.toPath(), opened.file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            assertFailsWith<TempReplacedException> {
                LocalFileTree.commitTemp(opened.file, File(root, "a.txt"), expectedKey = opened.fileKey)
            }
            assertEquals("replacement", opened.file.readText())
            assertFalse(File(root, "a.txt").exists())
            opened.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun targetStateMatchesFileStamp() {
        val root = Files.createTempDirectory("lumeterm-local-state").toFile()
        try {
            val file = File(root, "a.txt").apply { writeText("hello") }
            val state = LocalFileTree.targetState(file)
            assertTrue(state != null)
            assertEquals(file.length(), state!!.size)
            assertEquals(file.lastModified(), state.modifiedAt)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsChangedTargetWhenExpectedStateProvided() {
        val root = Files.createTempDirectory("lumeterm-local-target").toFile()
        try {
            val target = File(root, "a.txt").apply { writeText("old") }
            val expected = LocalFileTree.targetState(target)
            assertTrue(expected != null)
            val temp = LocalFileTree.createTempOutput(root, "a.txt").apply { writeText("new") }
            target.writeText("changed")
            assertFailsWith<IOException> {
                LocalFileTree.commitTemp(temp, target, overwrite = true, expectedTarget = expected)
            }
            assertEquals("changed", target.readText())
            assertTrue(temp.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deletesTempOnlyWhenStillOwned() {
        val root = Files.createTempDirectory("lumeterm-local-owned").toFile()
        try {
            assumeTrue("当前文件系统不提供 fileKey", hasFileKey(root))
            val opened = LocalFileTree.openTempOutput(root, "a.txt")
            opened.stream.close()
            assertTrue(LocalFileTree.deleteTempIfOwned(opened.file, opened.fileKey))
            assertFalse(opened.file.exists())
            opened.close()

            val second = LocalFileTree.openTempOutput(root, "b.txt")
            second.stream.close()
            val replacement = File(root, "replacement.tmp").apply { writeText("replacement") }
            Files.move(replacement.toPath(), second.file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            assertFalse(LocalFileTree.deleteTempIfOwned(second.file, second.fileKey))
            assertEquals("replacement", second.file.readText())
            second.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun commitsExclusiveCopyWithoutReplacingExistingTarget() {
        val root = Files.createTempDirectory("lumeterm-local-exclusive").toFile()
        try {
            val temp = LocalFileTree.createTempOutput(root, "a.txt").apply { writeText("new") }
            LocalFileTree.commitExclusiveCopy(temp, File(root, "a.txt"))
            assertEquals("new", File(root, "a.txt").readText())
            assertFalse(temp.exists())

            val existing = File(root, "b.txt").apply { writeText("keep") }
            val temp2 = LocalFileTree.createTempOutput(root, "b.txt").apply { writeText("other") }
            assertFailsWith<Exception> { LocalFileTree.commitExclusiveCopy(temp2, existing) }
            assertEquals("keep", existing.readText())
            assertFalse(temp2.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun opensRegularFilesWithoutFollowingLinks() {
        val root = Files.createTempDirectory("lumeterm-local-open").toFile()
        try {
            val file = File(root, "a.txt").apply { writeText("hello") }
            LocalFileTree.openInput(file).use { input ->
                assertEquals("hello", input.readBytes().decodeToString())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun opensDirectoryHandleAndReadsChildren() {
        val root = Files.createTempDirectory("lumeterm-local-handle").toFile()
        try {
            File(root, "a.txt").writeText("hello")
            File(root, "sub").mkdir()
            File(root, "sub/b.txt").writeText("world")
            LocalFileTree.openDir(root, LocalFileTree.directoryKey(root)).use { handle ->
                val entries = handle.list()
                assertEquals(listOf("sub", "a.txt"), entries.map { it.name })
                val file = entries.first { it.name == "a.txt" }
                handle.openFile(file.name, file.fileKey).use { input ->
                    assertEquals("hello", input.readBytes().decodeToString())
                }
                val sub = entries.first { it.name == "sub" }
                handle.openDir(sub.name, sub.fileKey).use { child ->
                    val childEntries = child.list()
                    assertEquals(listOf("b.txt"), childEntries.map { it.name })
                    val b = childEntries.first()
                    child.openFile(b.name, b.fileKey).use { input ->
                        assertEquals("world", input.readBytes().decodeToString())
                    }
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsChangedChildIdentityInDirectoryHandle() {
        val root = Files.createTempDirectory("lumeterm-local-handle-change").toFile()
        try {
            assumeTrue("当前文件系统不提供 fileKey", hasFileKey(root))
            val file = File(root, "a.txt").apply { writeText("old") }
            LocalFileTree.openDir(root, LocalFileTree.directoryKey(root)).use { handle ->
                val entry = handle.list().first { it.name == "a.txt" }
                val replacement = File(root, "replacement.tmp").apply { writeText("new") }
                Files.move(replacement.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                assertFailsWith<IOException> { handle.openFile(entry.name, entry.fileKey) }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsSymlinkChildInDirectoryHandle() {
        val root = Files.createTempDirectory("lumeterm-local-handle-link").toFile()
        val outside = Files.createTempDirectory("lumeterm-local-handle-outside").toFile()
        try {
            val link = File(root, "link.txt")
            val created = runCatching { Files.createSymbolicLink(link.toPath(), File(outside, "secret.txt").toPath()) }.isSuccess
            assumeTrue("当前环境不支持创建符号链接", created)
            File(outside, "secret.txt").writeText("secret")
            LocalFileTree.openDir(root, LocalFileTree.directoryKey(root)).use { handle ->
                val entry = handle.list().first { it.name == "link.txt" }
                assertTrue(entry.isLink)
                assertFailsWith<IOException> { handle.openFile(entry.name, entry.fileKey) }
            }
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun commitsOverwriteWithExpectedState() {
        val root = Files.createTempDirectory("lumeterm-local-conditional").toFile()
        try {
            val target = File(root, "a.txt").apply { writeText("old") }
            val expected = LocalFileTree.targetState(target)
            assertTrue(expected != null)
            val temp = LocalFileTree.createTempOutput(root, "a.txt").apply { writeText("new") }
            LocalFileTree.commitTemp(temp, target, overwrite = true, expectedTarget = expected)
            assertEquals("new", target.readText())
            assertFalse(temp.exists())
            assertEquals(listOf("a.txt"), root.list()?.toList())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun allowsBackslashInLocalNamesWhenNotWindowsSeparator() {
        val root = Files.createTempDirectory("lumeterm-local-backslash").toFile()
        try {
            if (File.separatorChar == '\\') {
                assertFailsWith<Exception> { LocalFileTree.mkdir(root, "a\\b") }
                return
            }
            val dir = LocalFileTree.mkdir(root, "a\\b")
            assertTrue(dir.isDirectory)
            assertEquals("a\\b", dir.name)
            val file = File(root, "a\\b.txt").apply { writeText("x") }
            assertFailsWith<Exception> { LocalFileTree.rename(file, "../escape.txt") }
            assertTrue(file.exists())
            assumeTrue("当前文件系统不提供 fileKey", hasFileKey(root))
            val opened = LocalFileTree.openTempOutput(root, "a\\b.txt")
            opened.stream.use { it.write("data".toByteArray()) }
            LocalFileTree.commitTemp(opened.file, file, expectedKey = opened.fileKey)
            assertEquals("data", file.readText())
            opened.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsUnsafeChildNamesAndUsesUniqueTempFiles() {
        val root = Files.createTempDirectory("lumeterm-local-safe").toFile()
        try {
            for (bad in listOf("", ".", "..", "a/b", "a\u0000b")) {
                assertFailsWith<Exception> { LocalFileTree.mkdir(root, bad) }
                assertFailsWith<Exception> { LocalFileTree.ensureDir(root, bad) }
                assertFailsWith<Exception> { LocalFileTree.findChild(root, bad) }
                assertFailsWith<Exception> { LocalFileTree.createTempOutput(root, bad) }
            }
            val file = File(root, "a.txt").apply { writeText("x") }
            assertFailsWith<Exception> { LocalFileTree.rename(file, "../escape.txt") }
            assertTrue(file.exists())

            val first = LocalFileTree.createTempOutput(root, "a.txt")
            val second = LocalFileTree.createTempOutput(root, "a.txt")
            assertTrue(first != second)
            first.writeText("1")
            second.writeText("2")
            LocalFileTree.commitTemp(first, file)
            assertEquals("1", file.readText())
            assertTrue(second.exists())
            LocalFileTree.commitTemp(second, file)
            assertEquals("2", file.readText())
            assertFalse(first.exists())
            assertFalse(second.exists())

            val noOverwrite = LocalFileTree.createTempOutput(root, "a.txt")
            noOverwrite.writeText("3")
            assertFailsWith<Exception> { LocalFileTree.commitTemp(noOverwrite, file, overwrite = false) }
            assertEquals("2", file.readText())
            assertFalse(noOverwrite.exists())

            val fresh = LocalFileTree.createTempOutput(root, "b.txt")
            fresh.writeText("new")
            LocalFileTree.commitTemp(fresh, File(root, "b.txt"), overwrite = false)
            assertEquals("new", File(root, "b.txt").readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
