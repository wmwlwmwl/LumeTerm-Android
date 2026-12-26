@file:OptIn(ExperimentalFoundationApi::class)

package com.wmwlwmwl.lumeterm

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
fun CompactConnectionRow(
    conn: Connection,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
    onClone: () -> Unit,
    onDelete: () -> Unit,
    onOpenFiles: () -> Unit = {},
    credentials: List<Credential> = emptyList(),
    hideSensitive: Boolean = false,
    dragHandleModifier: Modifier = Modifier,
) {
    var showMenu by remember { mutableStateOf(false) }
    val reorderLabel = stringResource(R.string.reorder_handle)
    val context = LocalContext.current
    val effective = conn.withCredential(credentials)
    fun copyText(text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("LumeTerm", text))
        Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
    }
    fun copyPassword() {
        if (effective.authMethod == "password" && effective.password.isNotEmpty()) {
            copyText(effective.password)
        } else {
            Toast.makeText(context, R.string.copy_failed, Toast.LENGTH_SHORT).show()
        }
    }
    Card(
        Modifier.fillMaxWidth(),
        shape = LuminControlShape,
        colors = CardDefaults.cardColors(containerColor = LuminColors.SurfaceSunken),
        border = BorderStroke(1.dp, LuminColors.BorderSubtle),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            // 拖拽手柄独立于整行点击区域，长按拖动排序，不会误触发连接/菜单
            Box(
                modifier = dragHandleModifier
                    .defaultMinSize(minWidth = 40.dp, minHeight = 48.dp)
                    .semantics { contentDescription = reorderLabel }
                    .padding(start = 8.dp, top = 6.dp, bottom = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "⋮⋮",
                    color = LuminColors.TextMuted,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
            }
            Row(
                Modifier
                    .weight(1f)
                    .combinedClickable(onClick = onConnect, onLongClick = { showMenu = true })
                    .padding(start = 6.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(conn.name.ifBlank { conn.host }, style = MaterialTheme.typography.titleMedium, color = LuminColors.TextPrimary)
                    Text(
                        if (hideSensitive) "•••@•••:•••" else "${conn.username}@${conn.host}:${conn.port}",
                        style = MaterialTheme.typography.bodySmall,
                        color = LuminColors.TextMuted,
                    )
                }
                Box {
                    IconButton(onClick = { showMenu = true }) {
                        Icon(
                            Icons.Default.MoreVert,
                            contentDescription = stringResource(R.string.more),
                            tint = LuminColors.TextMuted,
                        )
                    }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        // 与 PC 端一致：密码复制/SSH 链接仅对密码认证（含密码凭证引用）的服务器显示，
                        // 私钥认证时隐藏，避免「显示却必失败」和暴露遗留密码
                        val isPasswordAuth = effective.authMethod == "password"
                        DropdownMenuItem(text = { Text(stringResource(R.string.connect)) }, onClick = { showMenu = false; onConnect() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.sftp_file_manager)) }, onClick = { showMenu = false; onOpenFiles() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.edit)) }, onClick = { showMenu = false; onEdit() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.clone)) }, onClick = { showMenu = false; onClone() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.copy_ip)) }, onClick = { showMenu = false; copyText(conn.host) })
                        if (isPasswordAuth) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.copy_password)) }, onClick = { showMenu = false; copyPassword() })
                        }
                        DropdownMenuItem(text = { Text(stringResource(R.string.copy_port)) }, onClick = { showMenu = false; copyText(conn.port.toString()) })
                        if (isPasswordAuth) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.copy_ssh_link)) }, onClick = { showMenu = false; copyText(buildSshLink(effective)) })
                        }
                        DropdownMenuItem(text = { Text(stringResource(R.string.delete)) }, onClick = { showMenu = false; onDelete() })
                    }
                }
            }
        }
    }
}

@Composable
fun ConnectionCard(
    conn: Connection,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
    onClone: () -> Unit,
    onDelete: () -> Unit,
) {
    LuminCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(conn.name.ifBlank { conn.host }, style = MaterialTheme.typography.titleLarge, color = LuminColors.TextPrimary)
            Text("${conn.username}@${conn.host}:${conn.port}", color = LuminColors.Accent)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                LuminPrimaryButton(onClick = onConnect) { Text(stringResource(R.string.connect)) }
                LuminSecondaryButton(onClick = onEdit) { Text(stringResource(R.string.edit)) }
                LuminSecondaryButton(onClick = onClone) { Text(stringResource(R.string.clone)) }
                LuminDangerButton(onClick = onDelete) { Text(stringResource(R.string.delete)) }
            }
        }
    }
}

/** 生成 ssh://用户名:密码@主机:端口；仅密码认证带密码段，IPv6 主机自动加方括号 */
private fun buildSshLink(conn: Connection): String {
    val host = if (conn.host.contains(':') && !conn.host.startsWith("[")) "[${conn.host}]" else conn.host
    val user = Uri.encode(conn.username)
    val password = if (conn.authMethod == "password") conn.password else ""
    val auth = if (password.isNotEmpty()) "$user:${Uri.encode(password)}" else user
    return "ssh://$auth@$host:${conn.port}"
}
