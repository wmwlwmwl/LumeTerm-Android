package com.wmwlwmwl.lumeterm

import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class FakeSyncProvider(
    private val backups: MutableMap<String, SyncSnapshot> = linkedMapOf(),
    private val passwords: MutableMap<String, String> = mutableMapOf(),
    private val uploadFailure: Throwable? = null,
    private val downloadFailure: Throwable? = null,
) : SyncProvider {
    val deleted = mutableListOf<String>()
    val uploadedSnapshots = mutableListOf<SyncSnapshot>()
    val uploadedPasswords = mutableListOf<String>()
    var sequence = 0

    override fun listBackupNames(): List<String> = downloadFailure?.let { throw it } ?: backups.keys.toList()
    override fun pruneOldBackups(maxBackups: Int) = Unit
    override fun deleteBackup(name: String) {
        deleted += name
        backups.remove(name)
        passwords.remove(name)
    }
    override fun restoreSnapshot(name: String, recoveryPassword: String): SyncSnapshot {
        downloadFailure?.let { throw it }
        if (passwords[name].orEmpty() != recoveryPassword) throw RecoveryPasswordException()
        return backups.getValue(name)
    }
    override fun backupConnections(connections: List<Connection>, credentials: List<Credential>, quickCommands: String, proxyNodes: List<ProxyNode>, aiProvidersRaw: String, aiGlobalSettingsRaw: String, snapshotTime: Long, maxBackups: Int, recoveryPassword: String, deletedConnections: List<SyncTombstone>, deletedCredentials: List<SyncTombstone>, tombstonePrunedBefore: Long): String {
        uploadFailure?.let { throw it }
        val name = "connections_backup_${++sequence}.json"
        val snapshot = SyncSnapshot(connections, credentials, proxyNodes, quickCommands, aiProvidersRaw, aiGlobalSettingsRaw, deletedConnections, deletedCredentials, tombstonePrunedBefore, snapshotTime)
        backups[name] = snapshot
        passwords[name] = recoveryPassword
        uploadedSnapshots += snapshot
        uploadedPasswords += recoveryPassword
        return name
    }
}

class SyncLogicTest {
    @Test
    fun lumin2FixedVectorMatchesGo() {
        val password = "跨端-password"
        val payload = """{"connections":[{"id":"vector","host":"example.com","port":22,"username":"root"}],"snapshot_time":1700000000000}"""
        val salt = ByteArray(16) { it.toByte() }
        val nonce = ByteArray(12) { (it + 16).toByte() }
        val expected = "LUMETERM2:AgADNFAAAQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobF9JHcFJkz4QPNXc0pWTEDpoMJ0Nym0pLUA/Ky8DM1AfpbnyW3TqAZ7fkFSbkZiyXk76SFCMLtTyEajS/guHS/eZCMqZwId/HJj4W8SAGmgyg4VY6cb/wYOoXWNDHyyDK1UnV8A0jEU19FbZAFmBsZx/EfFopbXnqw5ec87NowYY="

        assertEquals(expected, encryptLumin2WithSaltNonce(payload, password, salt, nonce))
        assertEquals(payload, decryptLumin2(expected, password))
    }

    @Test
    fun legacyLumin2PrefixCompat() {
        // 旧版写 LUMIN2: 前缀（容器结构与新格式完全相同），本端读兼容
        val lumeterm2 = encryptLumin2("""{"connections":[],"snapshot_time":1}""", "pw跨端兼容")
        val legacy = "LUMIN2:" + lumeterm2.removePrefix("LUMETERM2:")
        assertFailsWith<RecoveryPasswordException> { parseSnapshotPayload(legacy, null) }
        assertEquals(parseSnapshotPayload(lumeterm2, "pw跨端兼容"), parseSnapshotPayload(legacy, "pw跨端兼容"))
    }

    @Test
    fun isBackupNameAcceptsLumeterm2() {
        assertTrue(isBackupName("connections_backup_20260719_140703.013_+0800.lumeterm2"))
        assertTrue(isBackupName("connections_backup_20260719_140703.013_+0800.lumin2"))
        assertTrue(isBackupName("connections_backup_20260719_140703.013_+0800.json"))
        assertFalse(isBackupName("connections_backup_20260719_140703.013_+0800.enc"))
        assertFalse(isBackupName("other.lumeterm2"))
    }

    @Test
    fun extractTerminalUrlFromWord() {
        assertEquals("https://example.com/a", extractTerminalUrl("https://example.com/a"))
        assertEquals("https://example.com/a", extractTerminalUrl("see https://example.com/a."))
        assertEquals("https://www.example.com", extractTerminalUrl("www.example.com"))
        assertEquals("https://www.example.com/path", extractTerminalUrl("www.example.com/path,"))
        assertEquals("mailto:a@b.com", extractTerminalUrl("mailto:a@b.com"))
        assertEquals(null, extractTerminalUrl("not-a-url"))
        assertEquals(null, extractTerminalUrl(""))
        assertEquals("http://x.test/foo(bar)", extractTerminalUrl("http://x.test/foo(bar)"))
    }

    @Test
    fun extractTerminalUrlStripsBacktickAndFullWidthPunct() {
        val line = "请输入自定义源地址（例如：`https://mirror.example.com/almalinux`）："
        assertEquals("https://mirror.example.com/almalinux", extractTerminalUrl(line))
        val spans = findTerminalUrlSpans(line)
        assertEquals(1, spans.size)
        assertEquals("https://mirror.example.com/almalinux", spans[0].url)
        // 全角括号收尾同样不留进链接
        assertEquals("https://a.test/x", extractTerminalUrl("（https://a.test/x）："))
    }

    @Test
    fun findTerminalUrlSpansHighlightsMatches() {
        val spans = findTerminalUrlSpans("see https://a.test/x. and www.b.test/y, end")
        assertEquals(2, spans.size)
        assertEquals("https://a.test/x", spans[0].url)
        assertEquals("https://www.b.test/y", spans[1].url)
        assertTrue(spans[0].start < spans[0].end)
        assertEquals("https://a.test/x", spans[0].let { "see https://a.test/x. and www.b.test/y, end".substring(it.start, it.end) })
        assertEquals(emptyList(), findTerminalUrlSpans("no links here"))
    }

    @Test
    fun findTerminalUrlSpansStopsAtShellSeparators() {
        // if curl ...;else wget ...;fi;bash — URL 不能吞掉 ;else / ;fi
        val line =
            "if [ -f /usr/bin/curl ];then curl -sSO https://download.example.com/install/install_panel.sh;else wget -O install_panel.sh https://download.example.com/install/install_panel.sh;fi;bash install_panel.sh"
        val spans = findTerminalUrlSpans(line)
        assertEquals(2, spans.size)
        assertEquals("https://download.example.com/install/install_panel.sh", spans[0].url)
        assertEquals("https://download.example.com/install/install_panel.sh", spans[1].url)
        assertFalse(spans.any { it.url.contains(";") || it.url.contains("else") || it.url.contains("fi") })
        // 管道也不吞
        val pipe = findTerminalUrlSpans("curl https://a.test/x.sh | bash")
        assertEquals(1, pipe.size)
        assertEquals("https://a.test/x.sh", pipe[0].url)
    }

    @Test
    fun stringIndexToColumnAccountsForWideChars() {
        // ASCII 1 列；CJK 2 列（与终端渲染一致）
        assertEquals(0, stringIndexToColumn("abc", 0))
        assertEquals(2, stringIndexToColumn("abc", 2))
        assertEquals(3, stringIndexToColumn("abc", 3))
        assertEquals(0, stringIndexToColumn("中文", 0))
        assertEquals(2, stringIndexToColumn("中文", 1))
        assertEquals(4, stringIndexToColumn("中文", 2))
        // 「外网」4 列 + "https" 从第 4 列开始（假地址，仅测列宽）
        val line = "外网https://example.com/path"
        val urlStart = line.indexOf("https://")
        assertEquals(4, stringIndexToColumn(line, urlStart))
        assertEquals(urlStart, columnToStringIndex(line, 4))
        assertEquals(0, columnToStringIndex(line, 0))
        assertEquals(1, columnToStringIndex(line, 2)) // 第二字「网」
    }

    @Test
    fun expandLogicalLineJoinsWrapSegments() {
        // 模拟两行 wrap：https://example.com/very/long/path
        val lines = listOf("https://example.com/very/", "long/path")
        val wraps = setOf(0) // row0 续到 row1
        val parts = expandLogicalLine(
            startHintRow = 1,
            maxRow = 1,
            minRow = 0,
            isWrapAt = { it in wraps },
            lineText = { lines[it] },
        )
        assertEquals(0, parts.startRow)
        assertEquals("https://example.com/very/long/path", parts.joined)
        val spans = findTerminalUrlSpans(parts.joined)
        assertEquals(1, spans.size)
        assertEquals("https://example.com/very/long/path", spans[0].url)
        assertEquals(0 to 0, parts.posOf(0))
        assertEquals(1 to 0, parts.posOf(lines[0].length))
    }

    @Test
    fun hasDuplicateConnectionMatchesHostPortUsername() {
        val list = listOf(Connection("a", "A", "1.1.1.1", port = 22, username = "root"))
        assertTrue(hasDuplicateConnection(list, "1.1.1.1", 22, "root"))
        assertTrue(hasDuplicateConnection(list, "1.1.1.1", 0, "root")) // port 0 视为 22
        assertFalse(hasDuplicateConnection(list, "1.1.1.1", 22, "root", excludeId = "a"))
        assertFalse(hasDuplicateConnection(list, "1.1.1.1", 2222, "root"))
        assertFalse(hasDuplicateConnection(list, "1.1.1.1", 22, "admin"))
        assertFalse(hasDuplicateConnection(list, "2.2.2.2", 22, "root"))
    }

    @Test
    fun completeSnapshotImportOnlyAddsData() {
        val localConnection = Connection("local", "local", "local.example", username = "root")
        val localCredential = Credential("local-cred", password = "secret")
        val localProxy = ProxyNode("local-proxy", host = "proxy.example")
        val addedConnection = Connection("remote", "remote", "remote.example", username = "root", credentialId = "remote-cred", proxyMode = "node", proxyNodeId = "remote-proxy")
        val snapshot = SyncSnapshot(
            connections = listOf(localConnection.copy(id = "duplicate"), addedConnection),
            credentials = listOf(Credential("remote-cred", password = "remote-secret")),
            proxyNodes = listOf(ProxyNode("remote-proxy", host = "remote-proxy.example")),
        )

        val result = mergeImportedSnapshot(snapshot, listOf(localConnection), listOf(localCredential), listOf(localProxy), "", "", "local-settings", 10)

        assertEquals(listOf("local", "remote"), result.connections.map { it.id })
        assertEquals(listOf("local-cred", "remote-cred"), result.credentials.map { it.id })
        assertEquals(listOf("local-proxy", "remote-proxy"), result.proxyNodes.map { it.id })
        assertEquals("local-settings", result.aiGlobalSettingsRaw)
        assertEquals(1, result.imported)
        assertEquals(1, result.skipped)
    }

    @Test
    fun multiProviderUnionDoesNotDeleteProviderOnlyItem() {
        val a = Connection("a", "a", "a.example", username = "root", lastModified = 10)
        val b = Connection("b", "b", "b.example", username = "root", lastModified = 20)
        val merged = SyncHelper.mergeConnections(
            SyncHelper.mergeConnections(emptyList(), listOf(a), -1).connections,
            listOf(b),
            -1,
        ).connections
        assertEquals(setOf("a", "b"), merged.map { it.id }.toSet())
    }

    @Test
    fun lumin2RoundTripAndWrongPassword() {
        val password = "correct horse battery staple"
        val payload = """{"connections":[],"snapshot_time":1}"""
        val encrypted = encryptLumin2(payload, password)

        assertTrue(encrypted.startsWith("LUMETERM2:"))
        assertEquals(payload, decryptLumin2(encrypted, password))
        assertTrue(runCatching { decryptLumin2(encrypted, "wrong") }.isFailure)
    }

    @Test
    fun explicitFtpsUsesTls12ForDataChannelCompatibility() {
        assertEquals(listOf("TLSv1.2"), FTP_TLS_PROTOCOLS.toList())
    }

    @Test
    fun ftpModeDefaultsToExplicitTlsAndRejectsUnknownValues() {
        assertEquals(FTP_MODE_EXPLICIT_TLS, normalizeFtpMode(""))
        assertEquals(FTP_MODE_EXPLICIT_TLS, normalizeFtpMode(FTP_MODE_EXPLICIT_TLS))
        assertEquals(FTP_MODE_PLAIN, normalizeFtpMode(FTP_MODE_PLAIN))
        assertFailsWith<IllegalArgumentException> { normalizeFtpMode("implicit_tls") }
    }

    @Test
    fun encryptedBackupNamesUseLumeterm2() {
        assertTrue(backupFileName(true).endsWith(".lumeterm2"))
        assertTrue(isBackupName("connections_backup_20260713_120000.000_+0800.lumeterm2"))
        assertTrue(isBackupName("connections_backup_20260713_120000.000_+0800.lumin2"))
        assertTrue(isBackupName("connections_backup_20260713_120000.000_+0800.json"))
    }

    @Test
    fun restoreLatestIsStrictAndDoesNotFallBackToOldBackup() {
        val old = SyncSnapshot(listOf(Connection("old", "old", "old.example", username = "root")), emptyList())
        val latest = SyncSnapshot(listOf(Connection("latest", "latest", "latest.example", username = "root")), emptyList())
        val provider = FakeSyncProvider(
            linkedMapOf("connections_backup_1.json" to old, "connections_backup_2.json" to latest),
            mutableMapOf("connections_backup_1.json" to "candidate", "connections_backup_2.json" to "current"),
        )

        assertFailsWith<RecoveryPasswordException> { provider.restoreLatestSnapshot("candidate") }
    }

    @Test
    fun allDownloadFailsClosedExceptNoBackup() {
        val available = FakeSyncProvider(linkedMapOf("connections_backup_1.json" to SyncSnapshot(emptyList(), emptyList())))
        val broken = FakeSyncProvider(downloadFailure = IllegalStateException("下载中断"))

        assertFailsWith<IllegalStateException> { SyncHelper.fetchAllStrict(listOf(available, broken), "") }
        assertEquals(listOf<SyncSnapshot?>(null), SyncHelper.fetchAllStrict(listOf(FakeSyncProvider()), ""))
    }

    @Test
    fun multiProviderUploadRollsBackAlreadyUploadedBackup() {
        val first = FakeSyncProvider()
        val failure = IllegalStateException("第二后端上传失败")
        val second = FakeSyncProvider(uploadFailure = failure)
        val snapshot = SyncSnapshot(listOf(Connection("local", "local", "local.example", username = "root")), emptyList(), snapshotTime = 10)

        val actual = assertFailsWith<IllegalStateException> {
            SyncHelper.syncProvidersTransaction(listOf(first, second), snapshot, "new-password")
        }

        assertEquals(failure, actual)
        assertEquals(listOf("connections_backup_1.json"), first.deleted)
        assertFailsWith<NoBackupException> { first.restoreLatestSnapshot("new-password") }
    }

    @Test
    fun passwordRewritePersistsSnapshotAndReturnsIt() {
        val provider = FakeSyncProvider()
        val snapshot = SyncSnapshot(
            listOf(Connection("local", "local", "local.example", username = "root")),
            emptyList(),
            snapshotTime = 42,
        )
        var snapshotSaved = false
        var savedPassword = ""

        val result = SyncHelper.rewriteRecoveryPasswordTransaction(
            listOf(provider), snapshot, "new-password",
            saveSnapshot = { snapshotSaved = true; true },
            savePassword = { savedPassword = "new-password" },
        )

        assertEquals(snapshot, result)
        assertTrue(snapshotSaved)
        assertEquals("new-password", savedPassword)
    }

    @Test
    fun passwordRewriteRollsBackCloudWhenUploadFails() {
        val first = FakeSyncProvider()
        val failure = IllegalStateException("第二后端上传失败")
        val second = FakeSyncProvider(uploadFailure = failure)
        val snapshot = SyncSnapshot(emptyList(), emptyList(), snapshotTime = 42)
        var snapshotSaved = false
        var passwordSaved = false

        val actual = assertFailsWith<IllegalStateException> {
            SyncHelper.rewriteRecoveryPasswordTransaction(
                listOf(first, second), snapshot, "new-password",
                saveSnapshot = { snapshotSaved = true; true },
                savePassword = { passwordSaved = true },
            )
        }

        assertEquals(failure, actual)
        assertEquals(listOf("connections_backup_1.json"), first.deleted)
        assertTrue(!snapshotSaved)
        assertTrue(!passwordSaved)
    }

    @Test
    fun passwordRewriteRollsBackCloudWhenLocalSnapshotSaveFails() {
        val provider = FakeSyncProvider()
        val snapshot = SyncSnapshot(emptyList(), emptyList(), snapshotTime = 42)
        var passwordSaved = false

        assertFailsWith<IllegalStateException> {
            SyncHelper.rewriteRecoveryPasswordTransaction(
                listOf(provider), snapshot, "new-password",
                saveSnapshot = { false },
                savePassword = { passwordSaved = true },
            )
        }

        assertEquals(listOf("connections_backup_1.json"), provider.deleted)
        assertTrue(!passwordSaved)
    }

    @Test
    fun passwordRewriteRollsBackCloudWhenPasswordSaveFails() {
        val provider = FakeSyncProvider()
        val snapshot = SyncSnapshot(emptyList(), emptyList(), snapshotTime = 42)
        var snapshotSaved = false
        val failure = IllegalStateException("密码保存失败")

        val actual = assertFailsWith<IllegalStateException> {
            SyncHelper.rewriteRecoveryPasswordTransaction(
                listOf(provider), snapshot, "new-password",
                saveSnapshot = { snapshotSaved = true; true },
                savePassword = { throw failure },
            )
        }

        assertEquals(failure, actual)
        assertTrue(snapshotSaved)
        assertEquals(listOf("connections_backup_1.json"), provider.deleted)
    }

    @Test
    fun snapshotPayloadUsesStableTypedFailures() {
        val encrypted = encryptLumin2("""{"connections":[],"snapshot_time":1}""", "right")
        val malformed = "LUMIN2:" + java.util.Base64.getEncoder().encodeToString(ByteArray(10))

        assertIs<RecoveryPasswordException>(runCatching { parseSnapshotPayload(encrypted, null) }.exceptionOrNull())
        assertIs<RecoveryPasswordException>(runCatching { parseSnapshotPayload(encrypted, "wrong") }.exceptionOrNull())
        assertIs<SnapshotFormatException>(runCatching { parseSnapshotPayload("LUMIN2:not-base64", "right") }.exceptionOrNull())
        assertIs<SnapshotFormatException>(runCatching { parseSnapshotPayload(malformed, "right") }.exceptionOrNull())
        assertIs<SnapshotFormatException>(runCatching { parseSnapshotPayload("abc", "right") }.exceptionOrNull())
        assertIs<SnapshotFormatException>(runCatching { parseSnapshotPayload("not a snapshot", null) }.exceptionOrNull())
        assertIs<SnapshotFormatException>(runCatching { parseSnapshotPayload("{broken", null) }.exceptionOrNull())
    }

    @Test
    fun recoveryPasswordOnlyNormalizesPureWhitespace() {
        assertEquals("", SyncHelper.normalizeRecoveryPassword(" \t\r\n "))
        assertEquals("  password  ", SyncHelper.normalizeRecoveryPassword("  password  "))
    }

    @Test
    fun passwordChangeUnionStartsWithCompleteLocalSnapshot() {
        val local = SyncSnapshot(
            connections = listOf(Connection("local", "local", "local.example", username = "root", lastModified = 1)),
            credentials = listOf(Credential("local-credential", password = "secret", lastModified = 1)),
            proxyNodes = listOf(ProxyNode("local-proxy", host = "proxy.example", updatedAt = 1)),
            quickCommands = """[{"name":"local","command":"date","last_modified":1}]""",
            aiProvidersRaw = """[{"id":"local-ai","updatedAt":1}]""",
            aiGlobalSettingsRaw = """{"currentProviderId":"local-ai","updatedAt":1}""",
            snapshotTime = 1,
        )
        val first = SyncSnapshot(
            connections = listOf(Connection("remote-a", "a", "a.example", username = "root", lastModified = 2)),
            credentials = emptyList(),
            snapshotTime = 2,
        )
        val second = SyncSnapshot(
            connections = listOf(Connection("remote-b", "b", "b.example", username = "root", lastModified = 3)),
            credentials = emptyList(),
            snapshotTime = 3,
        )

        val merged = SyncHelper.mergeSnapshotUnion(local, listOf(first, second))

        assertEquals(setOf("local", "remote-a", "remote-b"), merged.connections.map { it.id }.toSet())
        assertEquals(listOf("local-credential"), merged.credentials.map { it.id })
        assertEquals(listOf("local-proxy"), merged.proxyNodes.map { it.id })
        assertTrue(merged.quickCommands.contains("local"))
        assertTrue(merged.aiProvidersRaw.contains("local-ai"))
        assertTrue(merged.aiGlobalSettingsRaw.contains("local-ai"))
    }

    @Test
    fun passwordRewriteUploadsSameMergedSnapshotOncePerProvider() {
        val first = FakeSyncProvider()
        val second = FakeSyncProvider()
        val snapshot = SyncSnapshot(
            listOf(Connection("merged", "merged", "merged.example", username = "root")),
            emptyList(),
            snapshotTime = 42,
        )

        SyncHelper.syncProvidersTransaction(listOf(first, second), snapshot, "  spaced password  ")

        assertEquals(listOf(snapshot), first.uploadedSnapshots)
        assertEquals(listOf(snapshot), second.uploadedSnapshots)
        assertEquals(listOf("  spaced password  "), first.uploadedPasswords)
        assertEquals(listOf("  spaced password  "), second.uploadedPasswords)
    }

    @Test
    fun businessComparisonIgnoresSnapshotTimeStableIdOrderAndJsonObjectKeyOrder() {
        val first = SyncSnapshot(
            connections = listOf(
                Connection("a", "a", "a.example", username = "root", lastModified = 1),
                Connection("b", "b", "b.example", username = "root", lastModified = 2),
            ),
            credentials = emptyList(),
            aiProvidersRaw = """[{"id":"one","nested":{"a":1,"b":2}},{"id":"two"}]""",
            aiGlobalSettingsRaw = """{"a":1,"nested":{"x":true,"y":null}}""",
            snapshotTime = 1,
        )
        val second = first.copy(
            aiProvidersRaw = """[{"id":"two"},{"nested":{"b":2,"a":1},"id":"one"}]""",
            aiGlobalSettingsRaw = """{"nested":{"y":null,"x":true},"a":1}""",
            snapshotTime = 999,
        )

        assertTrue(SyncHelper.snapshotBusinessEqual(first, second))
        // 连接顺序即数据：仅顺序不同也必须判不等，否则纯顺序差异永远不会触发上传
        assertTrue(!SyncHelper.snapshotBusinessEqual(first, second.copy(connections = first.connections.reversed())))
        assertTrue(!SyncHelper.snapshotBusinessEqual(first.copy(quickCommands = """[{"name":"a"},{"name":"b"}]"""), second.copy(quickCommands = """[{"name":"b"},{"name":"a"}]""")))
    }

    @Test
    fun reorderLatestConnectionsKeepsServersFetchedDuringDrag() {
        fun conn(id: String, lm: Long = 1) = Connection(id, id, "$id.example", username = "root", lastModified = lm)
        val latest = listOf(conn("a", 10), conn("b", 10), conn("x", 150))
        // 拖动开始时的旧内存列表不含同步期间新拉到的 x，松手保存不能把它丢掉
        val draggedMemory = listOf(conn("b"), conn("a"))

        assertEquals(listOf("b", "a", "x"), reorderLatestConnections(latest, draggedMemory).map { it.id })
    }

    @Test
    fun planUploadsOnlyMissingOrDifferentProvidersAndKeepsFourActions() {
        val localItem = Connection("local", "local", "local.example", username = "root", lastModified = 20)
        val remoteItem = Connection("remote", "remote", "remote.example", username = "root", lastModified = 30)
        val local = SyncSnapshot(listOf(localItem), emptyList(), snapshotTime = 10)
        val same = local.copy(snapshotTime = 1)
        val different = SyncSnapshot(listOf(remoteItem), emptyList(), snapshotTime = 15)

        assertEquals("skip", SyncHelper.planSync(local, listOf(same), 10, 100).action)
        assertEquals("upload", SyncHelper.planSync(local, listOf(null), 10, 100).action)
        // lastSync=25 时本地-only item(lm=20) 会被启发式删除并写墓碑，因此云端也需上传 → merge，不是纯 download
        val downloadish = SyncHelper.planSync(local, listOf(SyncSnapshot(listOf(remoteItem), emptyList(), snapshotTime = 40)), 25, 100)
        assertEquals("merge", downloadish.action)
        assertEquals(listOf("remote"), downloadish.snapshot.connections.map { it.id })
        assertTrue(downloadish.snapshot.deletedConnections.any { it.id == "local" && it.deletedAt > 20 })
        val merged = SyncHelper.planSync(local, listOf(same, different, null), 10, 100)
        assertEquals("merge", merged.action)
        assertEquals(setOf(0, 1, 2), merged.uploadIndexes)
        assertEquals(setOf("local", "remote"), merged.snapshot.connections.map { it.id }.toSet())
    }

    @Test
    fun planKeepsNewestAiGlobalSettingsTimestamp() {
        val local = SyncSnapshot(
            emptyList(),
            emptyList(),
            aiGlobalSettingsRaw = """{"currentProviderId":"p","updatedAt":100}""",
        )
        val newerRemote = local.copy(
            aiGlobalSettingsRaw = """{"currentProviderId":"p","updatedAt":200}""",
        )

        val download = SyncHelper.planSync(local, listOf(newerRemote), lastSyncTime = 0, syncTime = 300)

        assertEquals(200L, JSONObject(download.snapshot.aiGlobalSettingsRaw).optLong("updatedAt"))
        assertEquals("download", download.action)
        assertTrue(download.uploadIndexes.isEmpty())

        val upload = SyncHelper.planSync(newerRemote, listOf(local), lastSyncTime = 0, syncTime = 300)

        assertEquals(200L, JSONObject(upload.snapshot.aiGlobalSettingsRaw).optLong("updatedAt"))
        assertEquals("upload", upload.action)
        assertEquals(setOf(0), upload.uploadIndexes)
    }

    @Test
    fun newerCloudSnapshotPropagatesDeletionIntoFinalSnapshot() {
        // 连接删除只信墓碑，不再靠 snapshot_time 二次过滤
        val deleted = Connection("deleted", "deleted", "deleted.example", username = "root", lastModified = 10)
        val kept = Connection("kept", "kept", "kept.example", username = "root", lastModified = 20)
        val local = SyncSnapshot(
            listOf(deleted, kept),
            emptyList(),
            deletedConnections = listOf(SyncTombstone("deleted", 30)),
            snapshotTime = 20,
        )
        val olderCloud = local.copy(snapshotTime = 21)
        val newerCloud = SyncSnapshot(
            listOf(kept),
            emptyList(),
            deletedConnections = listOf(SyncTombstone("deleted", 30)),
            snapshotTime = 30,
        )

        val plan = SyncHelper.planSync(local, listOf(olderCloud, newerCloud), 20, 40)

        assertEquals(listOf("kept"), plan.snapshot.connections.map { it.id })
        assertEquals(setOf(0), plan.uploadIndexes)
        assertEquals("merge", plan.action)
    }

    @Test
    fun switchProviderDoesNotDeleteByForeignLastSync() {
        val shared = Connection("shared", "shared", "shared.example", username = "root", lastModified = 100)
        val r2Only = Connection("r2-only", "r2", "r2.example", username = "root", lastModified = 150)
        val local = SyncSnapshot(listOf(shared, r2Only), emptyList(), deletedConnections = emptyList(), snapshotTime = 200)
        val remote = SyncSnapshot(listOf(shared), emptyList(), snapshotTime = 100)
        // WebDAV lastSync=0 (never synced) even if R2 lastSync was high
        val plan = SyncHelper.planSync(local, listOf(remote), lastSyncTime = 0, syncTime = 300)
        assertEquals(setOf("shared", "r2-only"), plan.snapshot.connections.map { it.id }.toSet())
    }

    @Test
    fun tombstonePropagatesExplicitDelete() {
        val keep = Connection("keep", "keep", "keep.example", username = "root", lastModified = 100)
        val drop = Connection("drop", "drop", "drop.example", username = "root", lastModified = 100)
        val local = SyncSnapshot(listOf(keep, drop), emptyList(), snapshotTime = 100)
        val remote = SyncSnapshot(
            listOf(keep),
            emptyList(),
            deletedConnections = listOf(SyncTombstone("drop", 500)),
            snapshotTime = 500,
        )
        // lastSync 必须 < drop.lastModified，否则会先按 lastSync 启发式删掉 drop
        val plan = SyncHelper.planSync(local, listOf(remote), lastSyncTime = 50, syncTime = 600)
        assertEquals(listOf("keep"), plan.snapshot.connections.map { it.id })
        assertEquals(500L, plan.snapshot.deletedConnections.first { it.id == "drop" }.deletedAt)
        // 远端已有相同墓碑时可能无需再上传该端；连接已按墓碑删除即可
        assertEquals("download", plan.action)
    }

    @Test
    fun hostPortDedupWritesTombstoneForDroppedId() {
        val b = Connection("id-B", "B", "1.2.3.4", username = "root", lastModified = 200)
        val a = Connection("id-A", "A", "1.2.3.4", username = "root", lastModified = 100)
        val local = SyncSnapshot(listOf(b), emptyList(), snapshotTime = 200)
        val remote = SyncSnapshot(listOf(a), emptyList(), snapshotTime = 100)
        val plan = SyncHelper.planSync(local, listOf(remote), lastSyncTime = 0, syncTime = 300)
        assertEquals(listOf("id-B"), plan.snapshot.connections.map { it.id })
        assertTrue(plan.snapshot.deletedConnections.any { it.id == "id-A" && it.deletedAt > 100 })
    }

    @Test
    fun inferredDeleteWritesTombstoneSoUploadIsNotEmpty() {
        // 复现 1.txt：本地按 lastSync 启发式删掉 drop，上传不得是「人没了、墓碑也空」
        val keep = Connection("keep", "keep", "keep.example", username = "root", lastModified = 100)
        val drop = Connection("drop", "drop", "drop.example", username = "root", lastModified = 100)
        val local = SyncSnapshot(listOf(keep, drop), emptyList(), snapshotTime = 200)
        val remote = SyncSnapshot(listOf(keep), emptyList(), deletedConnections = emptyList(), snapshotTime = 150)
        val plan = SyncHelper.planSync(local, listOf(remote), lastSyncTime = 150, syncTime = 300)
        assertEquals(listOf("keep"), plan.snapshot.connections.map { it.id })
        val tomb = plan.snapshot.deletedConnections.firstOrNull { it.id == "drop" }
        assertTrue(tomb != null && tomb.deletedAt > 100, "启发式删除必须写墓碑: ${plan.snapshot.deletedConnections}")
        assertTrue(plan.uploadIndexes.isNotEmpty(), "应上传带墓碑的合并结果")
    }

    @Test
    fun previewConflictLogicMatchesShouldDrop() {
        // 本地墓碑 drop@500，远端仍有 drop lm=100 → 冲突；lm=600 → 不冲突（远端更新）
        val tombs = listOf(SyncTombstone("drop", 500))
        val remoteOld = Connection("drop", "被删", "drop.example", username = "root", lastModified = 100)
        val remoteNew = Connection("drop", "被删", "drop.example", username = "root", lastModified = 600)
        val map = tombstoneMap(tombs)
        fun wouldDelete(c: Connection): Boolean {
            val at = map[c.id] ?: return false
            return at >= c.lastModified
        }
        assertTrue(wouldDelete(remoteOld))
        assertTrue(!wouldDelete(remoteNew))
    }

    @Test
    fun pruneWatermarkBlocksRemoteTombstoneRestore() {
        // 清理删除记录后 tombstonePrunedBefore 推进，远端旧墓碑不得再被并回来
        val keep = Connection("keep", "keep", "keep.example", username = "root", lastModified = 100)
        val local = SyncSnapshot(
            listOf(keep),
            emptyList(),
            deletedConnections = emptyList(),
            tombstonePrunedBefore = 500,
            snapshotTime = 600,
        )
        val remote = SyncSnapshot(
            listOf(keep),
            emptyList(),
            deletedConnections = listOf(SyncTombstone("old", 100)),
            snapshotTime = 700,
        )
        val plan = SyncHelper.planSync(local, listOf(remote), lastSyncTime = 50, syncTime = 800)
        assertTrue(plan.snapshot.deletedConnections.none { it.id == "old" }, "水位线应挡住旧墓碑: ${plan.snapshot.deletedConnections}")
        assertEquals(500L, plan.snapshot.tombstonePrunedBefore)
    }

    @Test
    fun snapshotBusinessEqualIncludesTombstones() {
        val base = SyncSnapshot(listOf(Connection("a", "a", "a.example", username = "root")), emptyList())
        val withTomb = base.copy(deletedConnections = listOf(SyncTombstone("gone", 1)))
        assertTrue(!SyncHelper.snapshotBusinessEqual(base, withTomb))
    }


    @Test
    fun connectionNormalizeMakesPcAndAndroidFormsEqual() {
        val pc = Connection(
            id = "1", name = "s", host = "h", port = 22, username = "u",
            password = "p", authMethod = "password", proxyMode = "direct", lastModified = 100,
        )
        val androidStyle = Connection(
            id = "1", name = "s", host = "h", port = 22, username = "u",
            password = "p", authMethod = "password", privateKey = "", passphrase = "", group = "",
            credentialId = "", proxyMode = "direct", proxyNodeId = "", proxyType = "socks5",
            proxyHost = "", proxyPort = 1080, proxyUsername = "", proxyPassword = "", lastModified = 100,
        )
        assertEquals(pc.normalizedForSync(), androidStyle.normalizedForSync())
        assertTrue(
            SyncHelper.snapshotBusinessEqual(
                SyncSnapshot(listOf(pc), emptyList()),
                SyncSnapshot(listOf(androidStyle), emptyList()),
            ),
        )
    }

    @Test
    fun pcOnlyFieldsSurviveJsonRoundTrip() {
        // PC 独有字段安卓无界面，必须原样透传：否则安卓同步一轮后把 PC 的配置抹成默认值
        val json = JSONObject(
            """
            {"id":"1","name":"s","host":"h","port":22,"username":"u","authMethod":"password",
             "terminalInitPath":"/opt","fileManagerInitPath":"/srv","terminalEncoding":"gbk",
             "last_modified":100}
            """.trimIndent(),
        )
        val parsed = json.toConnection()
        assertEquals("/opt", parsed.terminalInitPath)
        assertEquals("/srv", parsed.fileManagerInitPath)
        assertEquals("gbk", parsed.terminalEncoding)

        val reserialized = parsed.toJson()
        assertEquals("/opt", reserialized.optString("terminalInitPath"))
        assertEquals("/srv", reserialized.optString("fileManagerInitPath"))
        assertEquals("gbk", reserialized.optString("terminalEncoding"))
    }

    @Test
    fun terminalEncodingNormalizesToUtf8LikePc() {
        // 缺字段（安卓旧包/PC omitempty）与显式 utf-8 必须同形，否则每轮同步都判不等而白传
        val missing = JSONObject("""{"id":"1","host":"h","username":"u"}""").toConnection()
        assertEquals("utf-8", missing.terminalEncoding)
        assertEquals("utf-8", missing.copy(terminalEncoding = "UTF8").normalizedForSync().terminalEncoding)
        assertEquals("gbk", missing.copy(terminalEncoding = " GBK ").normalizedForSync().terminalEncoding)
        assertTrue(
            SyncHelper.snapshotBusinessEqual(
                SyncSnapshot(listOf(missing), emptyList()),
                SyncSnapshot(listOf(missing.copy(terminalEncoding = "utf-8")), emptyList()),
            ),
        )
    }

    @Test
    fun quickCommandsExpandedIgnoredInBusinessEqual() {
        val a = """[{"type":"group","name":"面板安装","expanded":true,"children":[{"name":"宝塔","command":"x","last_modified":1}],"last_modified":1}]"""
        val b = """[{"type":"group","name":"面板安装","expanded":false,"children":[{"name":"宝塔","command":"x","last_modified":1}],"last_modified":1}]"""
        assertTrue(
            SyncHelper.snapshotBusinessEqual(
                SyncSnapshot(emptyList(), emptyList(), quickCommands = a),
                SyncSnapshot(emptyList(), emptyList(), quickCommands = b),
            ),
        )
        val c = """[{"type":"group","name":"面板安装","expanded":false,"children":[{"name":"宝塔","command":"y","last_modified":1}],"last_modified":1}]"""
        assertTrue(
            !SyncHelper.snapshotBusinessEqual(
                SyncSnapshot(emptyList(), emptyList(), quickCommands = a),
                SyncSnapshot(emptyList(), emptyList(), quickCommands = c),
            ),
        )
    }

    @Test
    fun planSyncSkipsWhenOnlySerializationDiffers() {
        val local = SyncSnapshot(
            connections = listOf(
                Connection(
                    id = "1", name = "s", host = "h", port = 22, username = "u",
                    password = "p", authMethod = "password", proxyMode = "direct", lastModified = 100,
                ),
            ),
            credentials = emptyList(),
            quickCommands = """[{"type":"group","name":"g","expanded":true,"children":[],"last_modified":1}]""",
            snapshotTime = 10,
        )
        val remote = SyncSnapshot(
            connections = listOf(
                Connection(
                    id = "1", name = "s", host = "h", port = 22, username = "u",
                    password = "p", authMethod = "password", privateKey = "", passphrase = "",
                    proxyMode = "direct", proxyType = "socks5", proxyPort = 1080, lastModified = 100,
                ),
            ),
            credentials = emptyList(),
            quickCommands = """[{"type":"group","name":"g","expanded":false,"children":[],"last_modified":1}]""",
            snapshotTime = 20,
        )
        val plan = SyncHelper.planSync(local, listOf(remote), lastSyncTime = 50, syncTime = 100)
        assertEquals("skip", plan.action)
        assertTrue(plan.uploadIndexes.isEmpty())
    }

    @Test
    fun moveConnectionAdjacentReordersDownAndUp() {
        fun conn(id: String) = Connection(id, id, "$id.example", username = "root")
        val list = listOf(conn("a"), conn("b"), conn("c"))

        // 向下拖到下一行：插到目标之后
        assertEquals(listOf("b", "a", "c"), moveConnectionAdjacent(list, "a", "b").map { it.id })
        // 向上拖到上一行：插到目标之前
        assertEquals(listOf("a", "c", "b"), moveConnectionAdjacent(list, "c", "b").map { it.id })
        // 跨多行向下（逐行换位两次）
        val down = moveConnectionAdjacent(moveConnectionAdjacent(list, "a", "b"), "a", "c")
        assertEquals(listOf("b", "c", "a"), down.map { it.id })
    }

    @Test
    fun moveConnectionAdjacentSwapsWithinSameGroupSlots() {
        // 交错分组：拖 a 到 c 只交换 G1 槽位，G2 的 b 保持原位，组位置不漂移
        val list = listOf(
            Connection("a", "a", "a.example", username = "root", group = "G1"),
            Connection("b", "b", "b.example", username = "root", group = "G2"),
            Connection("c", "c", "c.example", username = "root", group = "G1"),
        )

        assertEquals(listOf("c", "b", "a"), moveConnectionAdjacent(list, "a", "c").map { it.id })
        // 跨组目标不在同组槽位 → 原样返回
        assertEquals(listOf("a", "b", "c"), moveConnectionAdjacent(list, "a", "b").map { it.id })
    }

    @Test
    fun sameRelativeOrderComparesOnlyCommonIds() {
        // 共同 ID 相对顺序一致 → 视为本地顺序胜出（单侧新增项不影响判定）
        assertTrue(sameRelativeOrder(listOf("a", "b"), listOf("a", "b", "x")))
        // 远端把共同项换位 → 采用远端顺序
        assertTrue(!sameRelativeOrder(listOf("a", "b"), listOf("b", "a")))
        // 空集合不构成「远端更新」
        assertTrue(sameRelativeOrder(emptyList(), listOf("x")))
        assertTrue(sameRelativeOrder(listOf("a"), emptyList()))
    }

    @Test
    fun mergeConnectionsOrderFollowsNewerSide() {
        fun conn(id: String, lm: Long) = Connection(id, id, "$id.example", username = "root", lastModified = lm)
        val local = listOf(conn("1", 100), conn("2", 100), conn("3", 100))
        val remote = listOf(conn("3", 200), conn("1", 200), conn("2", 200))

        // 远端重排会 bump 全部 lastModified，顺序骨架应取远端
        assertEquals(
            listOf("3", "1", "2"),
            SyncHelper.mergeConnections(local, remote, 50).connections.map { it.id },
        )
        // 本地更新时顺序骨架仍取本地
        val newerLocal = listOf(conn("1", 300), conn("2", 300), conn("3", 300))
        assertEquals(
            listOf("1", "2", "3"),
            SyncHelper.mergeConnections(newerLocal, remote, 50).connections.map { it.id },
        )
    }

    @Test
    fun legacyGroupOrderMigratesIntoConnectionOrder() {
        val a = Connection("a", "a", "a.example", username = "root", group = "G2", lastModified = 1)
        val b = Connection("b", "b", "b.example", username = "root", lastModified = 1)
        val c = Connection("c", "c", "c.example", username = "root", group = "G1", lastModified = 1)
        val d = Connection("d", "d", "d.example", username = "root", group = "G2", lastModified = 1)

        val migrated = applyLegacyGroupOrder(listOf(a, b, c, d), listOf("G1"))

        // G1（旧顺序）→ G2（按名称）→ 未分组放最后，组内保持原顺序
        assertEquals(listOf("c", "a", "d", "b"), migrated.map { it.id })
        // 迁移不得改 lastModified，否则旧偏好会冒充最新覆盖其它端已排好的顺序
        assertTrue(migrated.all { it.lastModified == 1L })
    }

    @Test
    fun legacyGroupOrderKeepsUngroupedPositionFromLocalizedLabel() {
        val a = Connection("a", "a", "a.example", username = "root", group = "G2", lastModified = 1)
        val b = Connection("b", "b", "b.example", username = "root", lastModified = 1)
        val c = Connection("c", "c", "c.example", username = "root", group = "G1", lastModified = 1)

        // 旧版把未分组的本地化标签当分组键保存：应还原到原本位置而不是固定追加到末尾
        val migrated = applyLegacyGroupOrder(listOf(a, b, c), listOf("未分组", "G1"), "未分组")

        assertEquals(listOf("b", "c", "a"), migrated.map { it.id })
    }

}
