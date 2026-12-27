package com.wmwlwmwl.lumeterm

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.ReorderableLazyListState

@Composable
fun HomePage(
    connections: List<Connection>,
    credentials: List<Credential>,
    orderedGroups: List<String>,
    groupedConnections: Map<String, List<Connection>>,
    collapsedGroups: SnapshotStateList<String>,
    searchQuery: String,
    onSearchChange: (String) -> Unit,
    hideSensitive: Boolean,
    onToggleHideSensitive: () -> Unit,
    onOpenSettings: () -> Unit,
    onAddServer: () -> Unit,
    onOpenCredentials: () -> Unit,
    onCollapseAll: () -> Unit,
    onExpandAll: () -> Unit,
    onConnect: (Connection) -> Unit,
    onOpenFiles: (Connection) -> Unit,
    onEdit: (Connection) -> Unit,
    onClone: (Connection) -> Unit,
    onDelete: (Connection) -> Unit,
    onMoveServer: (serverId: String, targetServerId: String) -> Boolean,
    onServerDragStarted: () -> Unit,
    onServerDragStopped: () -> Unit,
    onGroupDragStarted: () -> Unit,
    onGroupDragStopped: () -> Unit,
    homeLazyListState: LazyListState,
    homeReorderableState: ReorderableLazyListState,
) {
    val allCollapsed = orderedGroups.isNotEmpty() && orderedGroups.all { it in collapsedGroups }
    // 分组身份就是连接原始 group 字段（空串=未分组），仅显示时替换成“未分组”文案
    val ungroupedLabel = stringResource(R.string.ungrouped)
    LazyColumn(
        Modifier.fillMaxSize().background(LuminColors.SurfaceBase).luminPagePadding(),
        state = homeLazyListState,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            LuminPageHeader(
                title = stringResource(R.string.app_name),
                subtitle = stringResource(R.string.server_count, connections.size),
            ) {
                LuminSecondaryButton(onClick = onOpenSettings) {
                    Text(stringResource(R.string.settings_title))
                }
                LuminPrimaryButton(onClick = onAddServer) {
                    Text(stringResource(R.string.add))
                }
            }
        }
        item {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchChange,
                label = { Text(stringResource(R.string.search_servers)) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = if (searchQuery.isNotEmpty()) {
                    {
                        IconButton(onClick = { onSearchChange("") }) {
                            Icon(Icons.Default.Clear, contentDescription = stringResource(R.string.clear_search))
                        }
                    }
                } else {
                    null
                },
                modifier = Modifier.fillMaxWidth(),
                shape = LuminControlShape,
                colors = luminTextFieldColors(),
                singleLine = true,
            )
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LuminSecondaryButton(onClick = onToggleHideSensitive, modifier = Modifier.weight(1f)) {
                    Text(if (hideSensitive) stringResource(R.string.show_sensitive_short) else stringResource(R.string.hide_sensitive_short))
                }
                LuminSecondaryButton(onClick = onOpenCredentials, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.credentials))
                }
                if (orderedGroups.isNotEmpty()) {
                    LuminSecondaryButton(
                        onClick = { if (allCollapsed) onExpandAll() else onCollapseAll() },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (allCollapsed) stringResource(R.string.expand_groups) else stringResource(R.string.collapse_groups))
                    }
                }
            }
        }
        if (orderedGroups.isEmpty()) {
            item {
                if (homeSearchHasNoResults(searchQuery, connections.size, orderedGroups.size)) {
                    LuminEmptyState(
                        title = stringResource(R.string.no_search_results_title),
                        description = stringResource(R.string.no_search_results_hint),
                        actionLabel = stringResource(R.string.clear_search),
                        onAction = { onSearchChange("") },
                    )
                } else {
                    LuminEmptyState(
                        title = stringResource(R.string.no_servers_title),
                        description = stringResource(R.string.no_servers_hint),
                        actionLabel = stringResource(R.string.add),
                        onAction = onAddServer,
                    )
                }
            }
        }
        orderedGroups.forEach { groupName ->
            val groupConnections = groupedConnections[groupName].orEmpty()
            val collapsed = collapsedGroups.contains(groupName)
            item(key = "group-$groupName") {
                ReorderableItem(homeReorderableState, key = "group-$groupName") { isDragging ->
                    Card(
                        Modifier.fillMaxWidth().alpha(if (isDragging) 0.75f else 1f),
                        shape = LuminCardShape,
                        colors = CardDefaults.cardColors(containerColor = LuminColors.SurfaceOverlay),
                        border = BorderStroke(1.dp, LuminColors.BorderSubtle),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .longPressDraggableHandle(
                                        onDragStarted = { onGroupDragStarted() },
                                        onDragStopped = { onGroupDragStopped() },
                                    )
                                    .clickable {
                                        if (collapsedGroups.contains(groupName)) collapsedGroups.remove(groupName)
                                        else collapsedGroups.add(groupName)
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                LuminFolderIcon(open = !collapsed)
                                Spacer(Modifier.size(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(groupName.ifEmpty { ungroupedLabel }, style = MaterialTheme.typography.titleMedium, color = LuminColors.TextPrimary)
                                    Text(
                                        stringResource(R.string.server_count, groupConnections.size),
                                        color = LuminColors.TextMuted,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                Text("⋮⋮", color = LuminColors.TextMuted, style = MaterialTheme.typography.bodySmall)
                            }
                            if (!collapsed) {
                                val dragState = remember { ServerRowDragState() }
                                groupConnections.forEachIndexed { index, conn ->
                                    if (index > 0) Spacer(Modifier.height(2.dp))
                                    key(conn.id) {
                                        DraggableServerRow(
                                            conn = conn,
                                            siblings = groupConnections,
                                            dragState = dragState,
                                            credentials = credentials,
                                            hideSensitive = hideSensitive,
                                            onConnect = { onConnect(conn) },
                                            onOpenFiles = { onOpenFiles(conn) },
                                            onEdit = { onEdit(conn) },
                                            onClone = { onClone(conn) },
                                            onDelete = { onDelete(conn) },
                                            onMoveServer = onMoveServer,
                                            onDragStarted = onServerDragStarted,
                                            onDragStopped = onServerDragStopped,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 单组内的服务器行拖拽状态：拖拽行按手指偏移显示，越过相邻行中线时换位 */
private class ServerRowDragState {
    var draggingId by mutableStateOf<String?>(null)
    var offsetY by mutableStateOf(0f)
    val tops = mutableStateMapOf<String, Float>()
    val heights = mutableStateMapOf<String, Float>()
}

@Composable
private fun DraggableServerRow(
    conn: Connection,
    siblings: List<Connection>,
    dragState: ServerRowDragState,
    credentials: List<Credential>,
    hideSensitive: Boolean,
    onConnect: () -> Unit,
    onOpenFiles: () -> Unit,
    onEdit: () -> Unit,
    onClone: () -> Unit,
    onDelete: () -> Unit,
    onMoveServer: (String, String) -> Boolean,
    onDragStarted: () -> Unit,
    onDragStopped: () -> Unit,
) {
    // 拖拽手势由 pointerInput 长期持有，兄弟列表/回调经 rememberUpdatedState 保持最新
    val latestSiblings = rememberUpdatedState(siblings)
    val latestMove = rememberUpdatedState(onMoveServer)
    val dragging = dragState.draggingId == conn.id
    Box(
        Modifier
            .fillMaxWidth()
            .zIndex(if (dragging) 1f else 0f)
            .onGloballyPositioned { coordinates ->
                // 这里取未应用拖动平移的布局位置；求落点时再加 offsetY，避免重复计算偏移
                dragState.tops[conn.id] = coordinates.positionInParent().y
                dragState.heights[conn.id] = coordinates.size.height.toFloat()
            },
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .graphicsLayer { translationY = if (dragging) dragState.offsetY else 0f },
        ) {
            CompactConnectionRow(
                conn = conn,
                credentials = credentials,
                onConnect = onConnect,
                onOpenFiles = onOpenFiles,
                onEdit = onEdit,
                onClone = onClone,
                onDelete = onDelete,
                hideSensitive = hideSensitive,
                dragHandleModifier = Modifier.pointerInput(conn.id) {
                    detectDragGesturesAfterLongPress(
                        onDragStart = {
                            dragState.draggingId = conn.id
                            dragState.offsetY = 0f
                            onDragStarted()
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            dragState.offsetY += dragAmount.y
                            resolveServerDragMove(dragState, latestSiblings.value, latestMove.value)
                        },
                        onDragEnd = {
                            dragState.draggingId = null
                            dragState.offsetY = 0f
                            onDragStopped()
                        },
                        onDragCancel = {
                            dragState.draggingId = null
                            dragState.offsetY = 0f
                            onDragStopped()
                        },
                    )
                },
            )
        }
    }
}

/** 每次拖动事件最多与相邻行换位一次；换位后按实际布局位移补偿，保证行继续跟随手指 */
private fun resolveServerDragMove(
    state: ServerRowDragState,
    siblings: List<Connection>,
    onMoveServer: (String, String) -> Boolean,
) {
    val draggingId = state.draggingId ?: return
    val ids = siblings.map { it.id }
    val index = ids.indexOf(draggingId)
    if (index < 0) return
    val top = state.tops[draggingId] ?: return
    if (state.offsetY > 0f) {
        val nextId = ids.getOrNull(index + 1) ?: return
        val nextTop = state.tops[nextId] ?: return
        val nextHeight = state.heights[nextId] ?: return
        if (top + (state.heights[draggingId] ?: 0f) + state.offsetY > nextTop + nextHeight / 2f) {
            // 只有真的换位了才补偿偏移，否则行会突然跳动
            if (onMoveServer(draggingId, nextId)) {
                // 布局位移包含行间距（兄弟行之间还有 Spacer/间距），按实际位移差补偿
                state.offsetY -= nextTop - top
            }
        }
    } else if (state.offsetY < 0f) {
        val prevId = ids.getOrNull(index - 1) ?: return
        val prevTop = state.tops[prevId] ?: return
        val prevHeight = state.heights[prevId] ?: return
        if (top + state.offsetY < prevTop + prevHeight / 2f) {
            if (onMoveServer(draggingId, prevId)) {
                state.offsetY += top - prevTop
            }
        }
    }
}

internal fun connectionMatchesSearch(conn: Connection, query: String): Boolean =
    conn.name.contains(query, ignoreCase = true) ||
        conn.host.contains(query, ignoreCase = true) ||
        conn.username.contains(query, ignoreCase = true) ||
        conn.group.contains(query, ignoreCase = true)

internal fun homeSearchHasNoResults(searchQuery: String, totalConnections: Int, visibleGroups: Int): Boolean =
    searchQuery.isNotBlank() && totalConnections > 0 && visibleGroups == 0
