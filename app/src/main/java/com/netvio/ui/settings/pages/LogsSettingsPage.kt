package com.netvio.ui.settings.pages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.netvio.core.logs.NetvioLog
import com.netvio.ui.components.LocalSnackbarController
import com.netvio.ui.settings.components.OpenSettingsSectionHeader
import com.netvio.ui.settings.components.SettingsScaffold
import com.netvio.ui.settings.components.settingsPressable
import com.netvio.ui.theme.Dimens
import com.netvio.ui.theme.NetvioColors
import com.netvio.ui.theme.ShapeM

private enum class LogTab(val title: String, val filePrefix: String) {
    Player("Player logs", "netvio-player-logs"),
    App("App logs", "netvio-app-logs")
}

@Composable
fun LogsSettingsPage(
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val snackbar = LocalSnackbarController.current
    var tab by remember { mutableStateOf(LogTab.Player) }

    val playerLines by NetvioLog.playerLines.collectAsState()
    val appLines by NetvioLog.appLines.collectAsState()
    val lines = if (tab == LogTab.Player) playerLines else appLines

    SettingsScaffold(
        title = "Diagnostics",
        onBack = onBack,
        modifier = modifier
    ) { _ ->
        OpenSettingsSectionHeader(
            title = "Player & app logs",
            description = "Playback and app diagnostics in one place, kept separate. " +
                "Last ${NetvioLog.MAX_LINES} lines each, secrets removed. " +
                "Logs survive a crash: the previous session stays above the marker."
        )

        Spacer(modifier = Modifier.height(Dimens.spacing12))

        // Tabs
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(999.dp))
                .background(Color.White.copy(alpha = 0.06f))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            LogTab.entries.forEach { entry ->
                val selected = tab == entry
                val count = if (entry == LogTab.Player) playerLines.size else appLines.size
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (selected) Color.White else Color.Transparent)
                        .settingsPressable(onClick = { tab = entry })
                        .padding(vertical = 10.dp)
                ) {
                    Text(
                        text = "${entry.title} ($count)",
                        style = TextStyle(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (selected) Color.Black else NetvioColors.TextWhite72
                        ),
                        modifier = Modifier.padding(horizontal = 8.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(Dimens.spacing12))

        // Actions
        Row(horizontalArrangement = Arrangement.spacedBy(Dimens.spacing8)) {
            LogActionButton("Copy all") {
                val text = if (tab == LogTab.Player) NetvioLog.playerText() else NetvioLog.appText()
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(tab.title, text))
                snackbar.show("${tab.title} copied")
            }
            LogActionButton("Share") {
                val text = if (tab == LogTab.Player) NetvioLog.playerText() else NetvioLog.appText()
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val fileName = "${tab.filePrefix}-$stamp.txt"
                val dir = File(context.cacheDir, "logs").apply { mkdirs() }
                val file = File(dir, fileName).apply { writeText(text) }
                val uri = FileProvider.getUriForFile(
                    context, "${context.packageName}.fileprovider", file
                )
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "Netvio ${tab.title} $stamp")
                    // Display name for receivers: without EXTRA_TITLE some
                    // transfer apps rename the stream to their own pattern
                    // instead of netvio-player-logs-*.txt / netvio-app-logs-*.txt.
                    putExtra(Intent.EXTRA_TITLE, fileName)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    // No EXTRA_TEXT: with type text/plain receivers prefer the
                    // text extra and ignore the stream, sharing the file name
                    // instead of the file.
                    clipData = ClipData.newUri(context.contentResolver, fileName, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(intent, "Share ${tab.title}").apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(chooser)
            }
            LogActionButton("Clear") {
                if (tab == LogTab.Player) NetvioLog.clearPlayer() else NetvioLog.clearApp()
                snackbar.show("${tab.title} cleared")
            }
        }

        Spacer(modifier = Modifier.height(Dimens.spacing12))

        // Log lines
        val listState = rememberLazyListState()
        LaunchedEffect(lines.size, tab) {
            if (lines.isNotEmpty()) listState.scrollToItem(lines.lastIndex)
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(520.dp)
                .clip(ShapeM)
                .background(Color.Black.copy(alpha = 0.55f))
                .border(0.5.dp, Color.White.copy(alpha = 0.10f), ShapeM)
                .padding(Dimens.spacing12)
        ) {
            if (lines.isEmpty()) {
                Text(
                    text = "No ${tab.title.lowercase()} yet. " +
                        if (tab == LogTab.Player) "Play something and come back."
                        else "Use the app and come back.",
                    style = TextStyle(fontSize = 12.sp, color = NetvioColors.TextWhite42)
                )
            } else {
                SelectionContainer {
                    LazyColumn(state = listState) {
                        items(lines) { line ->
                            Text(
                                text = line.formatted(),
                                style = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.5.sp,
                                    lineHeight = 14.sp,
                                    color = when (line.level) {
                                        "E", "F" -> Color(0xFFF6A2A5)
                                        "W" -> Color(0xFFFFD28A)
                                        else -> NetvioColors.TextWhite72
                                    }
                                )
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(Dimens.spacing24))
    }
}

@Composable
private fun LogActionButton(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color.White.copy(alpha = 0.08f))
            .border(0.5.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(999.dp))
            .settingsPressable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 9.dp)
    ) {
        Text(
            text = label,
            style = TextStyle(
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = NetvioColors.TextWhite96
            )
        )
    }
}
