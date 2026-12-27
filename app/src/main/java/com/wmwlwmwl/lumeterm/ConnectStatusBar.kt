package com.wmwlwmwl.lumeterm

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
fun ConnectStatusBar(connecting: Boolean, conn: Connection, connectDetails: List<String>, onCancel: (() -> Unit)? = null, logVersion: Int = 0) {
    if (!connecting) return
    BoxWithConstraints(modifier = Modifier.fillMaxSize().background(LuminColors.TerminalBg)) {
        val logMaxHeight = minOf(240.dp, (maxHeight - 220.dp).coerceAtLeast(80.dp))
        val logScrollState = rememberScrollState()
        LaunchedEffect(logVersion) {
            withFrameNanos { }
            logScrollState.scrollTo(logScrollState.maxValue)
        }
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("LumeTerm", color = LuminColors.TerminalText, style = MaterialTheme.typography.headlineLarge)
                    Spacer(Modifier.height(28.dp))
                    Text(stringResource(R.string.connecting), color = LuminColors.TerminalText, style = MaterialTheme.typography.headlineMedium)
                    Spacer(Modifier.height(16.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), color = LuminColors.TerminalCursor, strokeWidth = 2.dp)
                        Text("${conn.username}@${conn.host}:${conn.port}", color = LuminColors.TerminalText)
                    }
                    if (onCancel != null) {
                        Spacer(Modifier.height(20.dp))
                        LuminSecondaryButton(onClick = onCancel) {
                            Text(stringResource(R.string.cancel))
                        }
                    }
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(LuminColors.TerminalBg)
                    .padding(10.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = logMaxHeight)
                        .verticalScroll(logScrollState),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    connectDetails.forEach { detail ->
                        Text(
                            detail,
                            color = LuminColors.TerminalText,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
