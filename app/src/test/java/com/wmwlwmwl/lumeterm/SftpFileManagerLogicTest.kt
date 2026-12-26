package com.wmwlwmwl.lumeterm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SftpFileManagerLogicTest {
    @Test
    fun joinsRemotePaths() {
        assertEquals("/a", joinRemotePath("/", "a"))
        assertEquals("/home/a", joinRemotePath("/home", "a"))
        assertEquals("/home/a", joinRemotePath("/home/", "a"))
        assertEquals("/a", joinRemotePath("", "a"))
    }

    @Test
    fun resolvesParentRemotePaths() {
        assertEquals("/", parentRemotePath("/"))
        assertEquals("/", parentRemotePath(""))
        assertEquals("/", parentRemotePath("/home"))
        assertEquals("/home", parentRemotePath("/home/user"))
        assertEquals("/home", parentRemotePath("/home/user/"))
    }

    @Test
    fun sortsFoldersFirstThenNameIgnoringCase() {
        val entries = listOf(
            RemoteEntry("b.txt", isDir = false, isLink = false, size = 1, modifiedAt = 0, permissions = 0),
            RemoteEntry("Zeta", isDir = true, isLink = false, size = 0, modifiedAt = 0, permissions = 0),
            RemoteEntry("A.txt", isDir = false, isLink = false, size = 1, modifiedAt = 0, permissions = 0),
            RemoteEntry("alpha", isDir = true, isLink = false, size = 0, modifiedAt = 0, permissions = 0),
        )
        assertEquals(
            listOf("alpha", "Zeta", "A.txt", "b.txt"),
            sortRemoteEntries(entries).map { it.name },
        )
    }

    @Test
    fun sortsLocalFoldersFirstThenNameIgnoringCase() {
        val entries = listOf(
            LocalEntry("/b.txt", "b.txt", isDir = false, size = 1, modifiedAt = 0),
            LocalEntry("/Zeta", "Zeta", isDir = true, size = 0, modifiedAt = 0),
            LocalEntry("/A.txt", "A.txt", isDir = false, size = 1, modifiedAt = 0),
            LocalEntry("/alpha", "alpha", isDir = true, size = 0, modifiedAt = 0),
        )
        assertEquals(
            listOf("alpha", "Zeta", "A.txt", "b.txt"),
            sortLocalEntries(entries).map { it.name },
        )
    }

    @Test
    fun sanitizesRemoteChildNames() {
        assertEquals("a_b", sanitizeRemoteChildName("a/b"))
        assertEquals("a_b", sanitizeRemoteChildName("a\\b"))
        assertEquals("file", sanitizeRemoteChildName(""))
        assertEquals("file", sanitizeRemoteChildName("   "))
        assertEquals("file", sanitizeRemoteChildName("."))
        assertEquals("file", sanitizeRemoteChildName(".."))
        assertEquals("正常名字.txt", sanitizeRemoteChildName("正常名字.txt"))
    }

    @Test
    fun quotesLiteralRemotePathsForJsch() {
        assertEquals("/home/a.txt", quoteRemotePath("/home/a.txt"))
        assertEquals("/home/a\\*b\\?c", quoteRemotePath("/home/a*b?c"))
        assertEquals("/home/a\\\\b", quoteRemotePath("/home/a\\b"))
    }

    @Test
    fun keepsStagingDirNameShortInTargetParent() {
        val longName = "a".repeat(250)
        val target = "/home/user/$longName"
        val staging = stagingDirName(target, 123456789L, "0123456789abcdef")
        assertEquals("/home/user", parentRemotePath(staging))
        val component = staging.substringAfterLast('/')
        assertTrue(component.length <= 255, "component too long: ${component.length}")
        assertTrue(component.startsWith(".lumeterm-123456789-0123456789abcdef"), component)
    }

    @Test
    fun keysPendingCommitsByHostPortUserAndHostKey() {
        val conn = Connection(id = "editable-id", name = "n", host = "example.com", port = 2222, username = "alice")
        assertEquals("example.com:2222:alice", pendingCommitIdentity(conn, null))
        assertEquals("example.com:2222:alice|abc123", pendingCommitIdentity(conn, "abc123"))
    }

    @Test
    fun tracksActivePendingCommits() {
        LocalStore.markPendingCommitActive("commit-1")
        assertTrue(LocalStore.isPendingCommitActive("commit-1"))
        LocalStore.clearPendingCommitActive("commit-1")
        assertTrue(!LocalStore.isPendingCommitActive("commit-1"))
    }

    @Test
    fun jschSupportsHardlinkCommit() {
        val method = com.jcraft.jsch.ChannelSftp::class.java.getMethod(
            "hardlink",
            String::class.java,
            String::class.java,
        )
        assertEquals(Void.TYPE, method.returnType)
    }

    @Test
    fun distinguishesReplaceFailures() {
        val rejected = replaceFailure(com.jcraft.jsch.SftpException(4, "Failure"))
        assertTrue(rejected.message.orEmpty().contains("已保留原文件"), rejected.message)
        assertTrue(isServerRejection(com.jcraft.jsch.SftpException(4, "Failure")))
        val wrapped = replaceFailure(
            com.jcraft.jsch.SftpException(4, "java.io.IOException: Pipe closed", java.io.IOException("Pipe closed")),
        )
        assertTrue(wrapped.message.orEmpty().contains("替换结果未知"), wrapped.message)
        assertTrue(!isServerRejection(com.jcraft.jsch.SftpException(4, "", java.io.IOException("Pipe closed"))))
        val down = replaceFailure(com.jcraft.jsch.SftpException(4, "The channel is not connected."))
        assertTrue(down.message.orEmpty().contains("替换结果未知"), down.message)
        val empty = replaceFailure(com.jcraft.jsch.SftpException(4, ""))
        assertTrue(empty.message.orEmpty().contains("替换结果未知"), empty.message)
        assertTrue(!isServerRejection(com.jcraft.jsch.SftpException(4, "")))
    }

    @Test
    fun formatsFileSizes() {
        assertEquals("0 B", formatFileSize(0))
        assertEquals("1023 B", formatFileSize(1023))
        assertEquals("1.0 KB", formatFileSize(1024))
        assertEquals("1.5 KB", formatFileSize(1536))
        assertEquals("1.0 MB", formatFileSize(1024L * 1024))
        assertEquals("1.0 GB", formatFileSize(1024L * 1024 * 1024))
        assertEquals("1.0 TB", formatFileSize(1024L * 1024 * 1024 * 1024))
    }

    @Test
    fun mapsPaneLayoutsToVisiblePanes() {
        assertEquals(listOf(Pane.Local, Pane.Remote), panesForLayout(PaneLayout.Both))
        assertEquals(listOf(Pane.Local), panesForLayout(PaneLayout.Local))
        assertEquals(listOf(Pane.Remote), panesForLayout(PaneLayout.Remote))
    }

    @Test
    fun togglesSelection() {
        assertEquals(setOf("a"), toggleSelection(emptySet(), "a"))
        assertEquals(setOf("a", "b"), toggleSelection(setOf("a"), "b"))
        assertEquals(setOf("b"), toggleSelection(setOf("a", "b"), "a"))
        assertEquals(emptySet(), toggleSelection(setOf("a"), "a"))
    }

    @Test
    fun checksLocalRootBoundaries() {
        val root = "/storage/emulated/0"
        assertTrue(isWithinRoot(root, root))
        assertTrue(isWithinRoot("/storage/emulated/0/Download", root))
        assertTrue(!isWithinRoot("/storage/emulated/0x", root))
        assertTrue(!isWithinRoot("/storage/emulated", root))
        assertEquals("/", relativeToRoot(root, root))
        assertEquals("/Download/a.txt", relativeToRoot("/storage/emulated/0/Download/a.txt", root))
        assertEquals("/storage/emulated/0x/a.txt", relativeToRoot("/storage/emulated/0x/a.txt", root))
    }

    @Test
    fun formatsModifiedTime() {
        assertEquals("", formatModifiedTime(0))
        assertEquals("", formatModifiedTime(-1))
        val formatted = formatModifiedTime(1_700_000_000_000)
        assertTrue(Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}""").matches(formatted), formatted)
    }
}
