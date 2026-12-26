package com.wmwlwmwl.lumeterm

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class WebDavConfig(
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val remotePath: String = "/LumeTerm/",
    val maxBackups: Int = 0,
)

data class R2Config(
    val accessKeyId: String = "",
    val secretAccessKey: String = "",
    val bucket: String = "",
    val endpoint: String = "",
    val region: String = "auto",
    val prefix: String = "LumeTerm/",
    val maxBackups: Int = 0,
)

data class FtpConfig(
    val mode: String = FTP_MODE_EXPLICIT_TLS,
    val host: String = "",
    val port: Int = 21,
    val username: String = "",
    val password: String = "",
    val remoteDir: String = "/LumeTerm/",
    val maxBackups: Int = 0,
)

data class SftpConfig(
    val host: String = "",
    val port: Int = 22,
    val username: String = "",
    val password: String = "",
    val privateKey: String = "",
    val passphrase: String = "",
    val remoteDir: String = "/LumeTerm/",
    val maxBackups: Int = 0,
)

const val PENDING_SIDE_REMOTE = "remote"
const val PENDING_SIDE_LOCAL = "local"
const val PENDING_LOCAL_IDENTITY = "local"
const val PENDING_NOTE_PLACEHOLDER = "placeholder"
const val PENDING_NOTE_PIN = "pin"
const val PENDING_NOTE_STAGING = "staging"

data class PendingCommit(
    val id: String,
    val side: String,
    val target: String,
    val oldPath: String = "",
    val tempPath: String = "",
    val note: String = "",
)

class LocalStore(context: Context) {
    companion object {
        // 进程级共享：Activity 重建（如切换语言）后新旧 LocalStore 实例仍共用同一代次与锁
        private val syncDataVersion = java.util.concurrent.atomic.AtomicLong(0)
        // 代次核对与提交同一临界区：同步回写旧快照时不能插进用户刚完成的保存
        private val dataLock = Any()
        // 进程内仍在提交的待确认记录：页面重建后新页面不能提前清除旧页面尚未结束的提交记录
        private val activePendingCommits = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        fun markPendingCommitActive(id: String) {
            activePendingCommits.add(id)
        }

        fun clearPendingCommitActive(id: String) {
            activePendingCommits.remove(id)
        }

        fun isPendingCommitActive(id: String): Boolean = activePendingCommits.contains(id)
    }

    private val prefs = context.getSharedPreferences("lumin_lite", Context.MODE_PRIVATE)

    fun dataVersion(): Long = syncDataVersion.get()

    private fun bumpSyncDataVersion() {
        syncDataVersion.incrementAndGet()
    }

    private fun keystoreSecretKey(): SecretKey {
        val alias = "lumin_sync_recovery_password"
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun encryptSecret(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystoreSecretKey())
        val payload = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    private fun decryptSecret(value: String): String {
        val payload = Base64.decode(value, Base64.NO_WRAP)
        require(payload.size > 28) { "加密数据格式无效" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keystoreSecretKey(), GCMParameterSpec(128, payload.copyOfRange(0, 12)))
        return String(cipher.doFinal(payload.copyOfRange(12, payload.size)), Charsets.UTF_8)
    }

    private fun loadSensitive(key: String): String {
        prefs.getString("${key}_enc", "").orEmpty().takeIf { it.isNotBlank() }?.let { return decryptSecret(it) }
        val legacy = prefs.getString(key, "").orEmpty()
        if (legacy.isNotBlank()) saveSensitive(key, legacy)
        return legacy
    }

    private fun saveSensitive(key: String, value: String) {
        check(prefs.edit().putString("${key}_enc", if (value.isBlank()) "" else encryptSecret(value)).remove(key).commit()) {
            "本地数据保存失败"
        }
    }

    fun saveSnapshot(
        snapshot: SyncSnapshot,
        lastSyncTime: Long? = null,
        lastSyncProvider: String? = null,
        expectVersion: Long? = null,
    ): Boolean {
        synchronized(dataLock) {
            // 代次核对与写入同一临界区：期间用户保存过连接/排序就拒绝，避免旧快照覆盖新改动
            if (expectVersion != null && syncDataVersion.get() != expectVersion) return false
            val editor = prefs.edit()
            // 值没变就不重加密：同步在每次增删改后都会触发，AES-GCM 重算全部字段是固定开销
            putSecretIfChanged(editor, "connections_enc", connectionsToJson(snapshot.connections))
            putSecretIfChanged(editor, "credentials_enc", credentialsToJson(snapshot.credentials))
            putSecretIfChanged(editor, "proxy_nodes_enc", proxyNodesToJson(snapshot.proxyNodes))
            putSecretIfChanged(editor, "quick_commands_enc", snapshot.quickCommands)
            putSecretIfChanged(editor, "ai_providers_enc", snapshot.aiProvidersRaw)
            putSecretIfChanged(editor, "ai_global_settings_enc", snapshot.aiGlobalSettingsRaw)
            editor
                .putString(
                    "sync_tombstones",
                    tombstonesStoreToJson(
                        snapshot.deletedConnections,
                        snapshot.deletedCredentials,
                        maxOf(snapshot.tombstonePrunedBefore, loadTombstonePrunedBefore()),
                    ),
                )
                .putLong("snapshot_time", snapshot.snapshotTime)
                .remove("connections").remove("credentials").remove("proxy_nodes")
                .remove("quick_commands").remove("ai_providers").remove("ai_global_settings")
            lastSyncTime?.let { ts ->
                val provider = lastSyncProvider?.trim().orEmpty()
                if (provider.isNotBlank()) {
                    putLastSyncTime(editor, provider, ts)
                } else {
                    // 兼容旧调用：无 provider 时只写 max 展示值
                    editor.putLong("last_sync_time", ts)
                }
            }
            return editor.commit()
        }
    }

    /** 字段未变（明文相同）则复用已有密文，不重跑 AES-GCM；无值写空串。 */
    private fun putSecretIfChanged(editor: android.content.SharedPreferences.Editor, key: String, plain: String) {
        val value = plain.takeIf { it.isNotBlank() } ?: run {
            editor.putString(key, "")
            return
        }
        val existing = prefs.getString(key, "").orEmpty()
        if (existing.isNotBlank()) {
            val same = runCatching { decryptSecret(existing) == value }.getOrDefault(false)
            if (same) return
        }
        editor.putString(key, encryptSecret(value))
    }

    fun loadConnections(): List<Connection> = connectionsFromJson(loadSensitive("connections"))

    fun saveConnections(connections: List<Connection>) {
        synchronized(dataLock) {
            saveSensitive("connections", connectionsToJson(connections))
            bumpSyncDataVersion()
        }
    }

    fun loadCredentials(): List<Credential> = credentialsFromJson(loadSensitive("credentials"))

    fun saveCredentials(credentials: List<Credential>) {
        synchronized(dataLock) {
            saveSensitive("credentials", credentialsToJson(credentials))
            bumpSyncDataVersion()
        }
    }

    fun loadProxyNodes(): List<ProxyNode> = proxyNodesFromJson(loadSensitive("proxy_nodes"))

    fun saveProxyNodes(proxyNodes: List<ProxyNode>) {
        synchronized(dataLock) {
            saveSensitive("proxy_nodes", proxyNodesToJson(proxyNodes))
            bumpSyncDataVersion()
        }
    }

    fun loadQuickCommandsRaw(): String = loadSensitive("quick_commands")

    fun saveQuickCommandsRaw(json: String) {
        synchronized(dataLock) {
            saveSensitive("quick_commands", json)
            bumpSyncDataVersion()
        }
    }

    fun loadAiProvidersRaw(): String = loadSensitive("ai_providers")

    fun saveAiProvidersRaw(raw: String) {
        synchronized(dataLock) {
            saveSensitive("ai_providers", raw)
            bumpSyncDataVersion()
        }
    }

    fun loadAiGlobalSettingsRaw(): String = loadSensitive("ai_global_settings")

    fun saveAiGlobalSettingsRaw(raw: String) {
        synchronized(dataLock) {
            saveSensitive("ai_global_settings", raw)
            bumpSyncDataVersion()
        }
    }

    /** 旧版分组顺序偏好（待同步判定后再决定采用或放弃）。 */
    fun loadPendingLegacyGroupOrder(): List<String> = loadGroupOrder()

    /** 旧偏好迁移的判定基准：首次判定时的本地连接 ID 顺序，避免后续拉到的新顺序被当成“没变”。 */
    fun loadLegacyGroupOrderBaseline(): List<String> {
        val json = prefs.getString("group_order_baseline", "") ?: ""
        if (json.isBlank()) return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return List(array.length()) { array.optString(it) }.filter { it.isNotBlank() }
    }

    fun saveLegacyGroupOrderBaseline(ids: List<String>) {
        val array = JSONArray()
        ids.forEach { array.put(it) }
        prefs.edit().putString("group_order_baseline", array.toString()).apply()
    }

    fun clearLegacyGroupOrder() {
        prefs.edit().remove("group_order").remove("group_order_baseline").apply()
    }

    private fun loadGroupOrder(): List<String> {
        val json = prefs.getString("group_order", "") ?: ""
        if (json.isBlank()) return emptyList()
        val array = JSONArray(json)
        return List(array.length()) { array.optString(it) }.filter { it.isNotBlank() }
    }

    fun loadAppLanguage(): String = normalizeAppLanguage(prefs.getString("app_language", APP_LANGUAGE_ZH_CN))

    fun saveAppLanguage(language: String) {
        prefs.edit().putString("app_language", normalizeAppLanguage(language)).apply()
    }

    fun loadAppTheme(): String = normalizeAppTheme(prefs.getString("app_theme", THEME_SYSTEM))

    fun saveAppTheme(theme: String) {
        prefs.edit().putString("app_theme", normalizeAppTheme(theme)).apply()
    }

    fun loadShowInputBar() = prefs.getBoolean("terminal_show_input_bar", true)

    fun saveShowInputBar(show: Boolean) {
        prefs.edit().putBoolean("terminal_show_input_bar", show).apply()
    }

    fun loadHideSensitive() = prefs.getBoolean("hide_sensitive", false)

    fun saveHideSensitive(hide: Boolean) {
        prefs.edit().putBoolean("hide_sensitive", hide).apply()
    }

    /** 应用诊断日志，默认开启 */
    fun loadAppLogEnabled(): Boolean = prefs.getBoolean("app_log_enabled", true)

    fun saveAppLogEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("app_log_enabled", enabled).apply()
    }

    fun loadMigrationGuideDismissed(): Boolean = prefs.getBoolean("migration_guide_dismissed", false)

    fun saveMigrationGuideDismissed() {
        prefs.edit().putBoolean("migration_guide_dismissed", true).apply()
    }

    fun loadPendingCommits(identity: String): List<PendingCommit> {
        val raw = prefs.getString("pending_commits_${identity.trim()}", "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = obj.optString("id")
                val target = obj.optString("target")
                if (id.isBlank() || target.isBlank()) {
                    null
                } else {
                    PendingCommit(
                        id = id,
                        side = obj.optString("side").ifBlank { PENDING_SIDE_REMOTE },
                        target = target,
                        oldPath = obj.optString("old_path"),
                        tempPath = obj.optString("temp_path"),
                        note = obj.optString("note"),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    /** 同一端点与账号下其他主机密钥的待核对记录；主机密钥更换后仍提示用户通过可信途径核对旧目标 */
    fun loadPendingCommitsForEndpoint(host: String, port: Int, username: String): List<Pair<String, PendingCommit>> {
        val prefix = "pending_commits_${host}:${port}:${username}|"
        return prefs.all.keys.asSequence()
            .filter { it.startsWith(prefix) }
            .flatMap { key ->
                val identity = key.removePrefix("pending_commits_")
                loadPendingCommits(identity).asSequence().map { identity to it }
            }
            .toList()
    }

    fun addPendingCommit(identity: String, commit: PendingCommit): Boolean = synchronized(dataLock) {
        runCatching {
            val key = "pending_commits_${identity.trim()}"
            val list = loadPendingCommits(identity) + commit
            prefs.edit().putString(key, pendingCommitsJson(list)).commit()
        }.getOrDefault(false)
    }

    fun updatePendingCommit(identity: String, commit: PendingCommit): Boolean = synchronized(dataLock) {
        runCatching {
            val key = "pending_commits_${identity.trim()}"
            val list = loadPendingCommits(identity)
            if (list.none { it.id == commit.id }) {
                false
            } else {
                prefs.edit().putString(key, pendingCommitsJson(list.map { if (it.id == commit.id) commit else it })).commit()
            }
        }.getOrDefault(false)
    }

    fun removePendingCommit(identity: String, id: String): Boolean = synchronized(dataLock) {
        clearPendingCommitActive(id)
        runCatching {
            val key = "pending_commits_${identity.trim()}"
            val list = loadPendingCommits(identity).filter { it.id != id }
            val editor = prefs.edit()
            if (list.isEmpty()) editor.remove(key) else editor.putString(key, pendingCommitsJson(list))
            editor.commit()
        }.getOrDefault(false)
    }

    private fun pendingCommitsJson(list: List<PendingCommit>): String {
        val arr = org.json.JSONArray()
        for (item in list) {
            arr.put(
                org.json.JSONObject()
                    .put("id", item.id)
                    .put("side", item.side)
                    .put("target", item.target)
                    .put("old_path", item.oldPath)
                    .put("temp_path", item.tempPath)
                    .put("note", item.note),
            )
        }
        return arr.toString()
    }

    fun loadTerminalFontSize() = prefs.getInt("terminal_font_size", 8)

    fun saveTerminalFontSize(size: Int) {
        prefs.edit().putInt("terminal_font_size", size.coerceIn(1, 30)).apply()
    }

    fun loadWebDavConfig() = WebDavConfig(
        url = loadSensitive("webdav_url"),
        username = loadSensitive("webdav_username"),
        password = loadSensitive("webdav_password"),
        remotePath = prefs.getString("webdav_remote_path", "/LumeTerm/") ?: "/LumeTerm/",
        maxBackups = prefs.getInt("webdav_max_backups", 0),
    )

    fun saveWebDavConfig(config: WebDavConfig) {
        saveSensitive("webdav_url", config.url)
        saveSensitive("webdav_username", config.username)
        saveSensitive("webdav_password", config.password)
        prefs.edit().putString("webdav_remote_path", config.remotePath).putInt("webdav_max_backups", config.maxBackups).apply()
    }

    fun loadR2Config() = R2Config(
        accessKeyId = loadSensitive("r2_access_key_id"),
        secretAccessKey = loadSensitive("r2_secret_access_key"),
        bucket = prefs.getString("r2_bucket", "") ?: "",
        endpoint = prefs.getString("r2_endpoint", "") ?: "",
        region = prefs.getString("r2_region", "auto") ?: "auto",
        prefix = prefs.getString("r2_prefix", "LumeTerm/") ?: "LumeTerm/",
        maxBackups = prefs.getInt("r2_max_backups", 0),
    )

    fun saveR2Config(config: R2Config) {
        saveSensitive("r2_access_key_id", config.accessKeyId)
        saveSensitive("r2_secret_access_key", config.secretAccessKey)
        prefs.edit()
            .putString("r2_bucket", config.bucket)
            .putString("r2_endpoint", config.endpoint)
            .putString("r2_region", config.region)
            .putString("r2_prefix", config.prefix)
            .putInt("r2_max_backups", config.maxBackups)
            .apply()
    }

    fun loadLastSyncTime(): Long = loadLastSyncTimeMap().values.maxOrNull() ?: 0L

    fun loadLastSyncTime(provider: String): Long {
        val key = provider.trim()
        if (key.isBlank()) return 0L
        return loadLastSyncTimeMap()[key] ?: 0L
    }

    fun loadLastSyncTimeMin(providers: Collection<String>): Long {
        if (providers.isEmpty()) return 0L
        val map = loadLastSyncTimeMap()
        var min: Long? = null
        for (raw in providers) {
            val p = raw.trim()
            if (p.isBlank()) return 0L
            val t = map[p] ?: 0L
            if (t <= 0L) return 0L
            min = if (min == null) t else minOf(min, t)
        }
        return min ?: 0L
    }

    fun saveLastSyncTime(time: Long) {
        // 兼容旧调用：仅更新 UI 展示用最大值，不绑定后端
        if (time > 0L) prefs.edit().putLong("last_sync_time", time).apply()
    }

    fun saveLastSyncTime(provider: String, time: Long) {
        val key = provider.trim()
        if (key.isBlank() || time <= 0L) return
        val editor = prefs.edit()
        putLastSyncTime(editor, key, time)
        editor.apply()
    }

    fun saveLastSyncTimes(providers: Collection<String>, time: Long) {
        if (time <= 0L || providers.isEmpty()) return
        val editor = prefs.edit()
        var changed = false
        for (raw in providers) {
            val key = raw.trim()
            if (key.isBlank()) continue
            putLastSyncTime(editor, key, time)
            changed = true
        }
        if (changed) editor.apply()
    }

    private fun putLastSyncTime(editor: android.content.SharedPreferences.Editor, provider: String, time: Long) {
        val map = loadLastSyncTimeMap().toMutableMap()
        map[provider] = time
        editor.putString("last_sync_times", JSONObject(map.mapValues { it.value }).toString())
        editor.putLong("last_sync_time", map.values.maxOrNull() ?: time)
    }

    private fun loadLastSyncTimeMap(): Map<String, Long> {
        val raw = prefs.getString("last_sync_times", "").orEmpty().trim()
        if (raw.isNotBlank()) {
            return runCatching {
                val obj = JSONObject(raw)
                val out = linkedMapOf<String, Long>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optLong(k, 0L)
                    if (k.isNotBlank() && v > 0L) out[k] = v
                }
                out
            }.getOrDefault(emptyMap())
        }
        // 旧版全局数字：无法区分后端，直接丢弃，避免 R2 lastSync 污染 WebDAV 删除判定
        return emptyMap()
    }

    data class TombstoneStore(
        val connections: List<SyncTombstone> = emptyList(),
        val credentials: List<SyncTombstone> = emptyList(),
        val prunedBefore: Long = 0L,
    )

    fun loadTombstoneStore(): TombstoneStore {
        val raw = prefs.getString("sync_tombstones", "").orEmpty()
        if (raw.isBlank()) return TombstoneStore()
        return runCatching {
            val obj = JSONObject(raw)
            TombstoneStore(
                connections = tombstonesFromJsonArray(obj.optJSONArray("connections")),
                credentials = tombstonesFromJsonArray(obj.optJSONArray("credentials")),
                prunedBefore = obj.optLong("pruned_before", 0L),
            )
        }.getOrDefault(TombstoneStore())
    }

    fun loadSyncTombstones(): Pair<List<SyncTombstone>, List<SyncTombstone>> {
        val store = loadTombstoneStore()
        return filterTombstonesNotBefore(store.connections, store.prunedBefore) to
            filterTombstonesNotBefore(store.credentials, store.prunedBefore)
    }

    fun loadTombstonePrunedBefore(): Long = loadTombstoneStore().prunedBefore

    fun saveSyncTombstones(
        connections: List<SyncTombstone>,
        credentials: List<SyncTombstone>,
        prunedBefore: Long = loadTombstonePrunedBefore(),
    ) {
        prefs.edit().putString("sync_tombstones", tombstonesStoreToJson(connections, credentials, prunedBefore)).apply()
    }

    fun loadTombstoneStats(): Pair<Int, Int> {
        val (c, r) = loadSyncTombstones()
        return tombstoneMap(c).size to tombstoneMap(r).size
    }

    fun addConnectionTombstones(ids: Collection<String>, deletedAt: Long = System.currentTimeMillis()) {
        if (deletedAt <= 0L || ids.isEmpty()) return
        val store = loadTombstoneStore()
        var at = deletedAt
        if (at <= store.prunedBefore) at = store.prunedBefore + 1
        val map = tombstoneMap(store.connections).toMutableMap()
        var changed = false
        for (raw in ids) {
            val id = raw.trim()
            if (id.isBlank()) continue
            val prev = map[id]
            if (prev == null || at > prev) {
                map[id] = at
                changed = true
            }
        }
        if (changed) saveSyncTombstones(tombstonesFromMap(map), store.credentials, store.prunedBefore)
    }

    fun addCredentialTombstones(ids: Collection<String>, deletedAt: Long = System.currentTimeMillis()) {
        if (deletedAt <= 0L || ids.isEmpty()) return
        val store = loadTombstoneStore()
        var at = deletedAt
        if (at <= store.prunedBefore) at = store.prunedBefore + 1
        val map = tombstoneMap(store.credentials).toMutableMap()
        var changed = false
        for (raw in ids) {
            val id = raw.trim()
            if (id.isBlank()) continue
            val prev = map[id]
            if (prev == null || at > prev) {
                map[id] = at
                changed = true
            }
        }
        if (changed) saveSyncTombstones(store.connections, tombstonesFromMap(map), store.prunedBefore)
    }

    fun clearConnectionTombstones(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val store = loadTombstoneStore()
        val map = tombstoneMap(store.connections).toMutableMap()
        var changed = false
        for (raw in ids) {
            val id = raw.trim()
            if (map.remove(id) != null) changed = true
        }
        if (changed) saveSyncTombstones(tombstonesFromMap(map), store.credentials, store.prunedBefore)
    }

    fun clearCredentialTombstones(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val store = loadTombstoneStore()
        val map = tombstoneMap(store.credentials).toMutableMap()
        var changed = false
        for (raw in ids) {
            val id = raw.trim()
            if (map.remove(id) != null) changed = true
        }
        if (changed) saveSyncTombstones(store.connections, tombstonesFromMap(map), store.prunedBefore)
    }

    private fun tombstonesStoreToJson(
        connections: List<SyncTombstone>,
        credentials: List<SyncTombstone>,
        prunedBefore: Long = 0L,
    ): String =
        JSONObject()
            .put("connections", tombstonesToJsonArray(connections))
            .put("credentials", tombstonesToJsonArray(credentials))
            .put("pruned_before", prunedBefore)
            .toString()

    fun loadSyncMode(): String = prefs.getString("sync_mode", "all") ?: "all"
    fun saveSyncMode(mode: String) = prefs.edit().putString("sync_mode", mode).apply()

    fun loadAutoSyncEnabled(): Boolean = prefs.getBoolean("auto_sync_enabled", false)
    fun saveAutoSyncEnabled(enabled: Boolean) = prefs.edit().putBoolean("auto_sync_enabled", enabled).apply()

    fun loadRecoveryPassword(): String = loadSensitive("sync_recovery_password")

    fun saveRecoveryPassword(password: String) = saveSensitive("sync_recovery_password", password)

    fun hasRecoveryPassword(): Boolean = loadRecoveryPassword().isNotBlank()

    fun loadSnapshotTime(): Long = prefs.getLong("snapshot_time", 0L)
    fun saveSnapshotTime(time: Long) = prefs.edit().putLong("snapshot_time", time).apply()

    fun loadFtpConfig() = FtpConfig(
        mode = normalizeFtpMode(prefs.getString("ftp_mode", FTP_MODE_EXPLICIT_TLS).orEmpty()),
        host = loadSensitive("ftp_host"),
        port = prefs.getInt("ftp_port", 21),
        username = loadSensitive("ftp_username"),
        password = loadSensitive("ftp_password"),
        remoteDir = prefs.getString("ftp_remote_dir", "/LumeTerm/") ?: "/LumeTerm/",
        maxBackups = prefs.getInt("ftp_max_backups", 0),
    )

    fun saveFtpConfig(config: FtpConfig) {
        saveSensitive("ftp_host", config.host)
        saveSensitive("ftp_username", config.username)
        saveSensitive("ftp_password", config.password)
        prefs.edit()
            .putString("ftp_mode", normalizeFtpMode(config.mode))
            .putInt("ftp_port", config.port)
            .putString("ftp_remote_dir", config.remoteDir)
            .putInt("ftp_max_backups", config.maxBackups)
            .apply()
    }

    fun loadSftpConfig() = SftpConfig(
        host = loadSensitive("sftp_host"),
        port = prefs.getInt("sftp_port", 22),
        username = loadSensitive("sftp_username"),
        password = loadSensitive("sftp_password"),
        privateKey = loadSensitive("sftp_private_key"),
        passphrase = loadSensitive("sftp_passphrase"),
        remoteDir = prefs.getString("sftp_remote_dir", "/LumeTerm/") ?: "/LumeTerm/",
        maxBackups = prefs.getInt("sftp_max_backups", 0),
    )

    fun saveSftpConfig(config: SftpConfig) {
        saveSensitive("sftp_host", config.host)
        saveSensitive("sftp_username", config.username)
        saveSensitive("sftp_password", config.password)
        saveSensitive("sftp_private_key", config.privateKey)
        saveSensitive("sftp_passphrase", config.passphrase)
        prefs.edit()
            .putInt("sftp_port", config.port)
            .putString("sftp_remote_dir", config.remoteDir)
            .putInt("sftp_max_backups", config.maxBackups)
            .apply()
    }

    fun loadKnownHostFingerprint(host: String, port: Int): String = loadEndpointFingerprint("ssh_known_host_fingerprints", host, port)

    fun saveKnownHostFingerprint(host: String, port: Int, fingerprint: String) = saveEndpointFingerprint("ssh_known_host_fingerprints", host, port, fingerprint)

    fun loadFtpsCertificatePin(host: String, port: Int): String = loadEndpointFingerprint("ftps_certificate_pins", host, port)

    fun saveFtpsCertificatePin(host: String, port: Int, fingerprint: String) = saveEndpointFingerprint("ftps_certificate_pins", host, port, fingerprint)

    private fun loadEndpointFingerprint(prefKey: String, host: String, port: Int): String {
        val json = prefs.getString(prefKey, "{}") ?: "{}"
        val obj = JSONObject(json)
        val normalized = endpointTrustKey(host, port)
        obj.optString(normalized, "").takeIf { it.isNotBlank() }?.let { return it }
        val legacy = "${host.trim()}:$port"
        val value = obj.optString(legacy, "")
        if (value.isNotBlank() && legacy != normalized) saveEndpointFingerprint(prefKey, host, port, value)
        return value
    }

    private fun saveEndpointFingerprint(prefKey: String, host: String, port: Int, fingerprint: String) {
        val json = prefs.getString(prefKey, "{}") ?: "{}"
        val obj = JSONObject(json)
        obj.put(endpointTrustKey(host, port), fingerprint)
        prefs.edit().putString(prefKey, obj.toString()).apply()
    }

    internal fun endpointTrustKey(host: String, port: Int): String {
        val normalizedHost = host.trim().removePrefix("[").removeSuffix("]").lowercase(Locale.ROOT)
        val bracketed = if (normalizedHost.contains(':')) "[$normalizedHost]" else normalizedHost
        return "$bracketed:$port"
    }
}
