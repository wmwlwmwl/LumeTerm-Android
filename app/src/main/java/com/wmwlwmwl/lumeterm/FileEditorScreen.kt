package com.wmwlwmwl.lumeterm

import android.graphics.Typeface
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.langs.textmate.TextMateColorScheme
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import io.github.rosemoe.sora.widget.schemes.SchemeDarcula
import io.github.rosemoe.sora.widget.schemes.SchemeVS2019
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class EditTarget(val pane: Pane, val path: String, val name: String)

@Composable
internal fun FileEditorScreen(
    target: EditTarget,
    remote: SftpRemote?,
    onClose: () -> Unit,
    onSaved: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val darkTheme = LuminColors.isDark
    var message by remember { mutableStateOf("") }
    LaunchedEffect(message) {
        if (message.isNotBlank()) {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            message = ""
        }
    }
    var loading by remember(target) { mutableStateOf(true) }
    var loadError by remember(target) { mutableStateOf<String?>(null) }
    var loadFatal by remember(target) { mutableStateOf(false) }
    var decoded by remember(target) { mutableStateOf<DecodedText?>(null) }
    var stamp by remember(target) { mutableStateOf<FileStamp?>(null) }
    var localState by remember(target) { mutableStateOf<LocalTargetState?>(null) }
    var remoteState by remember(target) { mutableStateOf<RemoteTargetState?>(null) }
    var stampUnverified by remember(target) { mutableStateOf(false) }
    var resultUnknown by remember(target) { mutableStateOf(false) }
    var dirty by remember(target) { mutableStateOf(false) }
    var saving by remember(target) { mutableStateOf(false) }
    var reloading by remember(target) { mutableStateOf(false) }
    var saveError by remember(target) { mutableStateOf<String?>(null) }
    var conflict by remember(target) { mutableStateOf(false) }
    var closeAfterSave by remember(target) { mutableStateOf(false) }
    var showUnsaved by remember(target) { mutableStateOf(false) }
    val editorRef = remember(target) { mutableStateOf<CodeEditor?>(null) }
    val fallbackScheme = remember(darkTheme) { if (darkTheme) SchemeDarcula() else SchemeVS2019() }
    var colorScheme by remember { mutableStateOf<EditorColorScheme?>(null) }
    var language by remember(target) { mutableStateOf<Language?>(null) }

    suspend fun loadFile() {
        // 已有内容时原地重新加载：失败也保留编辑器与未保存文本
        val inPlace = decoded != null
        if (!inPlace) loading = true else reloading = true
        loadError = null
        loadFatal = false
        saveError = null
        try {
            withContext(Dispatchers.IO) { EditorLanguages.ensureLoaded(context) }
            val bytes: ByteArray
            val newStamp: FileStamp?
            var newLocalState: LocalTargetState? = null
            var newRemoteState: RemoteTargetState? = null
            if (target.pane == Pane.Local) {
                val file = File(target.path)
                val result = withContext(Dispatchers.IO) { readLocalTextFile(file) }
                bytes = result.first
                val state = result.second
                newStamp = FileStamp(state.size, state.modifiedAt)
                newLocalState = state
            } else {
                val r = remote ?: throw IOException("SFTP 未连接")
                var loaded: Triple<ByteArray, FileStamp, RemoteTargetState>? = null
                for (attempt in 0 until 2) {
                    val before = r.statState(target.path)
                    val data = r.readBytes(target.path, MAX_EDIT_BYTES.toLong())
                    val after = r.statState(target.path)
                    if (before != null && before == after) {
                        val state = after.copy(contentHash = sha256Hex(data))
                        loaded = Triple(data, FileStamp(state.size, state.modifiedAt), state)
                        break
                    }
                }
                val result = loaded ?: throw IOException("文件在读取过程中被修改，请重试")
                bytes = result.first
                newStamp = result.second
                newRemoteState = result.third
            }
            val d = withContext(Dispatchers.IO) { decodeText(bytes) }
            decoded = d
            stamp = newStamp
            localState = newLocalState
            remoteState = newRemoteState
            stampUnverified = false
            resultUnknown = false
            dirty = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (inPlace) {
                message = context.editorErrorText(e)
            } else {
                loadFatal = e is FileTooLargeException || e is UnsupportedTextFileException
                loadError = context.editorErrorText(e)
            }
        } finally {
            if (!inPlace) loading = false else reloading = false
        }
    }

    fun startReload() {
        if (saving || reloading) return
        reloading = true
        scope.launch { loadFile() }
    }

    LaunchedEffect(target) { loadFile() }

    LaunchedEffect(decoded, darkTheme) {
        if (decoded != null) colorScheme = EditorLanguages.colorScheme(darkTheme)
    }

    LaunchedEffect(decoded, target.name) {
        if (decoded != null) language = EditorLanguages.languageFor(target.name)
    }

    LaunchedEffect(decoded, editorRef.value) {
        val d = decoded ?: return@LaunchedEffect
        val editor = editorRef.value ?: return@LaunchedEffect
        if (editor.text.toString() != d.text) editor.setText(d.text)
        dirty = false
    }

    DisposableEffect(editorRef.value) {
        val editor = editorRef.value
        val receipt = editor?.subscribeEvent(ContentChangeEvent::class.java) { event, _ ->
            if (event.action != ContentChangeEvent.ACTION_SET_NEW_TEXT) dirty = true
        }
        onDispose { receipt?.unsubscribe() }
    }

    fun save(force: Boolean = false, closeAfter: Boolean = false) {
        val d = decoded ?: return
        val editor = editorRef.value ?: return
        if (saving || reloading) return
        if (!force && stampUnverified) {
            closeAfterSave = closeAfter
            conflict = true
            return
        }
        val text = editor.text.toString()
        saving = true
        saveError = null
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { encodeText(text, d.charset, d.lineEnding, d.bom) }
                if (bytes.size > MAX_EDIT_BYTES) throw IOException("文件超过 2 MB，无法保存")
                var conflictDetected = false
                var remoteCommitId: String? = null
                var newStamp: FileStamp? = null
                var newLocalState: LocalTargetState? = null
                var newRemoteState: RemoteTargetState? = null
                val expectedLocal = if (force) null else localState
                val expectedRemote = if (force) null else remoteState
                // 写入与结果交付都放在不可取消段：页面销毁后仍完成提交、刷新父页面并确认记录
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) {
                        if (!force) {
                            val changed = if (target.pane == Pane.Local) {
                                val current = LocalFileTree.targetState(File(target.path), followLinks = true)
                                current?.let { FileStamp(it.size, it.modifiedAt) } != stamp || current != expectedLocal
                            } else {
                                val currentState = remote?.statState(target.path)
                                val current = currentState?.let { FileStamp(it.size, it.modifiedAt) }
                                val sameState = currentState != null && expectedRemote != null &&
                                    currentState == expectedRemote.copy(contentHash = null) &&
                                    (expectedRemote.contentHash == null || remote?.contentHash(target.path) == expectedRemote.contentHash)
                                current != stamp || !sameState
                            }
                            if (changed) {
                                conflictDetected = true
                                return@withContext
                            }
                        }
                        if (target.pane == Pane.Local) {
                            val file = File(target.path)
                            writeLocalTextFile(file, bytes, expectedState = expectedLocal)
                            // 写入已提交；回读内容与本次写入一致且读取前后文件状态一致才作为已核验基线
                            val verified = runCatching {
                                val (content, state) = readLocalTextFile(file)
                                if (content.contentEquals(bytes)) state else null
                            }.getOrNull()
                            if (verified != null) {
                                newStamp = FileStamp(verified.size, verified.modifiedAt)
                                newLocalState = verified
                            }
                        } else {
                            val r = remote ?: throw IOException("SFTP 未连接")
                            remoteCommitId = r.writeBytes(target.path, bytes, force, expectedTarget = expectedRemote)
                            // 写入已提交；回读内容与本次写入一致且前后状态一致才作为已核验基线（远程戳只有秒级精度）
                            val verified = runCatching {
                                val before = r.statState(target.path)
                                val content = r.readBytes(target.path, MAX_EDIT_BYTES.toLong())
                                val after = r.statState(target.path)
                                if (before != null && before == after && content.contentEquals(bytes)) {
                                    after.copy(contentHash = sha256Hex(content))
                                } else {
                                    null
                                }
                            }.getOrNull()
                            if (verified != null) {
                                newStamp = FileStamp(verified.size, verified.modifiedAt)
                                newRemoteState = verified
                            }
                        }
                    }
                    if (conflictDetected) {
                        closeAfterSave = closeAfter
                        conflict = true
                    } else {
                        val committedUnverified = newStamp == null
                        stamp = newStamp
                        localState = newLocalState
                        remoteState = newRemoteState
                        stampUnverified = committedUnverified
                        resultUnknown = false
                        onSaved()
                        // 结果已交付页面后再清除待确认记录；页面已销毁则保留记录供下次核对
                        val recordCleared = if (remoteCommitId != null) {
                            if (scope.isActive) {
                                remote?.acknowledgeCommit(remoteCommitId) ?: true
                            } else {
                                LocalStore.clearPendingCommitActive(remoteCommitId)
                                false
                            }
                        } else {
                            true
                        }
                        val stillSame = editorRef.value?.text?.toString() == text
                        if (stillSame) {
                            dirty = false
                            val saved = context.getString(if (committedUnverified) R.string.editor_saved_unverified else R.string.editor_saved)
                            message = if (recordCleared) saved else "$saved；${context.getString(R.string.sftp_commit_record_clear_failed)}"
                            if (closeAfter) onClose()
                        } else {
                            dirty = true
                            val saved = context.getString(R.string.editor_saved_with_new_edits)
                            message = if (recordCleared) saved else "$saved；${context.getString(R.string.sftp_commit_record_clear_failed)}"
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ReplaceResultUnknownException) {
                stampUnverified = true
                resultUnknown = true
                val errorText = context.editorErrorText(e)
                saveError = errorText
                message = context.getString(R.string.editor_save_failed, errorText)
            } catch (e: Exception) {
                val errorText = context.editorErrorText(e)
                saveError = errorText
                message = context.getString(R.string.editor_save_failed, errorText)
            } finally {
                saving = false
            }
        }
    }

    fun requestBack() {
        if (saving) {
            message = context.getString(R.string.editor_saving)
            return
        }
        if (reloading) {
            message = context.getString(R.string.editor_reloading)
            return
        }
        if (dirty) showUnsaved = true else onClose()
    }

    BackHandler { requestBack() }

    Column(
        Modifier
            .fillMaxSize()
            .background(LuminColors.SurfaceBase)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent()
                    }
                }
            }
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LuminPageHeader(
            title = target.name,
            subtitle = target.path,
            onBack = { requestBack() },
            actions = {
                LuminPrimaryButton(onClick = { save() }, enabled = decoded != null && !saving && !reloading) {
                    Text(stringResource(if (saving) R.string.editor_saving else R.string.editor_save))
                }
            },
        )

        decoded?.let { d ->
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    buildString {
                        if (language != null) languageNameFor(target.name)?.let { append("$it · ") }
                        append("${d.charset.displayName()} · ${d.lineEnding.name}")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = LuminColors.TextMuted,
                )
                if (dirty) {
                    Text(
                        stringResource(R.string.editor_dirty),
                        style = MaterialTheme.typography.bodySmall,
                        color = LuminColors.Accent,
                    )
                }
            }
        }

        saveError?.let {
            SelectionContainer {
                Text(
                    it,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 120.dp)
                        .clip(LuminControlShape)
                        .background(LuminColors.SurfaceSunken)
                        .verticalScroll(rememberScrollState())
                        .padding(8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = LuminColors.Danger,
                )
            }
        }

        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            when {
                loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.editor_loading), color = LuminColors.TextMuted)
                }
                loadError != null -> Box(
                    Modifier.fillMaxSize().padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    LuminEmptyState(
                        title = stringResource(R.string.editor_open_failed),
                        description = loadError,
                        actionLabel = stringResource(if (loadFatal) R.string.back else R.string.sftp_retry),
                        onAction = { if (loadFatal) onClose() else scope.launch { loadFile() } },
                    )
                }
                decoded != null -> AndroidView(
                    modifier = Modifier.fillMaxSize().clip(LuminControlShape),
                    factory = { ctx ->
                        CodeEditor(ctx).apply {
                            setTypefaceText(Typeface.MONOSPACE)
                            setTypefaceLineNumber(Typeface.MONOSPACE)
                            setTextSize(14f)
                            setLineSpacing(0f, 1.2f)
                            setTabWidth(4)
                            setWordwrap(true)
                            setLineNumberEnabled(true)
                            setHighlightCurrentLine(true)
                            setHighlightBracketPair(true)
                            setEditable(!reloading)
                            setScalable(true)
                            setColorScheme(colorScheme ?: fallbackScheme)
                            language?.let { setEditorLanguage(it) }
                            editorRef.value = this
                        }
                    },
                    onRelease = { editor ->
                        if (editorRef.value === editor) editorRef.value = null
                        (editor.colorScheme as? TextMateColorScheme)?.detachEditor(editor)
                        editor.release()
                    },
                    update = { editor ->
                        editorRef.value = editor
                        if (editor.isEditable != !reloading) editor.setEditable(!reloading)
                        val scheme = colorScheme ?: fallbackScheme
                        if (editor.colorScheme !== scheme) {
                            runCatching { editor.setColorScheme(scheme) }
                                .onFailure { AppLog.e("Editor", "apply color scheme failed", it) }
                        }
                        val lang = language
                        if (lang != null && editor.editorLanguage !== lang) {
                            runCatching { editor.setEditorLanguage(lang) }
                                .onFailure { AppLog.e("Editor", "apply language failed", it) }
                        }
                    },
                )
            }
        }
    }

    if (showUnsaved) {
        Dialog(onDismissRequest = { showUnsaved = false }) {
            LuminDialogCard {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.editor_unsaved_title), style = MaterialTheme.typography.titleLarge, color = LuminColors.TextPrimary)
                    Text(stringResource(R.string.editor_unsaved_message), style = MaterialTheme.typography.bodyMedium, color = LuminColors.TextSecondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        LuminSecondaryButton(
                            onClick = { showUnsaved = false; onClose() },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.editor_discard)) }
                        LuminSecondaryButton(
                            onClick = { showUnsaved = false },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.cancel)) }
                        LuminPrimaryButton(
                            onClick = { showUnsaved = false; save(closeAfter = true) },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.editor_save)) }
                    }
                }
            }
        }
    }

    if (conflict) {
        Dialog(onDismissRequest = { conflict = false }) {
            LuminDialogCard {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.editor_conflict_title), style = MaterialTheme.typography.titleLarge, color = LuminColors.TextPrimary)
                    Text(
                        stringResource(
                            when {
                                resultUnknown -> R.string.editor_conflict_unknown_message
                                stampUnverified -> R.string.editor_conflict_unverified_message
                                else -> R.string.editor_conflict_message
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = LuminColors.TextSecondary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        LuminSecondaryButton(
                            onClick = { conflict = false },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.cancel)) }
                        LuminSecondaryButton(
                            onClick = { conflict = false; startReload() },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.editor_reload)) }
                        LuminPrimaryButton(
                            onClick = { conflict = false; save(force = true, closeAfter = closeAfterSave) },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.editor_overwrite)) }
                    }
                }
            }
        }
    }
}
