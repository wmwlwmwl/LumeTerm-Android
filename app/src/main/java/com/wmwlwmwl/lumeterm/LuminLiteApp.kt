package com.wmwlwmwl.lumeterm

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import sh.calvin.reorderable.rememberReorderableLazyListState

@Composable
fun LuminLiteApp(
    store: LocalStore,
    requestedSessionId: String?,
    appLanguage: String,
    appTheme: String,
    runStartupSync: Boolean,
    onAppLanguageChange: (String) -> Unit,
    onAppThemeChange: (String) -> Unit,
) {
    var connections by remember { mutableStateOf(store.loadConnections()) }
    var credentials by remember { mutableStateOf(store.loadCredentials()) }
    var proxyNodes by remember { mutableStateOf(store.loadProxyNodes()) }
    var quickCommandsRaw by remember { mutableStateOf(store.loadQuickCommandsRaw()) }
    var aiProvidersRaw by remember { mutableStateOf(store.loadAiProvidersRaw()) }
    var aiGlobalSettingsRaw by remember { mutableStateOf(store.loadAiGlobalSettingsRaw()) }
    var message by remember { mutableStateOf("") }
    var pendingExportContent by remember { mutableStateOf("") }
    var pendingEncryptedImport by remember { mutableStateOf("") }
    var importPassword by remember { mutableStateOf("") }
    var showImportPasswordDialog by remember { mutableStateOf(false) }
    var exportPassword by remember { mutableStateOf("") }
    var showExportPasswordDialog by remember { mutableStateOf(false) }
    var recoveryPasswordInput by remember { mutableStateOf("") }
    var recoveryPasswordAttempt by remember { mutableStateOf(0) }
    var pendingRecoveryPasswordSync by remember { mutableStateOf<CompletableDeferred<String?>?>(null) }
    var syncBusy by remember { mutableStateOf(false) }
    // 同步进行中又来了新请求（或被并发改动作废）：本轮结束后补跑一次
    var pendingAutoSync by remember { mutableStateOf(false) }
    // 分组/服务器拖动进行中：此时同步结果不能接管列表，否则会覆盖尚未落盘的拖动结果
    var dragOrderActive by remember { mutableStateOf(false) }
    var dragSkippedSync by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ungroupedLabel = stringResource(R.string.ungrouped)
    val recoveryPasswordFailedMessage = stringResource(R.string.recovery_password_failed_three_times)
    fun savePcRawFields(aiProviders: String, aiGlobalSettings: String) {
        aiProvidersRaw = aiProviders
        store.saveAiProvidersRaw(aiProviders)
        aiGlobalSettingsRaw = aiGlobalSettings
        store.saveAiGlobalSettingsRaw(aiGlobalSettings)
    }
    suspend fun syncWithPasswordPrompt(
        sync: suspend () -> SyncHelper.SyncOutcome,
        retry: suspend (String) -> SyncHelper.SyncOutcome,
    ): SyncHelper.SyncOutcome? {
        // 正在同步时返回可识别的 skip，避免 null 导致上层既不弹窗也不 Toast
        if (syncBusy) {
            pendingAutoSync = true
            return SyncHelper.SyncOutcome(
                "skip", connections, credentials, quickCommandsRaw, proxyNodes,
                aiProvidersRaw, aiGlobalSettingsRaw, SyncInProgressException(),
            )
        }
        syncBusy = true
        try {
            var outcome = sync()
            if (outcome.stale) pendingAutoSync = true
            if (outcome.failure !is RecoveryPasswordException) return outcome
            repeat(3) { attempt ->
                recoveryPasswordAttempt = attempt
                recoveryPasswordInput = ""
                val request = CompletableDeferred<String?>()
                pendingRecoveryPasswordSync = request
                val password = request.await()
                pendingRecoveryPasswordSync = null
                recoveryPasswordInput = ""
                if (password == null) return null
                outcome = retry(password)
                if (outcome.stale) pendingAutoSync = true
                if (outcome.failure !is RecoveryPasswordException) return outcome
            }
            message = recoveryPasswordFailedMessage
            return null
        } finally {
            pendingRecoveryPasswordSync = null
            recoveryPasswordInput = ""
            recoveryPasswordAttempt = 0
            syncBusy = false
        }
    }
    fun applySyncOutcome(outcome: SyncHelper.SyncOutcome, expectedQuickCommands: String? = null) {
        // 失败/需手动确认：不要用空合并结果覆盖界面上的服务器列表
        if (outcome.failure != null) return
        if (outcome.needsManualTombstoneConfirm) return
        // 同步期间本地被改过：旧快照结果作废，等补跑
        if (outcome.stale) return
        // 拖动进行中不接管列表：松手后会把拖动结果写盘并重新同步
        if (dragOrderActive) {
            dragSkippedSync = true
            return
        }
        if (expectedQuickCommands != null && store.loadQuickCommandsRaw() != expectedQuickCommands) return
        connections = outcome.mergedConnections
        credentials = outcome.mergedCredentials
        proxyNodes = outcome.mergedProxyNodes
        quickCommandsRaw = outcome.mergedQuickCommands
        aiProvidersRaw = outcome.aiProvidersRaw
        aiGlobalSettingsRaw = outcome.aiGlobalSettingsRaw
    }
    var legacyOrderPushPending by remember { mutableStateOf(false) }
    /** 无法判定云端时，旧偏好只在本机生效，保留偏好下次启动重试。 */
    fun applyLegacyGroupOrderLocally(legacy: List<String>) {
        // 拖动中的排序优先，等松手后由拖动流程写盘/清偏好
        if (dragOrderActive) return
        val current = store.loadConnections().ifEmpty { connections }
        // 基准记“应用旧偏好之前”的本地顺序：记应用后的会把自写顺序误当云端重排
        if (store.loadLegacyGroupOrderBaseline().isEmpty()) {
            store.saveLegacyGroupOrderBaseline(current.map { it.id })
        }
        connections = applyLegacyGroupOrder(current, legacy, ungroupedLabel)
        store.saveConnections(connections)
    }
    /**
     * 先拉后推：启动同步完成后再判定旧分组顺序。
     * 云端已采用更新的顺序 → 放弃旧偏好；否则应用旧偏好并标成最新，稍后推上去让双端收敛。
     */
    fun resolveLegacyGroupOrderAfterSync(legacy: List<String>, beforeIds: List<String>, outcome: SyncHelper.SyncOutcome?) {
        if (legacy.isEmpty()) return
        // 拖动中的排序优先：不要在处理结果时重设/保存 connections
        if (dragOrderActive) return
        // 等同步期间用户可能已手动拖动排序并清除偏好：用户选择优先，不再套用旧偏好
        if (store.loadPendingLegacyGroupOrder().isEmpty()) return
        val baseline = store.loadLegacyGroupOrderBaseline().ifEmpty {
            store.saveLegacyGroupOrderBaseline(beforeIds)
            beforeIds
        }
        if (outcome == null || outcome.failure != null || outcome.needsManualTombstoneConfirm || outcome.stale) {
            applyLegacyGroupOrderLocally(legacy)
            return
        }
        if (!sameRelativeOrder(baseline, outcome.mergedConnections.map { it.id })) {
            store.clearLegacyGroupOrder()
            return
        }
        val now = System.currentTimeMillis()
        connections = applyLegacyGroupOrder(outcome.mergedConnections, legacy, ungroupedLabel).map { it.copy(lastModified = now) }
        store.saveConnections(connections)
        store.clearLegacyGroupOrder()
        legacyOrderPushPending = true
    }
    var pendingRemoteDirMissingError by remember { mutableStateOf<String?>(null) }
    var pendingRemoteDirRecreate by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingRemoteDirRetry by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingRemoteDirCancel by remember { mutableStateOf<(() -> Unit)?>(null) }

    fun showRemoteDirMissingDialog(detail: String) {
        AppLog.w("SyncUI", "showRemoteDirMissingDialog: $detail")
        // 用当前磁盘最新连接列表，避免内存/界面状态过期
        val conns = store.loadConnections().ifEmpty { connections }
        val creds = store.loadCredentials().ifEmpty { credentials }
        val quick = store.loadQuickCommandsRaw().ifBlank { quickCommandsRaw }
        val proxies = store.loadProxyNodes().ifEmpty { proxyNodes }
        val aiProviders = store.loadAiProvidersRaw().ifBlank { aiProvidersRaw }
        val aiGlobal = store.loadAiGlobalSettingsRaw().ifBlank { aiGlobalSettingsRaw }
        pendingRemoteDirMissingError = detail.ifBlank { "远程同步目录可能已删除 (404)" }

        // 重新创建并重试：建目录 + 强制上传本地
        pendingRemoteDirRecreate = {
            scope.launch {
                syncBusy = true
                try {
                    AppLog.i("SyncUI", "recreate_and_retry clicked localConns=${conns.size}")
                    val forceOutcome = runCatching {
                        SyncHelper.ensureRemoteDirAndUploadLocal(
                            store, conns, creds, quick, proxies, aiProviders, aiGlobal,
                        )
                    }.getOrElse {
                        SyncHelper.SyncOutcome(
                            "error", conns, creds, quick, proxies, aiProviders, aiGlobal, it,
                        )
                    }
                    forceOutcome.let(::applySyncOutcome)
                    if (forceOutcome.failure != null && forceOutcome.action == "error") {
                        message = context.getString(
                            R.string.recreate_remote_dir_failed,
                            context.userErrorText(forceOutcome.failure),
                        )
                    } else if (forceOutcome.failure != null) {
                        message = context.getString(
                            R.string.sync_failed,
                            context.userErrorText(forceOutcome.failure),
                        )
                    } else {
                        message = context.getString(R.string.remote_dir_recreated_sync_ok)
                    }
                } finally {
                    syncBusy = false
                }
            }
        }

        // 重试：不重建目录，普通 autoSync（应对暂时 404 误判）
        pendingRemoteDirRetry = {
            scope.launch {
                AppLog.i("SyncUI", "retry_only clicked localConns=${conns.size}")
                val outcome = syncWithPasswordPrompt(
                    sync = {
                        SyncHelper.autoSync(
                            store, conns, creds, quick, proxies, aiProviders, aiGlobal,
                        )
                    },
                    retry = { password ->
                        SyncHelper.syncWithRecoveryPassword(
                            store, password, conns, creds, quick, proxies, aiProviders, aiGlobal,
                        )
                    },
                )
                outcome?.let(::applySyncOutcome)
                if (outcome?.failure != null) {
                    // 仍失败则再弹创建对话框（可能真是目录没了）
                    // 注意：此处用局部逻辑，避免 forward-reference 本地函数
                    val fail = outcome.failure
                    val d = listOfNotNull(fail.message, context.userErrorText(fail))
                        .filter { it.isNotBlank() }.distinct().joinToString(" | ")
                    val looksMissing = SyncHelper.looksLikeMissingRemoteDir(fail)
                        || d.contains("404")
                        || d.contains("列表失败")
                        || d.contains("远程目录")
                        || d.contains("不存在")
                        || d.contains("not found", ignoreCase = true)
                    if (looksMissing) {
                        showRemoteDirMissingDialog(d)
                    } else {
                        message = context.getString(R.string.sync_failed, context.userErrorText(fail))
                    }
                } else if (outcome != null) {
                    message = context.getString(R.string.sync_completed, outcome.action)
                }
            }
        }

        pendingRemoteDirCancel = { }
        // 同时 toast，避免用户以为「什么都没发生」
        message = context.getString(R.string.cloud_sync_failed_title) + ": " + pendingRemoteDirMissingError
    }

    fun reportAutomaticSyncFailure(outcome: SyncHelper.SyncOutcome?) {
        AppLog.i(
            "SyncUI",
            "reportAutomaticSyncFailure outcome=${outcome?.action} fail=${outcome?.failure?.javaClass?.simpleName}:${outcome?.failure?.message} tombstone=${outcome?.needsManualTombstoneConfirm}",
        )
        if (outcome == null) {
            AppLog.w("SyncUI", "reportAutomaticSyncFailure: outcome=null")
            return
        }
        // 墓碑需手动确认：只 toast，不走远程目录弹窗
        if (outcome.needsManualTombstoneConfirm) {
            message = context.getString(R.string.sync_tombstone_needs_manual)
            return
        }
        val failure = outcome.failure
        if (failure == null) {
            // 无 failure 的 skip/success 不提示
            if (outcome.action == "error") {
                message = context.getString(R.string.cloud_sync_failed_title)
            }
            return
        }
        if (failure is RecoveryPasswordException) return
        // 同步进行中：轻提示即可
        if (failure is SyncInProgressException) {
            message = context.getString(R.string.sync_in_progress)
            return
        }
        val detail = listOfNotNull(failure.message, context.userErrorText(failure))
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" | ")
        // 任何 404 / 列表失败 / 目录不存在，都弹重建（不要依赖 WebDAV 字样）
        val looksMissing = SyncHelper.looksLikeMissingRemoteDir(failure)
            || detail.contains("404")
            || detail.contains("列表失败")
            || detail.contains("远程目录")
            || detail.contains("不存在")
            || detail.contains("PROPFIND", ignoreCase = true)
            || detail.contains("not found", ignoreCase = true)
            || detail.contains("no such file", ignoreCase = true)
            || (detail.contains("WebDAV", ignoreCase = true) && (
                detail.contains("403") || detail.contains("404") || detail.contains("失败")
                ))
        AppLog.i("SyncUI", "looksMissing=$looksMissing detail=$detail")
        if (looksMissing) {
            showRemoteDirMissingDialog(detail)
            return
        }
        // 其它失败：至少 Toast，不能静默
        message = context.getString(R.string.automatic_sync_stopped, detail)
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null && pendingExportContent.isNotBlank()) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { it.write(pendingExportContent.toByteArray()) }
            }.onSuccess { message = context.getString(R.string.export_completed) }
                .onFailure { message = context.getString(R.string.export_failed, context.userErrorText(it)) }
        }
        pendingExportContent = ""
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { String(it.readBytes()) }.orEmpty()
            }.onSuccess { text ->
                runCatching {
                    val snapshot = parseSnapshotPayload(text, store.loadRecoveryPassword().ifBlank { null })
                    SyncHelper.markSnapshotRestored(snapshot, System.currentTimeMillis())
                }.onSuccess { restored ->
                    val merged = mergeImportedSnapshot(restored, connections, credentials, proxyNodes, quickCommandsRaw, aiProvidersRaw, aiGlobalSettingsRaw, System.currentTimeMillis())
                    connections = merged.connections
                    credentials = merged.credentials
                    proxyNodes = merged.proxyNodes
                    quickCommandsRaw = merged.quickCommands
                    savePcRawFields(merged.aiProvidersRaw, merged.aiGlobalSettingsRaw)
                    store.saveConnections(connections)
                    store.saveCredentials(credentials)
                    store.saveProxyNodes(proxyNodes)
                    store.saveQuickCommandsRaw(quickCommandsRaw)
                    message = context.getString(R.string.import_completed_count, merged.imported, merged.skipped)
                }.onFailure { err ->
                    // 仅密码类失败再弹窗；格式错误直接报错，避免无意义要密码
                    if (err is RecoveryPasswordException) {
                        pendingEncryptedImport = text
                        importPassword = ""
                        showImportPasswordDialog = true
                    } else {
                        message = context.getString(R.string.import_failed, context.userErrorText(err))
                    }
                }
            }.onFailure { message = context.getString(R.string.read_failed, context.userErrorText(it)) }
        }
    }
    LaunchedEffect(message) {
        if (message.isNotBlank()) {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            message = ""
        }
    }
    LaunchedEffect(Unit) {
        val autoOn = store.loadAutoSyncEnabled()
        val legacyOrder = store.loadPendingLegacyGroupOrder()
        AppLog.i("SyncUI", "startupSync runStartupSync=$runStartupSync autoSync=$autoOn legacyMigration=${legacyOrder.isNotEmpty()}")
        if (!(runStartupSync && autoOn)) {
            // 无法拉取判定：旧偏好只在本机生效，保留待下次启动重试
            if (legacyOrder.isNotEmpty()) applyLegacyGroupOrderLocally(legacyOrder)
            return@LaunchedEffect
        }
        // 稍晚于首帧，避免和其它启动逻辑抢 syncBusy；失败必须弹窗
        delay(800)
        val beforeIds = store.loadConnections().ifEmpty { connections }.map { it.id }
        val outcome = try {
                syncWithPasswordPrompt(
                    sync = {
                        val benchmarkVersion = store.dataVersion()
                        SyncHelper.autoSync(
                            store,
                            store.loadConnections().ifEmpty { connections },
                            store.loadCredentials().ifEmpty { credentials },
                            store.loadQuickCommandsRaw().ifBlank { quickCommandsRaw },
                            store.loadProxyNodes().ifEmpty { proxyNodes },
                            store.loadAiProvidersRaw().ifBlank { aiProvidersRaw },
                            store.loadAiGlobalSettingsRaw().ifBlank { aiGlobalSettingsRaw },
                            benchmarkVersion = benchmarkVersion,
                        )
                    },
                    retry = { password ->
                        val benchmarkVersion = store.dataVersion()
                        SyncHelper.syncWithRecoveryPassword(
                            store,
                            password,
                            store.loadConnections().ifEmpty { connections },
                            store.loadCredentials().ifEmpty { credentials },
                            store.loadQuickCommandsRaw().ifBlank { quickCommandsRaw },
                            store.loadProxyNodes().ifEmpty { proxyNodes },
                            store.loadAiProvidersRaw().ifBlank { aiProvidersRaw },
                            store.loadAiGlobalSettingsRaw().ifBlank { aiGlobalSettingsRaw },
                            benchmarkVersion = benchmarkVersion,
                        )
                    },
                )
            } catch (t: Throwable) {
                AppLog.e("SyncUI", "startupSync threw", t)
                SyncHelper.SyncOutcome(
                    "error", connections, credentials, quickCommandsRaw, proxyNodes,
                    aiProvidersRaw, aiGlobalSettingsRaw, t,
                )
            }
            AppLog.i(
                "SyncUI",
                "startupSync done action=${outcome?.action} fail=${outcome?.failure?.message}",
            )
            outcome?.let(::applySyncOutcome)
            resolveLegacyGroupOrderAfterSync(legacyOrder, beforeIds, outcome)
            reportAutomaticSyncFailure(outcome)
    }
    // 启动后静默检查新版本（类似桌面延迟）；有更新时弹窗，结果缓存给关于页直接展示
    var knownUpdateInfo by remember { mutableStateOf<AppUpdateInfo?>(null) }
    var showStartupUpdateDialog by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(2500)
        val current = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()?.takeIf { !it.isNullOrBlank() } ?: return@LaunchedEffect
        val repo = context.getString(R.string.github_repo)
        UpdateChecker.check(current, repo).onSuccess { info ->
            if (info.hasUpdate) {
                knownUpdateInfo = info
                showStartupUpdateDialog = true
            }
        }
    }
    fun triggerAutoSync(quickCommandsOverride: String = quickCommandsRaw) {
        if (store.loadAutoSyncEnabled()) {
            // 先记代次再读列表：delay 期间的保存也要让本轮作废，否则旧列表会覆盖新改动
            val benchmarkVersion = store.dataVersion()
            // 必须从磁盘读最新列表/墓碑；内存快照可能落后于刚写的删除
            val conns = store.loadConnections()
            val creds = store.loadCredentials()
            val quick = quickCommandsOverride.ifBlank { store.loadQuickCommandsRaw() }
            val proxies = store.loadProxyNodes()
            val aiProviders = store.loadAiProvidersRaw()
            val aiGlobalSettings = store.loadAiGlobalSettingsRaw()
            scope.launch {
                delay(250)
                val outcome = syncWithPasswordPrompt(
                    sync = { SyncHelper.autoSync(store, conns, creds, quick, proxies, aiProviders, aiGlobalSettings, benchmarkVersion = benchmarkVersion) },
                    retry = { password -> SyncHelper.syncWithRecoveryPassword(store, password, conns, creds, quick, proxies, aiProviders, aiGlobalSettings, benchmarkVersion = benchmarkVersion) },
                )
                outcome?.let {
                    if (it.needsManualTombstoneConfirm) {
                        message = context.getString(R.string.sync_tombstone_needs_manual)
                    } else {
                        applySyncOutcome(it, quick)
                    }
                }
                reportAutomaticSyncFailure(outcome)
            }
        }
    }
    // 迁移顺序已在启动同步判定后 bump，补推一次让云端与其它端跟随
    LaunchedEffect(legacyOrderPushPending) {
        if (legacyOrderPushPending) {
            legacyOrderPushPending = false
            triggerAutoSync()
        }
    }
    // 同步进行中攒下的请求：等本轮结束（syncBusy 释放）后补跑
    LaunchedEffect(syncBusy, pendingAutoSync) {
        if (!syncBusy && pendingAutoSync) {
            pendingAutoSync = false
            triggerAutoSync()
        }
    }
    var screen by remember { mutableStateOf<AppScreen>(AppScreen.Home) }
    var previousScreen by remember { mutableStateOf<AppScreen>(AppScreen.Home) }

    fun navigateTo(next: AppScreen) {
        previousScreen = screen
        screen = next
    }

    fun navigateBack(default: AppScreen = AppScreen.Home) {
        val next = previousScreen.takeIf { it != screen } ?: default
        screen = next
        previousScreen = AppScreen.Home
    }

    fun navigateHome() {
        screen = AppScreen.Home
        previousScreen = AppScreen.Home
    }
    var showDataManagement by remember { mutableStateOf(false) }
    var hideSensitive by remember { mutableStateOf(store.loadHideSensitive()) }
    var terminalFontSize by remember { mutableStateOf(store.loadTerminalFontSize()) }
    var showFontSizeDialog by remember { mutableStateOf(false) }
    var editingCredential by remember { mutableStateOf<Credential?>(null) }
    var pendingDeleteConnection by remember { mutableStateOf<Connection?>(null) }
    var pendingDeleteCredential by remember { mutableStateOf<Credential?>(null) }
    BackHandler(enabled = screen != AppScreen.Home) {
        when (screen) {
            is AppScreen.ConnectionEdit -> {
                if (previousScreen == AppScreen.Credentials || previousScreen == AppScreen.Settings) navigateBack(AppScreen.Home)
                else navigateHome()
            }
            AppScreen.Credentials, AppScreen.ProxyNodes -> navigateBack(AppScreen.Settings)
            AppScreen.Settings, AppScreen.About, AppScreen.SyncSettings, AppScreen.QuickCommands -> navigateHome()
            is AppScreen.SftpFiles -> navigateBack(AppScreen.Home)
            else -> navigateHome()
        }
    }
    LaunchedEffect(requestedSessionId) {
        if (requestedSessionId != null) {
            val entry = BackgroundSshSessions.get(requestedSessionId)
            if (entry != null) navigateTo(AppScreen.Terminal(entry.conn, entry.sessionId))
        }
    }
    val collapsedGroups = remember { mutableStateListOf<String>() }
    var searchQuery by remember { mutableStateOf("") }
    val filteredConnections = if (searchQuery.isBlank()) connections else connections.filter {
        it.name.contains(searchQuery, ignoreCase = true) ||
            it.host.contains(searchQuery, ignoreCase = true) ||
            it.username.contains(searchQuery, ignoreCase = true)
    }
    // 分组顺序 = 连接列表里首次出现的顺序（未分组同样按位置参与），顺序即数据，不再单独存偏好。
    // 分组身份直接用原始 group 字段（空串=未分组），与重排/迁移逻辑保持一致，仅显示时替换成标签
    val groupedConnections = filteredConnections.groupBy { it.group }
    val orderedGroups = groupedConnections.keys.toList()

    var collapsedBeforeGroupDrag by remember { mutableStateOf<List<String>?>(null) }
    var groupOrderBeforeDrag by remember { mutableStateOf<List<String>?>(null) }
    var serverOrderBeforeDrag by remember { mutableStateOf<List<String>?>(null) }
    val homeLazyListState = rememberLazyListState()
    val homeReorderableState = rememberReorderableLazyListState(homeLazyListState) { from, to ->
        val fromKey = from.key as? String
        val toKey = to.key as? String
        if (fromKey == null || !fromKey.startsWith("group-") || toKey == null || !toKey.startsWith("group-")) return@rememberReorderableLazyListState
        val fromGroup = fromKey.removePrefix("group-")
        val toGroup = toKey.removePrefix("group-")
        // 基于完整连接列表换位，避免搜索态拖拽把未命中搜索的分组丢掉
        val byGroup = connections.groupBy { it.group }
        val fullOrder = byGroup.keys.toMutableList()
        val fromIndex = fullOrder.indexOf(fromGroup)
        val toIndex = fullOrder.indexOf(toGroup)
        if (fromIndex < 0 || toIndex < 0 || fromIndex == toIndex) return@rememberReorderableLazyListState
        fullOrder.removeAt(fromIndex)
        fullOrder.add(toIndex, fromGroup)
        connections = fullOrder.flatMap { byGroup[it].orEmpty() }
    }
    // 长按拖拽句柄会长期持有回调闭包，组合时捕获的 orderedGroups 可能已过期，
    // 因此拖拽开始/结束一律按实时状态重新推导，避免比较失真导致顺序没写盘
    fun currentGroupOrder(): List<String> =
        connections.groupBy { it.group }.keys.toList()
    fun collapseAllGroupsForDrag() {
        if (collapsedBeforeGroupDrag == null) {
            collapsedBeforeGroupDrag = collapsedGroups.toList()
            groupOrderBeforeDrag = currentGroupOrder()
            dragOrderActive = true
        }
        val groups = currentGroupOrder()
        collapsedGroups.clear()
        collapsedGroups.addAll(groups)
    }
    fun restoreGroupsAfterDrag() {
        dragOrderActive = false
        collapsedBeforeGroupDrag?.let { previous ->
            collapsedGroups.clear()
            collapsedGroups.addAll(previous)
        }
        collapsedBeforeGroupDrag = null
        val before = groupOrderBeforeDrag
        groupOrderBeforeDrag = null
        if (before == null || before == currentGroupOrder()) {
            // 拖动期间被跳过的同步结果：松手后补一次同步
            if (dragSkippedSync) {
                dragSkippedSync = false
                triggerAutoSync()
            }
            return
        }
        dragSkippedSync = false
        // 用户主动重排优先于待判定的旧偏好
        store.clearLegacyGroupOrder()
        // 重排即数据：bump lastModified 后写盘，让同步把新顺序带到其它端。
        // 拖动期间同步可能已把新列表落盘：把拖动顺序套到最新磁盘列表上，不能拿旧整表覆盖
        val now = System.currentTimeMillis()
        connections = reorderLatestConnections(store.loadConnections().ifEmpty { connections }, connections)
            .map { it.copy(lastModified = now) }
        store.saveConnections(connections)
        triggerAutoSync()
    }
    fun beginServerOrderDrag() {
        if (serverOrderBeforeDrag == null) {
            serverOrderBeforeDrag = connections.map { it.id }
            dragOrderActive = true
        }
    }
    fun persistServerOrderAfterDrag() {
        dragOrderActive = false
        val before = serverOrderBeforeDrag ?: return
        serverOrderBeforeDrag = null
        if (before == connections.map { it.id }) {
            // 拖动期间被跳过的同步结果：松手后补一次同步
            if (dragSkippedSync) {
                dragSkippedSync = false
                triggerAutoSync()
            }
            return
        }
        dragSkippedSync = false
        // 用户主动重排优先于待判定的旧偏好
        store.clearLegacyGroupOrder()
        // 组内重排同样 bump lastModified 写盘，让同步把新顺序带到其它端；
        // 拖动期间同步可能已把新列表落盘：把拖动顺序套到最新磁盘列表上，不能拿旧整表覆盖
        val now = System.currentTimeMillis()
        connections = reorderLatestConnections(store.loadConnections().ifEmpty { connections }, connections)
            .map { it.copy(lastModified = now) }
        store.saveConnections(connections)
        triggerAutoSync()
    }

    val visibleTerminalScreen = when {
        screen is AppScreen.Terminal -> screen as AppScreen.Terminal
        screen == AppScreen.QuickCommands && previousScreen is AppScreen.Terminal -> previousScreen as AppScreen.Terminal
        screen is AppScreen.SftpFiles && previousScreen is AppScreen.Terminal -> previousScreen as AppScreen.Terminal
        else -> null
    }
    if (visibleTerminalScreen != null) {
        val terminal = visibleTerminalScreen
        SshCommandScreen(
            store = store,
            conn = terminal.connection.withCredential(credentials),
            requestedSessionId = terminal.backgroundSessionId,
            quickCommandsRaw = quickCommandsRaw,
            onBack = {
                connections = store.loadConnections()
                quickCommandsRaw = store.loadQuickCommandsRaw()
                navigateHome()
            },
            onManageQuickCommands = { navigateTo(AppScreen.QuickCommands) },
            onOpenFileManager = { navigateTo(AppScreen.SftpFiles(terminal.connection)) },
            onFontSizeChanged = { size: Int -> terminalFontSize = size },
            active = screen is AppScreen.Terminal,
            onConnectionReady = { connected, rememberPassword ->
                if (rememberPassword) {
                    if (connected.credentialId.isNotBlank()) {
                        credentials = store.loadCredentials().map {
                            if (it.id == connected.credentialId) {
                                it.copy(
                                    password = connected.password,
                                    authMethod = "password",
                                    lastModified = System.currentTimeMillis(),
                                )
                            } else it
                        }
                        store.saveCredentials(credentials)
                    } else {
                        connections = store.loadConnections().map {
                            if (it.id == connected.id) {
                                it.copy(
                                    password = connected.password,
                                    authMethod = "password",
                                    lastModified = System.currentTimeMillis(),
                                )
                            } else it
                        }
                        store.saveConnections(connections)
                    }
                    triggerAutoSync()
                }
            },
        )
    }

    if (showFontSizeDialog) {
        FontSizePickerDialog(
            current = terminalFontSize,
            onDismiss = { showFontSizeDialog = false },
            onConfirm = {
                terminalFontSize = it
                store.saveTerminalFontSize(it)
                showFontSizeDialog = false
                message = context.getString(R.string.font_size_set, it)
            },
        )
    }

    if (screen is AppScreen.SftpFiles) {
        val filesScreen = screen as AppScreen.SftpFiles
        SftpFileManagerScreen(
            store = store,
            conn = filesScreen.connection.withCredential(credentials),
            onBack = { navigateBack(AppScreen.Home) },
        )
    }

    if (screen == AppScreen.Settings) {
        SettingsPage(
            appLanguage = appLanguage,
            appTheme = appTheme,
            terminalFontSize = terminalFontSize,
            appLogEnabled = store.loadAppLogEnabled(),
            appLogSizeLabel = AppLog.sizeLabel(),
            appLogMaxLabel = AppLog.maxSizeLabel(),
            onBack = { navigateHome() },
            onAppLanguageChange = onAppLanguageChange,
            onAppThemeChange = onAppThemeChange,
            onOpenFontSize = { showFontSizeDialog = true },
            onOpenCredentials = {
                editingCredential = null
                navigateTo(AppScreen.Credentials)
            },
            onOpenProxyManager = { navigateTo(AppScreen.ProxyNodes) },
            onOpenQuickCommands = { navigateTo(AppScreen.QuickCommands) },
            onOpenDataManagement = { showDataManagement = true },
            onOpenSyncSettings = { navigateTo(AppScreen.SyncSettings) },
            onOpenAbout = { navigateTo(AppScreen.About) },
            onAppLogEnabledChange = { on ->
                store.saveAppLogEnabled(on)
                AppLog.setEnabled(on)
                message = if (on) {
                    context.getString(R.string.app_log_enabled_on)
                } else {
                    context.getString(R.string.app_log_enabled_off)
                }
            },
            onShareAppLog = {
                val intent = AppLog.shareIntent(context)
                if (intent != null) {
                    context.startActivity(Intent.createChooser(intent, context.getString(R.string.share_app_log)))
                } else {
                    message = context.getString(R.string.app_log_empty)
                }
            },
            onClearAppLog = {
                AppLog.clear()
                message = context.getString(R.string.app_log_cleared)
            },
        )
    }

    if (showDataManagement) {
        Dialog(onDismissRequest = { showDataManagement = false }) {
            DataManagementPage(
                store = store,
                onClose = { showDataManagement = false },
                onExportPlain = {
                    pendingExportContent = desktopSnapshotJson(connections, credentials, quickCommandsRaw, proxyNodes, aiProvidersRaw, aiGlobalSettingsRaw, System.currentTimeMillis())
                    exportLauncher.launch(backupFileName(false))
                },
                onExportCloudKey = {
                    val password = store.loadRecoveryPassword()
                    if (password.isBlank()) {
                        message = context.getString(R.string.set_recovery_password_first)
                    } else {
                        pendingExportContent = encryptLumin2(desktopSnapshotJson(connections, credentials, quickCommandsRaw, proxyNodes, aiProvidersRaw, aiGlobalSettingsRaw, System.currentTimeMillis()), password)
                        exportLauncher.launch(backupFileName(true))
                    }
                },
                onExportCustom = {
                    exportPassword = ""
                    showExportPasswordDialog = true
                },
                onImport = { importLauncher.launch(arrayOf("application/json", "application/octet-stream", "text/plain", "*/*")) },
            )
        }
    }

    if (showExportPasswordDialog) {
        PasswordPromptDialog(
            title = stringResource(R.string.custom_password_export),
            label = stringResource(R.string.encryption_password),
            value = exportPassword,
            onValueChange = { exportPassword = it },
            confirmLabel = stringResource(R.string.export),
            onConfirm = {
                if (exportPassword.isBlank()) {
                    message = context.getString(R.string.enter_encryption_password)
                } else {
                    pendingExportContent = encryptLumin2(desktopSnapshotJson(connections, credentials, quickCommandsRaw, proxyNodes, aiProvidersRaw, aiGlobalSettingsRaw, System.currentTimeMillis()), exportPassword)
                    showExportPasswordDialog = false
                    exportLauncher.launch(backupFileName(true))
                }
            },
            onDismiss = { showExportPasswordDialog = false },
        )
    }

    pendingRecoveryPasswordSync?.let { request ->
        PasswordPromptDialog(
            title = stringResource(R.string.sync_requires_recovery_password),
            message = stringResource(if (recoveryPasswordAttempt == 0) R.string.enter_recovery_password_to_sync else R.string.recovery_password_incorrect_retry),
            label = stringResource(R.string.recovery_password),
            value = recoveryPasswordInput,
            onValueChange = { recoveryPasswordInput = it },
            confirmLabel = stringResource(R.string.continue_sync),
            onConfirm = {
                val password = recoveryPasswordInput
                recoveryPasswordInput = ""
                if (password.isBlank()) {
                    message = context.getString(R.string.enter_recovery_password)
                } else if (!request.isCompleted) {
                    request.complete(password)
                }
            },
            onDismiss = {
                recoveryPasswordInput = ""
                if (!request.isCompleted) request.complete(null)
            },
        )
    }

    if (showImportPasswordDialog) {
        PasswordPromptDialog(
            title = stringResource(R.string.input_import_password),
            message = stringResource(R.string.import_password_hint),
            label = stringResource(R.string.import_password),
            value = importPassword,
            onValueChange = { importPassword = it },
            confirmLabel = stringResource(R.string.import_action),
            onConfirm = {
                runCatching {
                    val restored = SyncHelper.markSnapshotRestored(parseSnapshotPayload(pendingEncryptedImport, importPassword), System.currentTimeMillis())
                    val merged = mergeImportedSnapshot(restored, connections, credentials, proxyNodes, quickCommandsRaw, aiProvidersRaw, aiGlobalSettingsRaw, System.currentTimeMillis())
                    connections = merged.connections
                    credentials = merged.credentials
                    proxyNodes = merged.proxyNodes
                    quickCommandsRaw = merged.quickCommands
                    savePcRawFields(merged.aiProvidersRaw, merged.aiGlobalSettingsRaw)
                    store.saveConnections(connections)
                    store.saveCredentials(credentials)
                    store.saveProxyNodes(proxyNodes)
                    store.saveQuickCommandsRaw(quickCommandsRaw)
                }.onSuccess {
                    showImportPasswordDialog = false
                    pendingEncryptedImport = ""
                    message = context.getString(R.string.import_completed)
                }.onFailure { message = context.getString(R.string.import_failed, context.userErrorText(it)) }
            },
            onDismiss = { showImportPasswordDialog = false },
        )
    }

    if (screen == AppScreen.About) {
        AboutPage(
            onBack = { navigateBack(AppScreen.Settings) },
            knownUpdate = knownUpdateInfo,
        )
    }

    // 放在所有 Screen 分支之后，避免被 About/Settings 等页面盖住
    pendingRemoteDirMissingError?.let { errMsg ->
        LaunchedEffect(errMsg) {
            AppLog.i("SyncUI", "AlertDialog visible for remote dir missing")
        }
        AlertDialog(
            onDismissRequest = {
                pendingRemoteDirCancel?.invoke()
                pendingRemoteDirMissingError = null
                pendingRemoteDirRecreate = null
                pendingRemoteDirRetry = null
                pendingRemoteDirCancel = null
            },
            title = { Text(stringResource(R.string.cloud_sync_failed_title)) },
            text = {
                Text(context.getString(R.string.remote_dir_missing_body, errMsg))
            },
            // Material3: confirm 在右；放「重新创建」作为主操作
            confirmButton = {
                TextButton(onClick = {
                    val cont = pendingRemoteDirRecreate
                    pendingRemoteDirMissingError = null
                    pendingRemoteDirRecreate = null
                    pendingRemoteDirRetry = null
                    pendingRemoteDirCancel = null
                    cont?.invoke()
                }) { Text(stringResource(R.string.recreate_and_retry)) }
            },
            // dismiss 区放「忽略 + 重试」，与 PC 三按钮一致
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        pendingRemoteDirCancel?.invoke()
                        pendingRemoteDirMissingError = null
                        pendingRemoteDirRecreate = null
                        pendingRemoteDirRetry = null
                        pendingRemoteDirCancel = null
                    }) { Text(stringResource(R.string.ignore)) }
                    TextButton(onClick = {
                        val cont = pendingRemoteDirRetry
                        pendingRemoteDirMissingError = null
                        pendingRemoteDirRecreate = null
                        pendingRemoteDirRetry = null
                        pendingRemoteDirCancel = null
                        cont?.invoke()
                    }) { Text(stringResource(R.string.retry_only)) }
                }
            },
            properties = androidx.compose.ui.window.DialogProperties(
                dismissOnBackPress = true,
                dismissOnClickOutside = false,
                usePlatformDefaultWidth = true,
            ),
        )
    }

    if (screen == AppScreen.SyncSettings) {
        SyncSettingsPage(
            store = store,
            connections = connections,
            credentials = credentials,
            quickCommandsRaw = quickCommandsRaw,
            proxyNodes = proxyNodes,
            aiProvidersRaw = aiProvidersRaw,
            aiGlobalSettingsRaw = aiGlobalSettingsRaw,
            onBack = { navigateBack(AppScreen.Settings) },
            onRestored = { snapshot ->
                val restoreTime = System.currentTimeMillis()
                val restored = SyncHelper.markSnapshotRestored(snapshot, restoreTime)
                connections = restored.connections
                credentials = restored.credentials
                proxyNodes = restored.proxyNodes
                quickCommandsRaw = restored.quickCommands
                savePcRawFields(restored.aiProvidersRaw, restored.aiGlobalSettingsRaw)
                store.saveConnections(connections)
                store.saveCredentials(credentials)
                store.saveProxyNodes(proxyNodes)
                store.saveQuickCommandsRaw(quickCommandsRaw)
                store.saveSnapshotTime(restoreTime)
                store.saveLastSyncTime(restoreTime - 1)
                val restoreConns = connections
                val restoreCreds = credentials
                val restoreQuick = quickCommandsRaw
                val restoreProxies = proxyNodes
                val restoreAiProviders = aiProvidersRaw
                val restoreAiGlobalSettings = aiGlobalSettingsRaw
                scope.launch {
                    val outcome = syncWithPasswordPrompt(
                        sync = { SyncHelper.autoSync(store, restoreConns, restoreCreds, restoreQuick, restoreProxies, restoreAiProviders, restoreAiGlobalSettings) },
                        retry = { password -> SyncHelper.syncWithRecoveryPassword(store, password, restoreConns, restoreCreds, restoreQuick, restoreProxies, restoreAiProviders, restoreAiGlobalSettings) },
                    )
                    outcome?.let(::applySyncOutcome)
                    reportAutomaticSyncFailure(outcome)
                }
            },
            onSync = { sync, retry -> syncWithPasswordPrompt(sync, retry) },
            syncBusy = syncBusy,
            onSynced = { mergedConns, mergedCreds, mergedQuick, mergedProxies, aiProviders, aiGlobalSettings ->
                connections = mergedConns
                credentials = mergedCreds
                proxyNodes = mergedProxies
                quickCommandsRaw = mergedQuick
                aiProvidersRaw = aiProviders
                aiGlobalSettingsRaw = aiGlobalSettings
            },
            onMessage = { message = it },
        )
    }

    if (screen == AppScreen.ProxyNodes) {
        ProxyNodeManager(
            proxyNodes = proxyNodes,
            onClose = { navigateBack(AppScreen.Settings) },
            onSave = { node ->
                proxyNodes = (proxyNodes.filterNot { it.id == node.id } + node).sortedBy { it.name.ifBlank { it.host }.lowercase() }
                store.saveProxyNodes(proxyNodes)
                message = context.getString(R.string.saved_proxy, node.name.ifBlank { node.host })
                triggerAutoSync()
            },
            onDelete = { node ->
                proxyNodes = proxyNodes.filterNot { it.id == node.id }
                store.saveProxyNodes(proxyNodes)
                connections = connections.map { if (it.proxyNodeId == node.id) it.copy(proxyMode = "", proxyNodeId = "", lastModified = System.currentTimeMillis()) else it }
                store.saveConnections(connections)
                message = context.getString(R.string.deleted_proxy, node.name.ifBlank { node.host })
                triggerAutoSync()
            },
        )
    }

    if (screen == AppScreen.QuickCommands) {
        QuickCommandManagerPage(
            quickCommandsRaw = quickCommandsRaw,
            onBack = { navigateBack(AppScreen.Settings) },
            onSave = { updatedJson, syncNow ->
                quickCommandsRaw = updatedJson
                store.saveQuickCommandsRaw(updatedJson)
                if (syncNow) triggerAutoSync(updatedJson)
            },
        )
    }

    if (screen == AppScreen.Home) {
        HomePage(
            connections = connections,
            credentials = credentials,
            orderedGroups = orderedGroups,
            groupedConnections = groupedConnections,
            collapsedGroups = collapsedGroups,
            searchQuery = searchQuery,
            onSearchChange = { searchQuery = it },
            hideSensitive = hideSensitive,
            onToggleHideSensitive = {
                hideSensitive = !hideSensitive
                store.saveHideSensitive(hideSensitive)
            },
            onOpenSettings = { navigateTo(AppScreen.Settings) },
            onAddServer = { navigateTo(AppScreen.ConnectionEdit(null)) },
            onOpenCredentials = {
                editingCredential = null
                navigateTo(AppScreen.Credentials)
            },
            onCollapseAll = {
                collapsedGroups.clear()
                collapsedGroups.addAll(orderedGroups)
            },
            onExpandAll = { collapsedGroups.clear() },
            onConnect = { conn -> navigateTo(AppScreen.Terminal(conn, null)) },
            onOpenFiles = { conn -> navigateTo(AppScreen.SftpFiles(conn)) },
            onEdit = { conn -> navigateTo(AppScreen.ConnectionEdit(conn)) },
            // 与 PC 一致：克隆预填全部字段，id 置空走新增
            onClone = { conn -> navigateTo(AppScreen.ConnectionEdit(conn.copy(id = ""))) },
            onDelete = { conn -> pendingDeleteConnection = conn },
            onMoveServer = { id, targetId ->
                val next = moveConnectionAdjacent(connections, id, targetId)
                val moved = next != connections
                connections = next
                moved
            },
            onServerDragStarted = { beginServerOrderDrag() },
            onServerDragStopped = { persistServerOrderAfterDrag() },
            onGroupDragStarted = { collapseAllGroupsForDrag() },
            onGroupDragStopped = { restoreGroupsAfterDrag() },
            homeLazyListState = homeLazyListState,
            homeReorderableState = homeReorderableState,
        )
    }

    if (screen is AppScreen.ConnectionEdit) {
        val editing = (screen as AppScreen.ConnectionEdit).connection
        ConnectionForm(
            initial = editing,
            credentials = credentials,
            proxyNodes = proxyNodes,
            groups = orderedGroups.filter { it.isNotBlank() },
            onCancel = {
                if (previousScreen == AppScreen.Credentials) navigateBack(AppScreen.Home)
                else navigateHome()
            },
            onManageCredentials = {
                editingCredential = null
                navigateTo(AppScreen.Credentials)
            },
            onSave = { conn ->
                val isNew = editing?.id.isNullOrBlank()
                // 与 PC saveServerConfig 一致：host + port + username 唯一
                if (hasDuplicateConnection(connections, conn.host, conn.port, conn.username, excludeId = if (isNew) null else conn.id)) {
                    message = context.getString(R.string.duplicate_server)
                    return@ConnectionForm
                }
                connections = if (isNew) {
                    connections + conn
                } else {
                    connections.map { if (it.id == conn.id) conn else it }
                }
                store.saveConnections(connections)
                message = context.getString(R.string.saved_server, conn.name.ifBlank { conn.host })
                triggerAutoSync()
                navigateHome()
            },
        )
    }

    if (screen == AppScreen.Credentials) {
        CredentialManager(
            credentials = credentials,
            editing = editingCredential,
            onClose = {
                editingCredential = null
                // 从服务器编辑页进来则回去，否则回设置/首页
                when (previousScreen) {
                    is AppScreen.ConnectionEdit -> navigateBack(AppScreen.Home)
                    AppScreen.Settings -> navigateBack(AppScreen.Settings)
                    else -> navigateHome()
                }
            },
            onEdit = { editingCredential = it },
            onDelete = { credential -> pendingDeleteCredential = credential },
            onSave = { credential ->
                credentials = if (credentials.none { it.id == credential.id }) {
                    credentials + credential
                } else {
                    credentials.map { if (it.id == credential.id) credential else it }
                }
                credentials = credentials.sortedBy { it.name.ifBlank { it.id }.lowercase() }
                store.saveCredentials(credentials)
                editingCredential = null
                message = context.getString(R.string.saved_credential, credential.name.ifBlank { credential.id })
                triggerAutoSync()
            },
        )
    }

    pendingDeleteConnection?.let { conn ->
        ConfirmDialog(
            title = stringResource(R.string.delete_server_title),
            text = stringResource(R.string.delete_server_message, conn.name.ifBlank { conn.host }),
            onCancel = { pendingDeleteConnection = null },
            onConfirm = {
                connections = connections.filterNot { it.id == conn.id }
                store.saveConnections(connections)
                store.addConnectionTombstones(listOf(conn.id))
                pendingDeleteConnection = null
                message = context.getString(R.string.deleted_server, conn.name.ifBlank { conn.host })
                triggerAutoSync()
            },
        )
    }

    pendingDeleteCredential?.let { credential ->
        ConfirmDialog(
            title = stringResource(R.string.delete_credential_title),
            text = stringResource(R.string.delete_credential_message, credential.name.ifBlank { credential.id }),
            onCancel = { pendingDeleteCredential = null },
            onConfirm = {
                credentials = credentials.filterNot { it.id == credential.id }
                store.saveCredentials(credentials)
                store.addCredentialTombstones(listOf(credential.id))
                connections = connections.map { if (it.credentialId == credential.id) it.copy(credentialId = "", lastModified = System.currentTimeMillis()) else it }
                store.saveConnections(connections)
                pendingDeleteCredential = null
                message = context.getString(R.string.deleted_credential, credential.name.ifBlank { credential.id })
                triggerAutoSync()
            },
        )
    }

    if (showStartupUpdateDialog) {
        val info = knownUpdateInfo
        if (info != null) {
            fun openUpdateUrl(url: String) {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
                showStartupUpdateDialog = false
            }
            Dialog(onDismissRequest = { showStartupUpdateDialog = false }) {
                LuminDialogCard {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text(
                            stringResource(R.string.update_available, info.latestVersion),
                            style = MaterialTheme.typography.titleLarge,
                            color = LuminColors.TextPrimary,
                        )
                        Text(
                            stringResource(R.string.update_dialog_body, info.latestVersion),
                            style = MaterialTheme.typography.bodyMedium,
                            color = LuminColors.TextSecondary,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            LuminSecondaryButton(
                                onClick = { showStartupUpdateDialog = false },
                                modifier = Modifier.weight(1f),
                            ) { Text(stringResource(R.string.cancel)) }
                            LuminPrimaryButton(
                                onClick = {
                                    openUpdateUrl(info.apkUrl?.takeIf { it.isNotBlank() } ?: info.releaseUrl)
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text(stringResource(R.string.go_update)) }
                        }
                        LuminSecondaryButton(
                            onClick = { openUpdateUrl(info.releaseUrl) },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.open_release_page)) }
                    }
                }
            }
        }
    }
}
