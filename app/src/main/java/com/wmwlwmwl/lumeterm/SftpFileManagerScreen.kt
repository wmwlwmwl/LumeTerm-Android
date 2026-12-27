@file:OptIn(ExperimentalFoundationApi::class)

package com.wmwlwmwl.lumeterm

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class Pane { Local, Remote }

internal enum class PaneLayout { Both, Local, Remote }

internal fun panesForLayout(layout: PaneLayout): List<Pane> = when (layout) {
    PaneLayout.Both -> listOf(Pane.Local, Pane.Remote)
    PaneLayout.Local -> listOf(Pane.Local)
    PaneLayout.Remote -> listOf(Pane.Remote)
}

private val FolderIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "LuminFolder",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(10f, 4f)
            lineTo(4f, 4f)
            curveTo(2.9f, 4f, 2f, 4.9f, 2f, 6f)
            verticalLineTo(18f)
            curveTo(2f, 19.1f, 2.9f, 20f, 4f, 20f)
            horizontalLineTo(20f)
            curveTo(21.1f, 20f, 22f, 19.1f, 22f, 18f)
            verticalLineTo(8f)
            curveTo(22f, 6.9f, 21.1f, 6f, 20f, 6f)
            horizontalLineTo(12f)
            lineTo(10f, 4f)
            close()
        }
    }.build()
}

private val FileIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "LuminFile",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(6f, 2f)
            lineTo(14f, 2f)
            lineTo(20f, 8f)
            lineTo(20f, 22f)
            lineTo(6f, 22f)
            close()
        }
    }.build()
}

private enum class NewEntryType { File, Folder }

private data class RenameTarget(val pane: Pane, val id: String, val oldName: String)

private data class DeleteTarget(val pane: Pane, val id: String, val name: String, val isDir: Boolean)

private data class FileActionTarget(
    val pane: Pane,
    val id: String,
    val name: String,
    val isDir: Boolean,
    val isLink: Boolean,
    val mode: Int?,
    val uid: Int? = null,
    val gid: Int? = null,
    val ownerName: String? = null,
    val groupName: String? = null,
)

private data class OverwritePrompt(
    val name: String,
    val count: Int,
    val hasDir: Boolean,
    val unverifiedCount: Int = 0,
    val proceed: () -> Unit,
)

private data class PendingNoticeItem(val identity: String, val commit: PendingCommit, val otherHostKey: Boolean = false)

private data class DestinationConfirm(val uploading: Boolean, val destination: String, val proceed: () -> Unit)

private class TransferProgress {
    val done = AtomicLong(0)
    val total = AtomicLong(0)
    val cancelled = AtomicBoolean(false)
    val completed = AtomicInteger(0)
    private val warnings = java.util.Collections.synchronizedList(mutableListOf<String>())

    fun addWarning(text: String) {
        warnings.add(text)
    }

    fun warningSummary(): String? = synchronized(warnings) {
        warnings.takeIf { it.isNotEmpty() }?.joinToString("；")
    }
}

@Composable
fun SftpFileManagerScreen(store: LocalStore, conn: Connection, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("") }
    LaunchedEffect(message) {
        if (message.isNotBlank()) {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            message = ""
        }
    }
    val activeDialogs = remember { mutableListOf<AlertDialog>() }
    fun trackDialog(dialog: AlertDialog): AlertDialog {
        activeDialogs.add(dialog)
        dialog.setOnDismissListener { activeDialogs.remove(dialog) }
        return dialog
    }
    var sessionConn by remember(conn.id) {
        mutableStateOf(if (conn.authMethod != "privateKey" && conn.password.isBlank()) null else conn)
    }
    var showPasswordDialog by remember(conn.id) { mutableStateOf(sessionConn == null) }
    val remote = remember(sessionConn) {
        sessionConn?.let { c ->
            SftpRemote(
                store = store,
                conn = c,
                confirmHostKey = { info ->
                    confirmHostKeyDialog(
                        context = context,
                        info = info,
                        trackDialog = ::trackDialog,
                        onDialogDismissed = { activeDialogs.remove(it) },
                    )
                },
                resolveText = { id, args -> context.getString(id, *args) },
            )
        }
    }
    val transferRef = remember { AtomicReference<TransferProgress?>(null) }
    var activeTransfer by remember { mutableStateOf<TransferProgress?>(null) }
    var transferPreparing by remember { mutableStateOf(false) }
    var deleteInProgress by remember { mutableStateOf(false) }
    var transferName by remember { mutableStateOf("") }
    var transferUploading by remember { mutableStateOf(true) }
    var transferTick by remember { mutableStateOf(0L) }

    DisposableEffect(remote) {
        onDispose {
            transferRef.get()?.cancelled?.set(true)
            activeDialogs.toList().forEach { runCatching { it.dismiss() } }
            activeDialogs.clear()
            remote?.close()
        }
    }

    var connecting by remember(conn.id) { mutableStateOf(false) }
    var connected by remember(conn.id) { mutableStateOf(false) }
    var connectError by remember(conn.id) { mutableStateOf<String?>(null) }
    var retryNonce by remember(conn.id) { mutableStateOf(0) }

    var remotePath by remember(conn.id) { mutableStateOf("") }
    var remoteRetryPath by remember(conn.id) { mutableStateOf<String?>(null) }
    val remoteLoadSeq = remember { AtomicInteger(0) }
    var remoteEntries by remember(conn.id) { mutableStateOf<List<RemoteEntry>>(emptyList()) }
    var remoteLoading by remember(conn.id) { mutableStateOf(false) }
    var remoteError by remember(conn.id) { mutableStateOf<String?>(null) }
    var selectedRemoteNames by remember(conn.id) { mutableStateOf<Set<String>>(emptySet()) }
    var paneLayout by remember(conn.id) { mutableStateOf(PaneLayout.Both) }

    var hasLocalPermission by remember { mutableStateOf(hasLocalStoragePermission(context)) }
    var localRoot by remember { mutableStateOf<File?>(null) }
    var localPath by remember { mutableStateOf("") }
    var localRetryPath by remember { mutableStateOf<String?>(null) }
    var localEntries by remember { mutableStateOf<List<LocalEntry>>(emptyList()) }
    var localLoading by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }
    val localLoadSeq = remember { AtomicInteger(0) }
    var selectedLocalPaths by remember { mutableStateOf<Set<String>>(emptySet()) }

    var renameTarget by remember { mutableStateOf<RenameTarget?>(null) }
    var deleteTargets by remember { mutableStateOf<List<DeleteTarget>?>(null) }
    var menuTarget by remember { mutableStateOf<FileActionTarget?>(null) }
    var chmodTarget by remember { mutableStateOf<FileActionTarget?>(null) }
    var lastChmodMode by remember { mutableStateOf<Int?>(null) }
    var newEntryPane by remember { mutableStateOf<Pane?>(null) }
    var newEntryTarget by remember { mutableStateOf<Pair<Pane, NewEntryType>?>(null) }
    var pendingOverwrite by remember { mutableStateOf<OverwritePrompt?>(null) }
    var pendingDestinationConfirm by remember { mutableStateOf<DestinationConfirm?>(null) }
    var showLeaveConfirm by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    var pendingCommitNotice by remember(conn.id) { mutableStateOf<List<PendingNoticeItem>?>(null) }
    var editing by remember { mutableStateOf<EditTarget?>(null) }

    fun pendingNoticeItems(remoteIdentity: String?): List<PendingNoticeItem> {
        val items = mutableListOf<PendingNoticeItem>()
        store.loadPendingCommits(PENDING_LOCAL_IDENTITY).forEach {
            items.add(PendingNoticeItem(PENDING_LOCAL_IDENTITY, it))
        }
        if (remoteIdentity != null) {
            store.loadPendingCommits(remoteIdentity).forEach {
                items.add(PendingNoticeItem(remoteIdentity, it))
            }
            store.loadPendingCommitsForEndpoint(conn.host, conn.port, conn.username)
                .filter { it.first != remoteIdentity }
                .forEach { items.add(PendingNoticeItem(it.first, it.second, otherHostKey = true)) }
        }
        return items
    }

    fun leave() {
        if (leaving) return
        leaving = true
        onBack()
    }

    suspend fun loadRemote(path: String): Boolean {
        val r = remote ?: return false
        val seq = remoteLoadSeq.incrementAndGet()
        remoteRetryPath = path
        remoteLoading = true
        remoteError = null
        try {
            val entries = r.list(path)
            if (seq != remoteLoadSeq.get()) return false
            remoteEntries = entries
            remotePath = path
            remoteRetryPath = null
            selectedRemoteNames = emptySet()
            connected = true
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (seq == remoteLoadSeq.get()) remoteError = context.userErrorText(e)
            return false
        } finally {
            if (seq == remoteLoadSeq.get()) remoteLoading = false
        }
    }

    suspend fun loadLocal(path: String) {
        val seq = localLoadSeq.incrementAndGet()
        localRetryPath = path
        localLoading = true
        localError = null
        try {
            val entries = withContext(Dispatchers.IO) { LocalFileTree.list(File(path)) }
            if (seq != localLoadSeq.get()) return
            localEntries = entries
            localPath = path
            localRetryPath = null
            selectedLocalPaths = emptySet()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (seq == localLoadSeq.get()) localError = context.userErrorText(e)
        } finally {
            if (seq == localLoadSeq.get()) localLoading = false
        }
    }

    fun initLocalRoot() {
        val root = Environment.getExternalStorageDirectory()
        localRoot = root
        localPath = root.absolutePath
        scope.launch { loadLocal(root.absolutePath) }
    }

    fun onLocalPermissionResult() {
        hasLocalPermission = hasLocalStoragePermission(context)
        if (!hasLocalPermission) return
        if (localRoot == null) initLocalRoot() else scope.launch { loadLocal(localPath) }
    }

    val storageSettingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        onLocalPermissionResult()
    }
    val storagePermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        onLocalPermissionResult()
    }

    fun requestLocalPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            )
            runCatching { storageSettingsLauncher.launch(intent) }.onFailure {
                runCatching { storageSettingsLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            }
        } else {
            storagePermissionLauncher.launch(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
            )
        }
    }

    LaunchedEffect(Unit) {
        if (hasLocalPermission) initLocalRoot()
    }

    // 本机下载的核对提示不依赖 SSH 登录，进入页面即显示
    LaunchedEffect(conn.id) {
        pendingCommitNotice = pendingNoticeItems(null).ifEmpty { null }
    }

    LaunchedEffect(remote, retryNonce) {
        val r = remote ?: return@LaunchedEffect
        connecting = true
        connected = false
        connectError = null
        try {
            val home = r.connect()
            val remoteIdentity = r.pendingIdentity()
            pendingCommitNotice = pendingNoticeItems(remoteIdentity).ifEmpty { null }
            if (loadRemote(home)) connected = true
        } catch (e: HostKeyRejectedException) {
            leave()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            connectError = context.userErrorText(e)
        } finally {
            connecting = false
        }
    }

    LaunchedEffect(activeTransfer) {
        while (isActive) {
            val progress = activeTransfer ?: break
            transferTick = progress.done.get()
            delay(100)
        }
    }

    fun refreshAll() {
        if (activeTransfer != null) return
        val canRemote = connected || remote?.isConnected() == true
        val canLocal = hasLocalPermission && localRoot != null
        if (!canRemote && !canLocal) return
        scope.launch {
            if (canRemote) {
                val refreshPath = remotePath.ifBlank { remoteRetryPath.orEmpty() }
                if (refreshPath.isNotBlank()) loadRemote(refreshPath)
            }
            if (canLocal) {
                val localRefreshPath = localPath.ifBlank { localRetryPath.orEmpty() }
                if (localRefreshPath.isNotBlank()) loadLocal(localRefreshPath)
            }
        }
    }

    fun openRemoteDir(entry: RemoteEntry) {
        if (activeTransfer != null) return
        scope.launch { loadRemote(joinRemotePath(remotePath, entry.name)) }
    }

    fun remoteUp() {
        if (remotePath.isEmpty() || remotePath == "/" || activeTransfer != null) return
        scope.launch { loadRemote(parentRemotePath(remotePath)) }
    }

    fun openLocalDir(entry: LocalEntry) {
        if (activeTransfer != null) return
        if (entry.isLink) {
            message = context.getString(R.string.sftp_symlink_dir_unsupported)
            return
        }
        scope.launch { loadLocal(entry.path) }
    }

    fun localUp() {
        if (activeTransfer != null) return
        val root = localRoot ?: return
        val parent = File(localPath).parentFile ?: return
        if (!isWithinRoot(parent.absolutePath, root.absolutePath)) return
        scope.launch { loadLocal(parent.absolutePath) }
    }

    fun startTransfer(name: String, uploading: Boolean, block: suspend (TransferProgress) -> Unit) {
        if (activeTransfer != null) {
            AppLog.w("SFTP", "startTransfer ignored: another transfer active")
            return
        }
        AppLog.i("SFTP", "startTransfer uploading=$uploading")
        val progress = TransferProgress()
        transferRef.set(progress)
        activeTransfer = progress
        transferName = name
        transferUploading = uploading
        scope.launch {
            fun withWarnings(text: String): String {
                val warning = progress.warningSummary() ?: return text
                return "$text；$warning"
            }
            try {
                block(progress)
                AppLog.i("SFTP", "transfer done bytes=${progress.done.get()} completed=${progress.completed.get()}")
                val warning = progress.warningSummary()
                message = if (warning != null) {
                    context.getString(R.string.sftp_transfer_done_with_warning, name, warning)
                } else {
                    context.getString(R.string.sftp_transfer_done, name)
                }
            } catch (e: CancellationException) {
                if (progress.cancelled.get()) {
                    val completed = progress.completed.get()
                    message = withWarnings(
                        if (completed > 0) {
                            context.getString(R.string.sftp_transfer_cancelled_partial, completed)
                        } else {
                            context.getString(R.string.sftp_transfer_cancelled)
                        },
                    )
                } else {
                    throw e
                }
            } catch (e: Exception) {
                AppLog.e("SFTP", "transfer failed completed=${progress.completed.get()} type=${e.javaClass.simpleName}")
                val completed = progress.completed.get()
                message = withWarnings(
                    if (completed > 0) {
                        context.getString(R.string.sftp_transfer_failed_partial, context.userErrorText(e), completed)
                    } else {
                        context.getString(R.string.sftp_transfer_failed, context.userErrorText(e))
                    },
                )
            } finally {
                transferRef.set(null)
                activeTransfer = null
                runCatching { if (connected) loadRemote(remotePath) }
                runCatching { if (hasLocalPermission && localPath.isNotBlank()) loadLocal(localPath) }
            }
        }
    }

    suspend fun uploadLocalDirHandle(
        r: SftpRemote,
        handle: LocalDirHandle,
        dir: File,
        remoteDir: String,
        progress: TransferProgress,
        allowOverwrite: Boolean,
    ) {
        r.mkdirs(remoteDir, exclusive = !allowOverwrite)
        val children = withContext(Dispatchers.IO) { handle.list() }
        val safeNames = children.filter { !it.isLink }.map { sanitizeRemoteChildName(it.name) }
        safeNames.groupBy { it }.entries.firstOrNull { it.value.size > 1 }?.let {
            throw IOException("多个本地文件映射到同一远程名称：${it.key}")
        }
        for (child in children) {
            if (progress.cancelled.get()) throw CancellationException("cancelled")
            // 不跟随符号链接，避免目录链接成环时无限递归
            if (child.isLink) continue
            // 目录被替换为链接或非目录时中止；SFTP v3 属性无 inode，无法识别同名普通目录替换
            r.verifyDirectory(remoteDir)
            val safeName = sanitizeRemoteChildName(child.name)
            val target = joinRemotePath(remoteDir, safeName)
            if (child.isDir) {
                var childHandle: LocalDirHandle? = null
                try {
                    val opened = withContext(Dispatchers.IO) {
                        handle.openDir(child.name, child.fileKey).also { childHandle = it }
                    }
                    uploadLocalDirHandle(r, opened, File(child.path), target, progress, allowOverwrite)
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { childHandle?.close() }
                }
            } else {
                val expected = if (allowOverwrite) {
                    r.targetState(target, cancelled = { progress.cancelled.get() }, bestEffortHash = true)
                } else {
                    null
                }
                if (expected != null && expected.contentHash == null) {
                    throw IOException("无法读取目标内容，无法核验覆盖，已取消：${child.name}")
                }
                val base = progress.done.get()
                val commitId = r.uploadFile(
                    remotePath = target,
                    size = child.size,
                    openInput = { handle.openFile(child.name, child.fileKey) },
                    cancelled = { progress.cancelled.get() },
                    onProgress = { progress.done.set(base + it) },
                    overwrite = expected != null,
                    expectedTarget = expected,
                    onWarning = { progress.addWarning(it) },
                )
                if (!r.acknowledgeCommit(commitId)) {
                    progress.addWarning(context.getString(R.string.sftp_commit_record_clear_failed))
                }
                progress.completed.incrementAndGet()
            }
        }
    }

    suspend fun uploadLocalDir(
        r: SftpRemote,
        dir: File,
        remoteDir: String,
        progress: TransferProgress,
        allowOverwrite: Boolean,
        expectedDirKey: Any? = null,
    ) {
        var handle: LocalDirHandle? = null
        try {
            val dirKey = withContext(Dispatchers.IO) { expectedDirKey ?: LocalFileTree.directoryKey(dir) }
            val opened = withContext(Dispatchers.IO) {
                LocalFileTree.openDir(dir, dirKey).also { handle = it }
            }
            uploadLocalDirHandle(r, opened, dir, remoteDir, progress, allowOverwrite)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { handle?.close() }
        }
    }

    suspend fun downloadFileToLocal(
        r: SftpRemote,
        remoteFull: String,
        dir: File,
        dirKey: Any?,
        name: String,
        progress: TransferProgress,
        overwrite: Boolean,
        expectedTarget: LocalTargetState? = null,
    ) {
        val safeName = requireSafeChildName(name)
        val target = File(dir, safeName)
        var temp: File? = null
        var tempKey: Any? = null
        var tempOutput: TempOutput? = null
        var committed = false
        var keepTemp = false
        var commitId: String? = null
        try {
            withContext(Dispatchers.IO) { LocalFileTree.requireSameDirectory(dir, dirKey) }
            val base = progress.done.get()
            r.downloadFile(
                remotePath = remoteFull,
                openOutput = {
                    val opened = LocalFileTree.openTempOutput(dir, safeName)
                    temp = opened.file
                    tempKey = opened.fileKey
                    tempOutput = opened
                    opened.stream
                },
                cancelled = { progress.cancelled.get() },
                onProgress = { progress.done.set(base + it) },
            )
            if (progress.cancelled.get()) throw CancellationException("cancelled")
            val tempFile = temp ?: throw IOException("临时文件未创建")
            withContext(Dispatchers.IO) { LocalFileTree.requireSameDirectory(dir, dirKey) }
            val id = withContext(NonCancellable) { r.markPendingCommit(target.absolutePath) }
            commitId = id
            if (progress.cancelled.get()) {
                // 尚未开始提交：清除本次记录，避免误报
                if (!withContext(NonCancellable) { r.acknowledgeCommit(id) }) {
                    progress.addWarning(context.getString(R.string.sftp_commit_record_clear_failed))
                }
                throw CancellationException("cancelled")
            }
            withContext(NonCancellable) {
                try {
                    withContext(Dispatchers.IO) {
                        if (overwrite && expectedTarget != null) {
                            tempOutput?.let { LocalFileTree.applyTempMode(it, expectedTarget.mode) }
                        }
                        LocalFileTree.commitTemp(
                            tempFile,
                            target,
                            overwrite,
                            expectedKey = tempKey,
                            expectedTarget = expectedTarget,
                        )
                    }
                } catch (e: PartialCommitException) {
                    keepTemp = true
                    throw e
                } catch (e: Exception) {
                    // 明确未提交（冲突/目标为链接或目录/临时文件被替换/移动失败）：只清理本次记录
                    if (!r.acknowledgeCommit(id)) {
                        progress.addWarning(context.getString(R.string.sftp_commit_record_clear_failed))
                    }
                    throw e
                }
                committed = true
                progress.completed.incrementAndGet()
                if (!r.acknowledgeCommit(id)) {
                    progress.addWarning(context.getString(R.string.sftp_commit_record_clear_failed))
                }
            }
        } finally {
            val created = temp
            if (!committed && !keepTemp && created != null) {
                // 取消或失败时仅在临时文件仍属于本次创建时删除，避免误删被替换后的文件
                withContext(NonCancellable + Dispatchers.IO) { LocalFileTree.deleteTempIfOwned(created, tempKey) }
            }
            withContext(NonCancellable + Dispatchers.IO) { tempOutput?.close() }
            commitId?.let { LocalStore.clearPendingCommitActive(it) }
        }
    }

    suspend fun downloadRemoteDir(
        r: SftpRemote,
        remoteDir: String,
        localDir: File,
        progress: TransferProgress,
        allowOverwrite: Boolean,
    ) {
        val dirKey = withContext(Dispatchers.IO) { LocalFileTree.directoryKey(localDir) }
        val children = r.list(remoteDir)
        for (child in children) {
            if (progress.cancelled.get()) throw CancellationException("cancelled")
            if (child.isLink) continue
            withContext(Dispatchers.IO) { LocalFileTree.requireSameDirectory(localDir, dirKey) }
            val safeName = requireSafeChildName(child.name)
            val childRemote = joinRemotePath(remoteDir, child.name)
            if (child.isDir) {
                val dir = withContext(Dispatchers.IO) {
                    LocalFileTree.ensureDir(localDir, safeName, exclusive = !allowOverwrite)
                }
                downloadRemoteDir(r, childRemote, dir, progress, allowOverwrite)
            } else {
                val expected = if (allowOverwrite) {
                    withContext(Dispatchers.IO) {
                        LocalFileTree.findChild(localDir, safeName)?.let { LocalFileTree.targetState(it) }
                    }
                } else {
                    null
                }
                downloadFileToLocal(
                    r,
                    childRemote,
                    localDir,
                    dirKey,
                    safeName,
                    progress,
                    overwrite = expected != null,
                    expectedTarget = expected,
                )
            }
        }
    }

    fun uploadSelected() {
        val r = remote ?: return
        if (!hasLocalPermission) {
            message = context.getString(R.string.sftp_storage_permission_first)
            return
        }
        if (activeTransfer != null || transferPreparing) return
        if (!connected) {
            message = context.getString(R.string.sftp_not_connected)
            return
        }
        val entries = localEntries.filter { it.path in selectedLocalPaths }
        if (entries.isEmpty()) {
            message = context.getString(R.string.sftp_select_local_first)
            return
        }
        val linkEntry = entries.firstOrNull { it.isLink }
        if (linkEntry != null) {
            message = context.getString(R.string.sftp_operation_failed, "不支持上传符号链接：${linkEntry.name}")
            return
        }
        AppLog.i("SFTP", "uploadSelected count=${entries.size}")
        val uploadDir = remotePath
        val targets = entries.map { it to joinRemotePath(uploadDir, sanitizeRemoteChildName(it.name)) }
        val duplicate = targets.groupBy { it.second }.entries.firstOrNull { it.value.size > 1 }
        if (duplicate != null) {
            message = context.getString(
                R.string.sftp_operation_failed,
                "多个本地文件映射到同一远程名称：${duplicate.key.substringAfterLast('/')}",
            )
            return
        }
        val label = entries.joinToString(", ") { it.name }.take(40)
        var existingTargets = emptySet<String>()
        var existingStates = emptyMap<String, RemoteTargetState>()
        val proceed = {
            startTransfer(label, uploading = true) { progress ->
                progress.total.set(if (entries.any { it.isDir }) 0L else entries.sumOf { it.size })
                for ((entry, targetPath) in targets) {
                    if (progress.cancelled.get()) throw CancellationException("cancelled")
                    val source = File(entry.path)
                    val overwrite = targetPath in existingTargets
                    if (entry.isDir) {
                        if (entry.fileKey == null) throw IOException("无法确认目录身份，已中止：${entry.name}")
                        uploadLocalDir(r, source, targetPath, progress, overwrite, expectedDirKey = entry.fileKey)
                    } else {
                        val expected = existingStates[targetPath]
                        val parent = source.parentFile ?: throw IOException("无法读取文件：${entry.name}")
                        var handle: LocalDirHandle? = null
                        try {
                            val parentKey = withContext(Dispatchers.IO) { LocalFileTree.directoryKey(parent) }
                            val opened = withContext(Dispatchers.IO) {
                                LocalFileTree.openDir(parent, parentKey).also { handle = it }
                            }
                            val base = progress.done.get()
                            val commitId = r.uploadFile(
                                remotePath = targetPath,
                                size = entry.size,
                                openInput = { opened.openFile(entry.name, entry.fileKey) },
                                cancelled = { progress.cancelled.get() },
                                onProgress = { progress.done.set(base + it) },
                                overwrite = expected != null,
                                expectedTarget = expected,
                                onWarning = { progress.addWarning(it) },
                            )
                            if (!r.acknowledgeCommit(commitId)) {
                                progress.addWarning(context.getString(R.string.sftp_commit_record_clear_failed))
                            }
                            progress.completed.incrementAndGet()
                        } finally {
                            withContext(NonCancellable + Dispatchers.IO) { handle?.close() }
                        }
                    }
                }
            }
        }
        val startPrecheck: () -> Unit = {
            transferPreparing = true
            scope.launch {
                try {
                    val precheck = try {
                        val existing = targets.mapNotNull { (entry, path) -> r.lstat(path)?.let { Triple(entry, path, it) } }
                        val states = existing.mapNotNull { (_, path, stat) ->
                            if (stat.isLink || stat.isDir) {
                                null
                            } else {
                                r.targetState(path, cancelled = { !scope.isActive }, bestEffortHash = true)?.let { path to it }
                            }
                        }.toMap()
                        existing to states
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        message = context.getString(R.string.sftp_operation_failed, context.userErrorText(e))
                        return@launch
                    }
                    val existing = precheck.first
                    val linkTarget = existing.firstOrNull { it.third.isLink }
                    if (linkTarget != null) {
                        message = context.getString(
                            R.string.sftp_operation_failed,
                            "目标是符号链接，已拒绝覆盖：${linkTarget.first.name}",
                        )
                        return@launch
                    }
                    existingTargets = existing.map { it.second }.toSet()
                    existingStates = precheck.second
                    if (existing.isNotEmpty()) {
                        pendingOverwrite = OverwritePrompt(
                            name = existing.first().first.name,
                            count = existing.size,
                            hasDir = existing.any { it.third.isDir },
                            unverifiedCount = precheck.second.values.count { it.contentHash == null },
                            proceed = proceed,
                        )
                    } else {
                        proceed()
                    }
                } finally {
                    transferPreparing = false
                }
            }
        }
        if (paneLayout != PaneLayout.Both) {
            pendingDestinationConfirm = DestinationConfirm(
                uploading = true,
                destination = uploadDir.ifBlank { "/" },
                proceed = { startPrecheck() },
            )
        } else {
            startPrecheck()
        }
    }

    fun downloadSelected() {
        val r = remote ?: return
        if (!hasLocalPermission || localPath.isBlank()) {
            message = context.getString(R.string.sftp_storage_permission_first)
            return
        }
        if (activeTransfer != null || transferPreparing) return
        if (!connected) {
            message = context.getString(R.string.sftp_not_connected)
            return
        }
        val entries = remoteEntries.filter { it.name in selectedRemoteNames }
        if (entries.isEmpty()) {
            message = context.getString(R.string.sftp_select_remote_first)
            return
        }
        AppLog.i("SFTP", "downloadSelected count=${entries.size}")
        val sourceDir = remotePath
        val downloadDir = localPath
        val targetDir = File(downloadDir)
        if (Files.isSymbolicLink(targetDir.toPath())) {
            message = context.getString(R.string.sftp_symlink_dir_unsupported)
            return
        }
        val label = entries.joinToString(", ") { it.name }.take(40)
        var existingNames = emptySet<String>()
        var existingStates = emptyMap<String, LocalTargetState>()
        val proceed = {
            startTransfer(label, uploading = false) { progress ->
                progress.total.set(if (entries.any { it.isDir }) 0L else entries.sumOf { it.size })
                val targetDirKey = withContext(Dispatchers.IO) { LocalFileTree.directoryKey(targetDir) }
                for (entry in entries) {
                    if (progress.cancelled.get()) throw CancellationException("cancelled")
                    withContext(Dispatchers.IO) { LocalFileTree.requireSameDirectory(targetDir, targetDirKey) }
                    val safeName = requireSafeChildName(entry.name)
                    val remoteFull = joinRemotePath(sourceDir, entry.name)
                    val overwrite = entry.name in existingNames
                    if (entry.isDir) {
                        val dir = withContext(Dispatchers.IO) {
                            LocalFileTree.ensureDir(targetDir, safeName, exclusive = !overwrite)
                        }
                        downloadRemoteDir(r, remoteFull, dir, progress, overwrite)
                    } else {
                        val expected = existingStates[entry.name]
                        downloadFileToLocal(
                            r,
                            remoteFull,
                            targetDir,
                            targetDirKey,
                            safeName,
                            progress,
                            overwrite = expected != null,
                            expectedTarget = expected,
                        )
                    }
                }
            }
        }
        val startPrecheck: () -> Unit = {
            transferPreparing = true
            scope.launch {
                try {
                    val existing = withContext(Dispatchers.IO) {
                        entries.mapNotNull { entry ->
                            runCatching { LocalFileTree.findChild(targetDir, entry.name) }.getOrNull()?.let { entry to it }
                        }
                    }
                    existingNames = existing.map { it.first.name }.toSet()
                    existingStates = withContext(Dispatchers.IO) {
                        existing.mapNotNull { (entry, file) ->
                            if (entry.isDir) null else LocalFileTree.targetState(file)?.let { entry.name to it }
                        }.toMap()
                    }
                    if (existing.isNotEmpty()) {
                        pendingOverwrite = OverwritePrompt(
                            name = existing.first().second.name,
                            count = existing.size,
                            hasDir = existing.any { it.second.isDirectory },
                            proceed = proceed,
                        )
                    } else {
                        proceed()
                    }
                } finally {
                    transferPreparing = false
                }
            }
        }
        if (paneLayout != PaneLayout.Both) {
            pendingDestinationConfirm = DestinationConfirm(
                uploading = false,
                destination = downloadDir,
                proceed = { startPrecheck() },
            )
        } else {
            startPrecheck()
        }
    }

    fun cancelTransfer() {
        transferRef.get()?.cancelled?.set(true)
    }

    fun deleteSelected() {
        if (deleteInProgress) {
            message = context.getString(R.string.sftp_delete_in_progress)
            return
        }
        val targets = buildList {
            localEntries.filter { it.path in selectedLocalPaths }.forEach {
                add(DeleteTarget(Pane.Local, it.path, it.name, it.isDir))
            }
            remoteEntries.filter { it.name in selectedRemoteNames }.forEach {
                add(DeleteTarget(Pane.Remote, joinRemotePath(remotePath, it.name), it.name, it.isDir))
            }
        }
        if (targets.isNotEmpty()) deleteTargets = targets
    }

    fun performDelete(targets: List<DeleteTarget>) {
        if (deleteInProgress) {
            message = context.getString(R.string.sftp_delete_in_progress)
            return
        }
        deleteInProgress = true
        scope.launch {
            try {
                val remoteSessionGen = remote?.sessionGeneration()
                var deleted = 0
                var failed = 0
                var firstError: String? = null
                var stopped = false
                for (target in targets) {
                    if (stopped) {
                        failed++
                        continue
                    }
                    try {
                        when (target.pane) {
                            Pane.Local -> withContext(Dispatchers.IO) { LocalFileTree.delete(File(target.id)) }
                            Pane.Remote -> {
                                val r = remote ?: throw IllegalStateException(context.getString(R.string.sftp_not_connected))
                                if (remoteSessionGen == null || r.sessionGeneration() != remoteSessionGen || !r.isConnected()) {
                                    stopped = true
                                    throw IllegalStateException(context.getString(R.string.sftp_not_connected))
                                }
                                r.delete(target.id, expectedGeneration = remoteSessionGen)
                            }
                        }
                        deleted++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed++
                        if (firstError == null) firstError = context.userErrorText(e)
                    }
                }
                message = when {
                    failed == 0 -> context.getString(R.string.sftp_deleted_count, deleted)
                    deleted == 0 -> context.getString(R.string.sftp_operation_failed, firstError.orEmpty())
                    else -> context.getString(R.string.sftp_delete_partial, deleted, failed, firstError.orEmpty())
                }
                selectedLocalPaths = emptySet()
                selectedRemoteNames = emptySet()
                runCatching { if (hasLocalPermission && localPath.isNotBlank()) loadLocal(localPath) }
                runCatching { if (connected) loadRemote(remotePath) }
            } finally {
                deleteInProgress = false
            }
        }
    }

    fun requestEdit(target: FileActionTarget) {
        if (!target.isDir) editing = EditTarget(target.pane, target.id, target.name)
    }

    fun requestRename(target: FileActionTarget) {
        renameTarget = RenameTarget(target.pane, target.id, target.name)
    }

    fun requestDelete(target: FileActionTarget) {
        if (deleteInProgress) {
            message = context.getString(R.string.sftp_delete_in_progress)
            return
        }
        if (target.pane == Pane.Local) {
            if (selectedLocalPaths.size > 1 && target.id in selectedLocalPaths) {
                deleteSelected()
            } else {
                selectedLocalPaths = setOf(target.id)
                selectedRemoteNames = emptySet()
                deleteSelected()
            }
        } else {
            if (selectedRemoteNames.size > 1 && target.name in selectedRemoteNames) {
                deleteSelected()
            } else {
                selectedRemoteNames = setOf(target.name)
                selectedLocalPaths = emptySet()
                deleteSelected()
            }
        }
    }

    fun requestUpload(target: FileActionTarget) {
        if (target.pane != Pane.Local) return
        if (!(selectedLocalPaths.size > 1 && target.id in selectedLocalPaths)) {
            selectedLocalPaths = setOf(target.id)
            selectedRemoteNames = emptySet()
        }
        uploadSelected()
    }

    fun requestDownload(target: FileActionTarget) {
        if (target.pane != Pane.Remote) return
        if (!(selectedRemoteNames.size > 1 && target.name in selectedRemoteNames)) {
            selectedRemoteNames = setOf(target.name)
            selectedLocalPaths = emptySet()
        }
        downloadSelected()
    }

    fun requestChmod(target: FileActionTarget) {
        if (target.pane != Pane.Remote) return
        if (target.isDir) {
            message = context.getString(R.string.sftp_chmod_dir_unsupported)
            return
        }
        scope.launch {
            val names = if (target.uid != null && target.gid != null) {
                runCatching { remote?.ownerNames(target.uid, target.gid) }.getOrNull()
            } else {
                null
            }
            chmodTarget = target.copy(ownerName = names?.first, groupName = names?.second)
        }
    }

    fun chmodEntry(target: FileActionTarget, mode: Int, uid: Int?, gid: Int?) {
        if (target.pane != Pane.Remote) return
        if (target.isLink) {
            message = context.getString(R.string.sftp_chmod_symlink)
            return
        }
        val remoteSessionGen = remote?.sessionGeneration()
        scope.launch {
            try {
                (remote ?: throw IllegalStateException(context.getString(R.string.sftp_not_connected)))
                    .chmod(target.id, mode, uid, gid, expectedGeneration = remoteSessionGen)
                lastChmodMode = mode
                message = context.getString(R.string.sftp_chmod_done, (mode and 0x1FF).toString(8).padStart(3, '0'))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = context.getString(R.string.sftp_operation_failed, context.userErrorText(e))
            }
            if (connected) loadRemote(remotePath)
        }
    }

    fun selectAll() {
        if (selectedLocalPaths.isNotEmpty()) {
            selectedLocalPaths = localEntries.map { it.path }.toSet()
        } else if (selectedRemoteNames.isNotEmpty()) {
            selectedRemoteNames = remoteEntries.map { it.name }.toSet()
        }
    }

    fun clearSelection() {
        selectedLocalPaths = emptySet()
        selectedRemoteNames = emptySet()
    }

    fun renameEntry(target: RenameTarget, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) {
            message = context.getString(R.string.sftp_name_empty)
            return
        }
        if (trimmed == target.oldName) return
        val remoteSessionGen = remote?.sessionGeneration()
        scope.launch {
            try {
                when (target.pane) {
                    Pane.Local -> withContext(Dispatchers.IO) { LocalFileTree.rename(File(target.id), trimmed) }
                    Pane.Remote -> (remote ?: throw IllegalStateException(context.getString(R.string.sftp_not_connected)))
                        .rename(
                            target.id,
                            joinRemotePath(parentRemotePath(target.id), sanitizeRemoteChildName(trimmed)),
                            expectedGeneration = remoteSessionGen,
                        )
                }
            } catch (e: Exception) {
                message = context.getString(R.string.sftp_operation_failed, context.userErrorText(e))
            }
            when (target.pane) {
                Pane.Local -> if (hasLocalPermission && localPath.isNotBlank()) loadLocal(localPath)
                Pane.Remote -> if (connected) loadRemote(remotePath)
            }
        }
    }

    fun createEntry(pane: Pane, type: NewEntryType, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            message = context.getString(R.string.sftp_name_empty)
            return
        }
        val localDir = localPath
        val remoteDir = remotePath
        val remoteSessionGen = remote?.sessionGeneration()
        scope.launch {
            try {
                when (pane) {
                    Pane.Local -> {
                        if (!hasLocalPermission || localDir.isBlank()) {
                            message = context.getString(R.string.sftp_storage_permission_first)
                            return@launch
                        }
                        val dir = File(localDir)
                        withContext(Dispatchers.IO) {
                            if (type == NewEntryType.Folder) {
                                LocalFileTree.mkdir(dir, trimmed)
                            } else {
                                LocalFileTree.createFile(dir, trimmed)
                            }
                        }
                        if (localPath == localDir) loadLocal(localDir)
                    }
                    Pane.Remote -> {
                        val r = remote ?: return@launch
                        val child = sanitizeRemoteChildName(trimmed)
                        if (type == NewEntryType.Folder) {
                            r.mkdir(joinRemotePath(remoteDir, child), expectedGeneration = remoteSessionGen)
                        } else {
                            r.createFile(joinRemotePath(remoteDir, child), expectedGeneration = remoteSessionGen)
                        }
                        if (connected && remotePath == remoteDir) loadRemote(remoteDir)
                    }
                }
            } catch (e: Exception) {
                message = context.getString(R.string.sftp_operation_failed, context.userErrorText(e))
            }
        }
    }

    fun requestBack() {
        if (activeTransfer != null) showLeaveConfirm = true else leave()
    }

    BackHandler { requestBack() }

    val localPathLabel = localRoot?.let { root -> relativeToRoot(localPath, root.absolutePath) }.orEmpty()
    val selectedLocalEntries = localEntries.filter { it.path in selectedLocalPaths }
    val selectedRemoteEntries = remoteEntries.filter { it.name in selectedRemoteNames }
    val selectionCount = selectedLocalEntries.size + selectedRemoteEntries.size

    Column(
        Modifier
            .fillMaxSize()
            .background(LuminColors.SurfaceBase)
            // 从终端进入时终端页仍保留在底层：整页拦截触摸，避免空白处点击/长按穿透到终端
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent()
                    }
                }
            }
            .luminPagePadding(horizontal = 12.dp, top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LuminPageHeader(
            title = stringResource(R.string.sftp_file_manager),
            subtitle = conn.name.ifBlank { "${conn.username}@${conn.host}" },
            onBack = { requestBack() },
            actions = {
                LuminSecondaryButton(
                    onClick = { refreshAll() },
                    enabled = (connected || remote?.isConnected() == true || (hasLocalPermission && localRoot != null)) && activeTransfer == null,
                ) {
                    Text(stringResource(R.string.sftp_refresh))
                }
            },
        )

        if (connecting || sessionConn == null) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(0.6f))
                    Text(stringResource(R.string.sftp_connecting), color = LuminColors.TextMuted)
                }
            }
        } else if (connectError != null) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                LuminEmptyState(
                    title = stringResource(R.string.connection_failed),
                    description = connectError,
                    actionLabel = stringResource(R.string.sftp_retry),
                    onAction = { retryNonce++ },
                )
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LuminChoiceChip(
                    label = stringResource(R.string.sftp_pane_both),
                    selected = paneLayout == PaneLayout.Both,
                    onClick = { paneLayout = PaneLayout.Both },
                    modifier = Modifier.weight(1f),
                )
                LuminChoiceChip(
                    label = stringResource(R.string.sftp_local),
                    selected = paneLayout == PaneLayout.Local,
                    onClick = {
                        paneLayout = PaneLayout.Local
                        selectedRemoteNames = emptySet()
                    },
                    modifier = Modifier.weight(1f),
                )
                LuminChoiceChip(
                    label = stringResource(R.string.sftp_remote),
                    selected = paneLayout == PaneLayout.Remote,
                    onClick = {
                        paneLayout = PaneLayout.Remote
                        selectedLocalPaths = emptySet()
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (paneLayout != PaneLayout.Remote) {
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    PaneHeader(
                        title = stringResource(R.string.sftp_local),
                        path = if (hasLocalPermission) localPathLabel else "",
                        canGoUp = hasLocalPermission && localRoot != null && localPath.isNotBlank() &&
                            localPath != localRoot?.absolutePath && activeTransfer == null,
                        canCreate = hasLocalPermission && localRoot != null && activeTransfer == null,
                        onUp = { localUp() },
                        onCreate = { newEntryPane = Pane.Local },
                    )
                    if (!hasLocalPermission) {
                        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            LuminEmptyState(
                                title = stringResource(R.string.sftp_storage_permission_title),
                                description = stringResource(R.string.sftp_storage_permission_hint),
                                actionLabel = stringResource(R.string.sftp_grant_permission),
                                onAction = { requestLocalPermission() },
                            )
                        }
                    } else if (localRoot == null) {
                        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            Text(stringResource(R.string.sftp_loading), color = LuminColors.TextMuted)
                        }
                    } else {
                        PaneContent(
                            loading = localLoading,
                            error = localError,
                            empty = localEntries.isEmpty(),
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            onRetry = {
                                val retryPath = localRetryPath ?: localPath
                                if (retryPath.isNotBlank()) scope.launch { loadLocal(retryPath) }
                            },
                        ) {
                            LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                items(localEntries, key = { it.path }) { entry ->
                                    val target = FileActionTarget(Pane.Local, entry.path, entry.name, entry.isDir, entry.isLink, null)
                                    EntryRow(
                                        name = entry.name,
                                        isDir = entry.isDir,
                                        detail = entryDetail(entry.isDir, entry.size, entry.modifiedAt),
                                        selected = entry.path in selectedLocalPaths,
                                        enabled = activeTransfer == null,
                                        onClick = {
                                            when {
                                                selectedLocalPaths.isNotEmpty() || selectedRemoteNames.isNotEmpty() -> {
                                                    if (selectedRemoteNames.isNotEmpty()) {
                                                        selectedLocalPaths = setOf(entry.path)
                                                        selectedRemoteNames = emptySet()
                                                    } else {
                                                        selectedLocalPaths = toggleSelection(selectedLocalPaths, entry.path)
                                                    }
                                                }
                                                entry.isDir -> openLocalDir(entry)
                                                else -> menuTarget = target
                                            }
                                        },
                                        onLongClick = { menuTarget = target },
                                        onSwipeSelect = {
                                            if (selectedRemoteNames.isNotEmpty()) {
                                                selectedLocalPaths = setOf(entry.path)
                                                selectedRemoteNames = emptySet()
                                            } else {
                                                selectedLocalPaths = toggleSelection(selectedLocalPaths, entry.path)
                                            }
                                        },
                                        menuExpanded = menuTarget?.pane == Pane.Local && menuTarget?.id == entry.path,
                                        onDismissMenu = { menuTarget = null },
                                        onUpload = { requestUpload(target) },
                                        onEdit = { requestEdit(target) },
                                        onRename = { requestRename(target) },
                                        onDelete = { requestDelete(target) },
                                    )
                                }
                            }
                        }
                    }
                }
                }

                if (paneLayout != PaneLayout.Local) {
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    PaneHeader(
                        title = stringResource(R.string.sftp_remote),
                        path = remotePath.ifBlank { "/" },
                        canGoUp = remotePath.isNotBlank() && remotePath != "/" && activeTransfer == null,
                        canCreate = connected && remoteError == null && activeTransfer == null,
                        onUp = { remoteUp() },
                        onCreate = { newEntryPane = Pane.Remote },
                    )
                    PaneContent(
                        loading = remoteLoading,
                        error = remoteError,
                        empty = remoteEntries.isEmpty(),
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        onRetry = if (activeTransfer == null && !transferPreparing && !deleteInProgress) {
                            {
                                val retryPath = remoteRetryPath ?: remotePath
                                if (!connecting && retryPath.isNotBlank()) {
                                    connecting = true
                                    connectError = null
                                    scope.launch {
                                        try {
                                            val r = remote ?: return@launch
                                            if (!r.isConnected()) {
                                                connected = false
                                                r.connect()
                                                val remoteIdentity = r.pendingIdentity()
                                                pendingCommitNotice = pendingNoticeItems(remoteIdentity).ifEmpty { null }
                                            }
                                            if (loadRemote(retryPath)) connected = true
                                        } catch (e: HostKeyRejectedException) {
                                            leave()
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            remoteError = context.userErrorText(e)
                                        } finally {
                                            connecting = false
                                        }
                                    }
                                }
                            }
                        } else {
                            null
                        },
                    ) {
                        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            items(remoteEntries, key = { it.name }) { entry ->
                                val target = FileActionTarget(
                                    Pane.Remote,
                                    joinRemotePath(remotePath, entry.name),
                                    entry.name,
                                    entry.isDir,
                                    entry.isLink,
                                    entry.permissions and 0x1FF,
                                    entry.uid.takeIf { it >= 0 },
                                    entry.gid.takeIf { it >= 0 },
                                )
                                EntryRow(
                                    name = if (entry.isLink) "${entry.name} ↗" else entry.name,
                                    isDir = entry.isDir,
                                    detail = entryDetail(entry.isDir, entry.size, entry.modifiedAt),
                                    selected = entry.name in selectedRemoteNames,
                                    enabled = activeTransfer == null,
                                    onClick = {
                                        when {
                                            selectedLocalPaths.isNotEmpty() || selectedRemoteNames.isNotEmpty() -> {
                                                if (selectedLocalPaths.isNotEmpty()) {
                                                    selectedRemoteNames = setOf(entry.name)
                                                    selectedLocalPaths = emptySet()
                                                } else {
                                                    selectedRemoteNames = toggleSelection(selectedRemoteNames, entry.name)
                                                }
                                            }
                                            entry.isDir -> openRemoteDir(entry)
                                            else -> menuTarget = target
                                        }
                                    },
                                    onLongClick = { menuTarget = target },
                                    onSwipeSelect = {
                                        if (selectedLocalPaths.isNotEmpty()) {
                                            selectedRemoteNames = setOf(entry.name)
                                            selectedLocalPaths = emptySet()
                                        } else {
                                            selectedRemoteNames = toggleSelection(selectedRemoteNames, entry.name)
                                        }
                                    },
                                    menuExpanded = menuTarget?.pane == Pane.Remote && menuTarget?.id == target.id,
                                    onDismissMenu = { menuTarget = null },
                                    onDownload = { requestDownload(target) },
                                    onEdit = { requestEdit(target) },
                                    onRename = { requestRename(target) },
                                    onChmod = if (entry.isDir) null else { { requestChmod(target) } },
                                    chmodUnsupported = entry.isDir,
                                    onDelete = { requestDelete(target) },
                                )
                            }
                        }
                    }
                }
                }
            }

            activeTransfer?.let { progress ->
                val done = transferTick
                val total = progress.total.get()
                LuminSoftPanel {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(
                                if (transferUploading) R.string.sftp_transfer_uploading else R.string.sftp_transfer_downloading,
                                transferName,
                            ),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            color = LuminColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        LuminTextAction(onClick = { cancelTransfer() }) {
                            Text(stringResource(R.string.sftp_cancel_transfer))
                        }
                    }
                    if (total > 0) {
                        LinearProgressIndicator(
                            progress = { (done.toFloat() / total).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            "${formatFileSize(done)} / ${formatFileSize(total)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = LuminColors.TextMuted,
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            formatFileSize(done),
                            style = MaterialTheme.typography.bodySmall,
                            color = LuminColors.TextMuted,
                        )
                    }
                }
            }

            if (selectionCount > 0) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        stringResource(R.string.sftp_selected_count, selectionCount),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = LuminColors.Accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    LuminTextAction(onClick = { selectAll() }) {
                        Text(stringResource(R.string.sftp_select_all))
                    }
                    LuminTextAction(onClick = { clearSelection() }) {
                        Text(stringResource(R.string.sftp_clear_selection))
                    }
                }
            } else {
                Text(
                    stringResource(R.string.sftp_select_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = LuminColors.TextMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

        }
    }

    if (showPasswordDialog) {
        var input by remember { mutableStateOf("") }
        Dialog(onDismissRequest = { leave() }) {
            LuminDialogCard {
                Column(Modifier.padding(18.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.enter_password), style = MaterialTheme.typography.titleLarge, color = LuminColors.TextPrimary)
                    Text(stringResource(R.string.sftp_password_prompt_hint), style = MaterialTheme.typography.bodySmall, color = LuminColors.TextMuted)
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        label = { Text(stringResource(R.string.password)) },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = LuminControlShape,
                        colors = luminTextFieldColors(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        LuminSecondaryButton(onClick = { leave() }, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.cancel))
                        }
                        LuminPrimaryButton(
                            onClick = {
                                if (input.isEmpty()) {
                                    message = context.getString(R.string.enter_password)
                                } else {
                                    showPasswordDialog = false
                                    sessionConn = conn.copy(password = input, authMethod = "password")
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.confirm)) }
                    }
                }
            }
        }
    }

    renameTarget?.let { target ->
        var input by remember(target) { mutableStateOf(target.oldName) }
        Dialog(onDismissRequest = { renameTarget = null }) {
            LuminDialogCard {
                Column(Modifier.padding(18.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.rename), style = MaterialTheme.typography.titleLarge, color = LuminColors.TextPrimary)
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        label = { Text(stringResource(R.string.sftp_new_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = LuminControlShape,
                        colors = luminTextFieldColors(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        LuminSecondaryButton(onClick = { renameTarget = null }, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.cancel))
                        }
                        LuminPrimaryButton(
                            onClick = {
                                val name = input
                                renameTarget = null
                                renameEntry(target, name)
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.confirm)) }
                    }
                }
            }
        }
    }

    chmodTarget?.let { target ->
        var modeInput by remember(target) {
            mutableStateOf(
                target.mode?.let { (it and 0x1FF).toString(8).padStart(3, '0') }
                    ?: if (target.isDir) "755" else "644",
            )
        }
        var ownerInput by remember(target) {
            mutableStateOf(
                when {
                    target.uid == null -> ""
                    target.ownerName != null -> "${target.ownerName}(${target.uid})"
                    else -> target.uid.toString()
                },
            )
        }
        var groupInput by remember(target) {
            mutableStateOf(
                when {
                    target.gid == null -> ""
                    target.groupName != null -> "${target.groupName}(${target.gid})"
                    else -> target.gid.toString()
                },
            )
        }
        val modeValue = modeInput.trim().takeIf { Regex("[0-7]{3}").matches(it) }?.toInt(8)
        val bits = modeValue ?: 0
        fun setBit(mask: Int, checked: Boolean) {
            val current = modeValue ?: 0
            val next = if (checked) current or mask else current and mask.inv()
            modeInput = (next and 0x1FF).toString(8).padStart(3, '0')
        }
        Dialog(onDismissRequest = { chmodTarget = null }) {
            LuminDialogCard {
                Column(
                    Modifier.padding(18.dp).imePadding().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(stringResource(R.string.sftp_chmod_title), style = MaterialTheme.typography.titleLarge, color = LuminColors.TextPrimary)
                    Text(target.id, style = MaterialTheme.typography.bodySmall, color = LuminColors.TextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    OutlinedTextField(
                        value = ownerInput,
                        onValueChange = { ownerInput = it },
                        label = { Text(stringResource(R.string.sftp_chmod_owner)) },
                        placeholder = { Text("UID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = LuminControlShape,
                        colors = luminTextFieldColors(),
                    )
                    OutlinedTextField(
                        value = groupInput,
                        onValueChange = { groupInput = it },
                        label = { Text(stringResource(R.string.sftp_chmod_group)) },
                        placeholder = { Text("GID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = LuminControlShape,
                        colors = luminTextFieldColors(),
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f))
                        Text(
                            stringResource(R.string.sftp_chmod_read),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            color = LuminColors.TextMuted,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            stringResource(R.string.sftp_chmod_write),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            color = LuminColors.TextMuted,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            stringResource(R.string.sftp_chmod_execute),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            color = LuminColors.TextMuted,
                            textAlign = TextAlign.Center,
                        )
                    }
                    PermissionRow(
                        label = stringResource(R.string.sftp_chmod_user),
                        read = bits and 0x100 != 0,
                        write = bits and 0x080 != 0,
                        execute = bits and 0x040 != 0,
                        onRead = { setBit(0x100, it) },
                        onWrite = { setBit(0x080, it) },
                        onExecute = { setBit(0x040, it) },
                    )
                    PermissionRow(
                        label = stringResource(R.string.sftp_chmod_group_perm),
                        read = bits and 0x020 != 0,
                        write = bits and 0x010 != 0,
                        execute = bits and 0x008 != 0,
                        onRead = { setBit(0x020, it) },
                        onWrite = { setBit(0x010, it) },
                        onExecute = { setBit(0x008, it) },
                    )
                    PermissionRow(
                        label = stringResource(R.string.sftp_chmod_others),
                        read = bits and 0x004 != 0,
                        write = bits and 0x002 != 0,
                        execute = bits and 0x001 != 0,
                        onRead = { setBit(0x004, it) },
                        onWrite = { setBit(0x002, it) },
                        onExecute = { setBit(0x001, it) },
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = modeInput,
                            onValueChange = { modeInput = it },
                            label = { Text(stringResource(R.string.sftp_chmod_octal)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            shape = LuminControlShape,
                            colors = luminTextFieldColors(),
                        )
                        LuminTextAction(
                            onClick = { lastChmodMode?.let { modeInput = (it and 0x1FF).toString(8).padStart(3, '0') } },
                            enabled = lastChmodMode != null,
                        ) { Text(stringResource(R.string.sftp_chmod_apply_last)) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        LuminSecondaryButton(onClick = { chmodTarget = null }, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.cancel))
                        }
                        LuminPrimaryButton(
                            onClick = {
                                val modeText = modeInput.trim()
                                val uidText = ownerInput.trim()
                                val gidText = groupInput.trim()
                                val uid = parseIdInput(uidText)
                                val gid = parseIdInput(gidText)
                                when {
                                    !Regex("[0-7]{3}").matches(modeText) -> message = context.getString(R.string.sftp_chmod_invalid)
                                    (uidText.isNotEmpty() && (uid == null || uid < 0)) ||
                                        (gidText.isNotEmpty() && (gid == null || gid < 0)) ->
                                        message = context.getString(R.string.sftp_chmod_invalid_owner)
                                    else -> {
                                        chmodTarget = null
                                        chmodEntry(target, modeText.toInt(8), uid, gid)
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.confirm)) }
                    }
                }
            }
        }
    }

    newEntryPane?.let { pane ->
        Dialog(onDismissRequest = { newEntryPane = null }) {
            LuminDialogCard {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.sftp_new_entry), style = MaterialTheme.typography.titleLarge, color = LuminColors.TextPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        LuminPrimaryButton(
                            onClick = {
                                newEntryPane = null
                                newEntryTarget = pane to NewEntryType.File
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.sftp_new_file)) }
                        LuminPrimaryButton(
                            onClick = {
                                newEntryPane = null
                                newEntryTarget = pane to NewEntryType.Folder
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.sftp_new_folder)) }
                    }
                    LuminSecondaryButton(onClick = { newEntryPane = null }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }
        }
    }

    newEntryTarget?.let { (pane, type) ->
        var input by remember(pane, type) { mutableStateOf("") }
        Dialog(onDismissRequest = { newEntryTarget = null }) {
            LuminDialogCard {
                Column(Modifier.padding(18.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        stringResource(if (type == NewEntryType.File) R.string.sftp_new_file else R.string.sftp_new_folder),
                        style = MaterialTheme.typography.titleLarge,
                        color = LuminColors.TextPrimary,
                    )
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        label = {
                            Text(stringResource(if (type == NewEntryType.File) R.string.sftp_file_name else R.string.sftp_folder_name))
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = LuminControlShape,
                        colors = luminTextFieldColors(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        LuminSecondaryButton(onClick = { newEntryTarget = null }, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.cancel))
                        }
                        LuminPrimaryButton(
                            onClick = {
                                val name = input
                                newEntryTarget = null
                                createEntry(pane, type, name)
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.confirm)) }
                    }
                }
            }
        }
    }

    deleteTargets?.let { targets ->
        ConfirmDialog(
            title = stringResource(R.string.sftp_delete_confirm_title),
            text = when {
                targets.size == 1 && targets.first().isDir -> stringResource(R.string.sftp_delete_confirm_message, targets.first().name)
                targets.size == 1 -> stringResource(R.string.sftp_delete_confirm_file, targets.first().name)
                targets.any { it.isDir } -> stringResource(R.string.sftp_delete_confirm_multi, targets.size)
                else -> stringResource(R.string.sftp_delete_confirm_multi_files, targets.size)
            },
            onCancel = { deleteTargets = null },
            onConfirm = {
                deleteTargets = null
                performDelete(targets)
            },
        )
    }

    pendingOverwrite?.let { prompt ->
        ActionConfirmDialog(
            title = stringResource(R.string.sftp_overwrite_title),
            text = when {
                prompt.unverifiedCount > 0 && prompt.hasDir && prompt.count > 1 ->
                    stringResource(R.string.sftp_overwrite_unverified_dir_message_multi, prompt.unverifiedCount)
                prompt.unverifiedCount > 0 && prompt.count > 1 ->
                    stringResource(R.string.sftp_overwrite_unverified_message_multi, prompt.unverifiedCount)
                prompt.unverifiedCount > 0 ->
                    stringResource(R.string.sftp_overwrite_unverified_message, prompt.name)
                prompt.hasDir && prompt.count > 1 -> stringResource(R.string.sftp_overwrite_dir_message_multi, prompt.count)
                prompt.hasDir -> stringResource(R.string.sftp_overwrite_dir_message, prompt.name)
                prompt.count > 1 -> stringResource(R.string.sftp_overwrite_message_multi, prompt.count)
                else -> stringResource(R.string.sftp_overwrite_message, prompt.name)
            },
            confirmLabel = stringResource(R.string.sftp_continue),
            onCancel = { pendingOverwrite = null },
            onConfirm = {
                pendingOverwrite = null
                prompt.proceed()
            },
        )
    }

    pendingDestinationConfirm?.let { confirm ->
        ActionConfirmDialog(
            title = stringResource(if (confirm.uploading) R.string.sftp_upload else R.string.sftp_download),
            text = stringResource(
                if (confirm.uploading) R.string.sftp_confirm_upload_destination else R.string.sftp_confirm_download_destination,
                confirm.destination,
            ),
            confirmLabel = stringResource(R.string.sftp_continue),
            onCancel = { pendingDestinationConfirm = null },
            onConfirm = {
                pendingDestinationConfirm = null
                confirm.proceed()
            },
        )
    }

    if (showLeaveConfirm) {
        ActionConfirmDialog(
            title = stringResource(R.string.sftp_leave_title),
            text = stringResource(R.string.sftp_leave_message),
            confirmLabel = stringResource(R.string.sftp_leave_confirm),
            onCancel = { showLeaveConfirm = false },
            onConfirm = {
                showLeaveConfirm = false
                transferRef.get()?.cancelled?.set(true)
            },
        )
    }

    pendingCommitNotice?.let { targets ->
        val localLabel = stringResource(R.string.sftp_pending_commit_local)
        val remoteLabel = stringResource(R.string.sftp_pending_commit_remote)
        val otherHostKeyLabel = stringResource(R.string.sftp_pending_commit_other_hostkey)
        val renameFormat = stringResource(R.string.sftp_pending_commit_rename)
        val placeholderFormat = stringResource(R.string.sftp_pending_commit_placeholder)
        val pinFormat = stringResource(R.string.sftp_pending_commit_pin)
        val stagingFormat = stringResource(R.string.sftp_pending_commit_staging)
        val body = targets.joinToString("\n") { item ->
            val sideLabel = if (item.commit.side == PENDING_SIDE_LOCAL) localLabel else remoteLabel
            val label = if (item.otherHostKey) "$otherHostKeyLabel / $sideLabel" else sideLabel
            val detail = when {
                item.commit.oldPath.isNotEmpty() -> String.format(
                    renameFormat,
                    item.commit.oldPath,
                    item.commit.target,
                    item.commit.tempPath,
                )
                item.commit.note == PENDING_NOTE_PLACEHOLDER -> String.format(placeholderFormat, item.commit.target)
                item.commit.note == PENDING_NOTE_PIN -> String.format(pinFormat, item.commit.target)
                item.commit.note == PENDING_NOTE_STAGING -> String.format(stagingFormat, item.commit.target, item.commit.tempPath)
                else -> item.commit.target
            }
            "$label：$detail"
        }
        val messageText = when {
            targets.all { it.commit.note == PENDING_NOTE_PLACEHOLDER } ->
                stringResource(R.string.sftp_pending_commit_message_placeholder, body)
            targets.all { it.commit.note == PENDING_NOTE_PIN } ->
                stringResource(R.string.sftp_pending_commit_message_pin, body)
            targets.all { it.commit.note == PENDING_NOTE_STAGING } ->
                stringResource(R.string.sftp_pending_commit_message_staging, body)
            targets.all { it.commit.oldPath.isNotEmpty() } ->
                stringResource(R.string.sftp_pending_commit_message_rename, body)
            else -> stringResource(R.string.sftp_pending_commit_message, body)
        }
        Dialog(onDismissRequest = {}) {
            LuminDialogCard {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        stringResource(R.string.sftp_pending_commit_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = LuminColors.TextPrimary,
                    )
                    Text(
                        messageText,
                        modifier = Modifier
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = LuminColors.TextSecondary,
                    )
                    LuminPrimaryButton(
                        onClick = {
                            val activeIds = targets.map { it.commit.id }.filter { LocalStore.isPendingCommitActive(it) }.toSet()
                            val cleared = targets
                                .filterNot { it.commit.id in activeIds }
                                .map { store.removePendingCommit(it.identity, it.commit.id) }
                                .all { it }
                            if (cleared) {
                                pendingCommitNotice = null
                                if (activeIds.isNotEmpty()) {
                                    message = context.getString(R.string.sftp_pending_commit_in_progress)
                                    scope.launch {
                                        while (activeIds.any { LocalStore.isPendingCommitActive(it) } || activeTransfer != null) {
                                            delay(200)
                                        }
                                        val remoteIdentity = remote?.pendingIdentity()
                                        val remaining = pendingNoticeItems(remoteIdentity)
                                            .filterNot { LocalStore.isPendingCommitActive(it.commit.id) }
                                        if (remaining.isNotEmpty()) pendingCommitNotice = remaining
                                    }
                                }
                            } else {
                                message = context.getString(R.string.sftp_pending_commit_clear_failed)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.sftp_pending_commit_ack)) }
                }
            }
        }
    }

    editing?.let { target ->
        FileEditorScreen(
            target = target,
            remote = remote,
            onClose = { editing = null },
            onSaved = {
                scope.launch {
                    if (connected) runCatching { loadRemote(remotePath) }
                    if (hasLocalPermission && localPath.isNotBlank()) runCatching { loadLocal(localPath) }
                }
            },
        )
    }
}

@Composable
private fun PaneHeader(
    title: String,
    path: String,
    canGoUp: Boolean,
    canCreate: Boolean,
    onUp: () -> Unit,
    onCreate: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        PaneIconButton(Icons.Default.KeyboardArrowUp, stringResource(R.string.sftp_go_up), enabled = canGoUp, onClick = onUp)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = LuminColors.TextSecondary)
            Text(
                path,
                style = MaterialTheme.typography.bodySmall,
                color = LuminColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        PaneIconButton(Icons.Default.Add, stringResource(R.string.sftp_new_entry), enabled = canCreate, onClick = onCreate)
    }
}

@Composable
private fun PaneIconButton(icon: ImageVector, contentDescription: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.clip(LuminControlShape).background(LuminColors.SurfaceSunken),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) LuminColors.Accent else LuminColors.TextMuted,
        )
    }
}

@Composable
private fun PaneContent(
    loading: Boolean,
    error: String?,
    empty: Boolean,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Box(modifier, contentAlignment = Alignment.Center) {
        when {
            loading -> Text(stringResource(R.string.sftp_loading), color = LuminColors.TextMuted)
            error != null -> Column(
                modifier = Modifier.padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    error,
                    color = LuminColors.Danger,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
                if (onRetry != null) {
                    LuminSecondaryButton(onClick = onRetry) {
                        Text(stringResource(R.string.sftp_retry))
                    }
                }
            }
            empty -> LuminEmptyHint(stringResource(R.string.sftp_empty_dir))
            else -> content()
        }
    }
}

@Composable
private fun PermissionRow(
    label: String,
    read: Boolean,
    write: Boolean,
    execute: Boolean,
    onRead: (Boolean) -> Unit,
    onWrite: (Boolean) -> Unit,
    onExecute: (Boolean) -> Unit,
) {
    val colors = CheckboxDefaults.colors(
        checkedColor = LuminColors.Accent,
        checkmarkColor = LuminColors.OnAccent,
        uncheckedColor = LuminColors.TextMuted,
    )
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = LuminColors.TextSecondary,
        )
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Checkbox(checked = read, onCheckedChange = onRead, colors = colors)
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Checkbox(checked = write, onCheckedChange = onWrite, colors = colors)
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Checkbox(checked = execute, onCheckedChange = onExecute, colors = colors)
        }
    }
}

@Composable
private fun EntryRow(
    name: String,
    isDir: Boolean,
    detail: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onSwipeSelect: () -> Unit,
    menuExpanded: Boolean,
    onDismissMenu: () -> Unit,
    onUpload: (() -> Unit)? = null,
    onDownload: (() -> Unit)? = null,
    onEdit: () -> Unit,
    onRename: () -> Unit,
    onChmod: (() -> Unit)? = null,
    chmodUnsupported: Boolean = false,
    onDelete: () -> Unit,
) {
    val swipeSelect by rememberUpdatedState(onSwipeSelect)
    val haptic = LocalHapticFeedback.current
    val thresholdPx = with(LocalDensity.current) { 72.dp.toPx() }
    var dragOffset by remember { mutableStateOf(0f) }
    val dragProgress = (abs(dragOffset) / thresholdPx).coerceIn(0f, 1f)
    Box(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .graphicsLayer { translationX = dragOffset }
                .clip(LuminControlShape)
                .background(LuminColors.SurfaceSunken)
                .background(LuminColors.Accent.copy(alpha = if (selected) 0.18f else 0.14f * dragProgress))
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    val touchSlop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var totalX = 0f
                        var totalY = 0f
                        var active = false
                        var triggered = false
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    if (active && abs(totalX) >= thresholdPx) swipeSelect()
                                    break
                                }
                                val delta = change.position - change.previousPosition
                                totalX += delta.x
                                totalY += delta.y
                                if (!active) {
                                    if (abs(totalX) > abs(totalY) * 2f && abs(totalX) > touchSlop) {
                                        active = true
                                    } else if (abs(totalY) > touchSlop) {
                                        break
                                    }
                                }
                                if (active) {
                                    change.consume()
                                    dragOffset = totalX
                                    if (!triggered && abs(totalX) >= thresholdPx) {
                                        triggered = true
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    }
                                }
                            }
                        } finally {
                            dragOffset = 0f
                        }
                    }
                }
                .combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick)
                .semantics { this.selected = selected }
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = if (isDir) FolderIcon else FileIcon,
                contentDescription = stringResource(if (isDir) R.string.sftp_folder else R.string.sftp_file),
                tint = if (isDir) LuminColors.Accent else LuminColors.TextMuted,
                modifier = Modifier.size(20.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = LuminColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (detail.isNotBlank()) {
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = LuminColors.TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (selected || dragProgress > 0f) {
                Text(
                    if (selected || dragProgress >= 0.5f) "✓" else "○",
                    style = MaterialTheme.typography.bodyMedium,
                    color = LuminColors.Accent.copy(alpha = if (selected) 1f else dragProgress.coerceIn(0.25f, 1f)),
                )
            }
        }
        DropdownMenu(expanded = menuExpanded, onDismissRequest = onDismissMenu) {
            onUpload?.let { action ->
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_upload)) },
                    onClick = {
                        action()
                        onDismissMenu()
                    },
                )
            }
            onDownload?.let { action ->
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_download)) },
                    onClick = {
                        action()
                        onDismissMenu()
                    },
                )
            }
            if (!isDir) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_edit)) },
                    onClick = {
                        onEdit()
                        onDismissMenu()
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.rename)) },
                onClick = {
                    onRename()
                    onDismissMenu()
                },
            )
            onChmod?.let { action ->
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_chmod)) },
                    onClick = {
                        action()
                        onDismissMenu()
                    },
                )
            }
            if (chmodUnsupported) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_chmod_dir_unsupported)) },
                    onClick = {},
                    enabled = false,
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.delete)) },
                onClick = {
                    onDelete()
                    onDismissMenu()
                },
            )
        }
    }
}

@Composable
private fun ActionConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    Dialog(onDismissRequest = onCancel) {
        LuminDialogCard {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge, color = LuminColors.TextPrimary)
                Text(text, style = MaterialTheme.typography.bodyMedium, color = LuminColors.TextSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    LuminSecondaryButton(onClick = onCancel, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.cancel))
                    }
                    LuminPrimaryButton(onClick = onConfirm, modifier = Modifier.weight(1f)) {
                        Text(confirmLabel)
                    }
                }
            }
        }
    }
}

private fun parseIdInput(text: String): Int? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    val match = Regex("""\((\d+)\)$""").find(trimmed)
    return (match?.groupValues?.get(1) ?: trimmed).toIntOrNull()
}

internal fun toggleSelection(current: Set<String>, key: String): Set<String> =
    if (key in current) current - key else current + key

internal fun isWithinRoot(path: String, root: String): Boolean {
    val normalizedRoot = root.trimEnd('/')
    if (normalizedRoot.isEmpty()) return path.startsWith("/")
    return path == normalizedRoot || path.startsWith("$normalizedRoot/")
}

internal fun relativeToRoot(path: String, root: String): String {
    val normalizedRoot = root.trimEnd('/')
    if (normalizedRoot.isEmpty()) return path.ifBlank { "/" }
    return when {
        path == normalizedRoot -> "/"
        path.startsWith("$normalizedRoot/") -> path.removePrefix(normalizedRoot)
        else -> path
    }
}

private fun entryDetail(isDir: Boolean, size: Long, modifiedAt: Long): String {
    val time = formatModifiedTime(modifiedAt)
    if (isDir) return time
    val sizeText = formatFileSize(size)
    return if (time.isBlank()) sizeText else "$sizeText · $time"
}

private fun hasLocalStoragePermission(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }
