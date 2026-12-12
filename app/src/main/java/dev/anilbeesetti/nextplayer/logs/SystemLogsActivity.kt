package dev.anilbeesetti.nextplayer.logs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import dev.anilbeesetti.nextplayer.core.common.logs.AppLog
import dev.anilbeesetti.nextplayer.core.ui.R
import dev.anilbeesetti.nextplayer.core.ui.designsystem.NextIcons
import dev.anilbeesetti.nextplayer.core.ui.theme.NextPlayerTheme
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full diagnostic view: device facts, the in-process event trail, the crash reports written by
 * [AppLog], and the `logcat` of this process — with level/search filters and an export to a
 * `.txt` file, either through the share sheet or as a document the user picks.
 */
class SystemLogsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            NextPlayerTheme {
                SystemLogsScreen(onBack = { finish() })
            }
        }
    }
}

private const val MAX_VISIBLE_LINES = 2500
private const val LEVEL_ORDER = "VDIWEFA"
private const val REFRESH_INTERVAL_MS = 2_000L

private enum class LogFilter(val minLevel: Char) {
    ALL('V'),
    WARNINGS('W'),
    ERRORS('E'),
}

private fun levelRank(level: Char): Int {
    val index = LEVEL_ORDER.indexOf(level)
    return if (index < 0) 0 else index
}

private fun matchesQuery(text: String, query: String): Boolean {
    if (query.isBlank()) return true
    return text.contains(
        query,
        ignoreCase = true,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SystemLogsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var snapshot by remember { mutableStateOf<SystemLogsReader.Snapshot?>(null) }
    var filter by remember { mutableStateOf(LogFilter.ALL) }
    var query by remember { mutableStateOf("") }
    var autoRefresh by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    val refresh: () -> Unit = {
        scope.launch {
            snapshot = SystemLogsReader.read(context = context)
        }
    }

    LaunchedEffect(Unit) { refresh() }

    LaunchedEffect(autoRefresh) {
        while (autoRefresh) {
            delay(
                timeMillis = REFRESH_INTERVAL_MS,
            )
            snapshot = SystemLogsReader.read(context = context)
        }
    }

    val logcatLevel = remember { Regex("""\s([VDIWEFA])\s""") }

    val appEventLines = remember(
        snapshot,
        filter,
        query,
    ) {
        snapshot?.appEvents.orEmpty()
            .filter { entry -> levelRank(entry.level) >= levelRank(filter.minLevel) }
            .filter { entry ->
                matchesQuery(
                    "${entry.tag} ${entry.message}",
                    query,
                )
            }
            .map(AppLog::formatEntry)
    }
    val logcatLines = remember(
        snapshot,
        filter,
        query,
    ) {
        snapshot?.logcat.orEmpty()
            .filter { line ->
                val level = logcatLevel.find(line)?.groupValues?.get(1)?.firstOrNull() ?: 'V'
                val highEnough = levelRank(level) >= levelRank(filter.minLevel)
                highEnough && matchesQuery(
                    line,
                    query,
                )
            }
    }
    val crashLines = remember(snapshot) {
        snapshot?.crashReports.orEmpty().map { report ->
            "--- ${report.file.name} ---\n${report.text}"
        }
    }

    val visibleCount = crashLines.size + appEventLines.size + logcatLines.size

    val reportText = remember(
        snapshot,
        appEventLines,
        logcatLines,
        crashLines,
        filter,
        query,
    ) {
        snapshot?.let { current ->
            buildString {
                appendLine("Next Player - system logs")
                appendLine("Captured at: ${AppLog.formatStamp(current.capturedAtMs)}")
                if (filter != LogFilter.ALL || query.isNotBlank()) {
                    appendLine("Filter: level>=${filter.name} query=\"$query\"")
                }
                appendLine("=".repeat(60))
                appendLine("[device]")
                appendLine(current.deviceInfo)
                appendLine()
                appendLine("=".repeat(60))
                appendLine("[crash reports] ${crashLines.size} files")
                if (crashLines.isEmpty()) {
                    appendLine("(none)")
                } else {
                    crashLines.forEach { block ->
                        appendLine(block)
                        appendLine()
                    }
                }
                appendLine("=".repeat(60))
                appendLine("[app events] ${appEventLines.size} entries")
                appEventLines.forEach { line -> appendLine(line) }
                appendLine()
                appendLine("=".repeat(60))
                appendLine("[logcat] ${logcatLines.size} lines")
                logcatLines.forEach { line -> appendLine(line) }
            }
        }
    }

    val saveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        val text = reportText ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val written = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(text.toByteArray())
                    }
                    true
                }.getOrDefault(false)
            }
            val message = if (written) R.string.logs_saved else R.string.logs_save_failed
            Toast.makeText(
                context,
                context.getString(message),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(R.string.logs_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = NextIcons.ArrowBack,
                            contentDescription = stringResource(R.string.navigate_up),
                        )
                    }
                },
                actions = {
                    IconButton(onClick = refresh) {
                        Icon(
                            imageVector = NextIcons.Refresh,
                            contentDescription = stringResource(R.string.logs_refresh),
                        )
                    }
                },
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(
                            horizontal = 12.dp,
                            vertical = 8.dp,
                        ),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = {
                            val stamp = AppLog.formatFileStamp(System.currentTimeMillis())
                            saveLauncher.launch("nextplayer-logs-$stamp.txt")
                        },
                        modifier = Modifier.weight(weight = 1f),
                    ) {
                        Text(text = stringResource(R.string.logs_save_txt))
                    }
                    IconButton(
                        onClick = {
                            val text = reportText ?: return@IconButton
                            scope.launch {
                                val uri = withContext(Dispatchers.IO) {
                                    writeCacheFile(
                                        context,
                                        text,
                                    )
                                }
                                if (uri != null) {
                                    shareLogs(
                                        context,
                                        uri,
                                    )
                                }
                            }
                        },
                    ) {
                        Icon(
                            imageVector = NextIcons.Share,
                            contentDescription = stringResource(R.string.logs_share),
                        )
                    }
                    IconButton(
                        onClick = {
                            val text = reportText ?: return@IconButton
                            val clipboard = context.getSystemService(
                                Context.CLIPBOARD_SERVICE,
                            ) as ClipboardManager
                            clipboard.setPrimaryClip(
                                ClipData.newPlainText(
                                    "Next Player logs",
                                    text,
                                ),
                            )
                            Toast.makeText(
                                context,
                                context.getString(R.string.logs_copied),
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                    ) {
                        Icon(
                            imageVector = NextIcons.Copy,
                            contentDescription = stringResource(R.string.logs_copy),
                        )
                    }
                    IconButton(onClick = { confirmClear = true }) {
                        Icon(
                            imageVector = NextIcons.Delete,
                            contentDescription = stringResource(R.string.logs_clear),
                        )
                    }
                }
            }
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(state = rememberScrollState())
                .padding(paddingValues = paddingValues)
                .padding(
                    horizontal = 16.dp,
                    vertical = 8.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(text = stringResource(R.string.logs_search_hint)) },
                leadingIcon = {
                    Icon(
                        imageVector = NextIcons.Search,
                        contentDescription = null,
                    )
                },
                singleLine = true,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LogFilter.entries.forEach { option ->
                    FilterChip(
                        selected = filter == option,
                        onClick = { filter = option },
                        label = { Text(text = stringResource(filterLabel(option))) },
                    )
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(
                    checked = autoRefresh,
                    onCheckedChange = { autoRefresh = it },
                )
                Text(
                    text = stringResource(R.string.logs_auto_refresh),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(modifier = Modifier.weight(weight = 1f))
                Text(
                    text = stringResource(
                        R.string.logs_line_count,
                        visibleCount,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            snapshot?.let { current ->
                Section(title = stringResource(R.string.logs_device)) {
                    LogsBlock(text = current.deviceInfo)
                }
                HorizontalDivider()
            }

            Section(title = stringResource(R.string.logs_crashes)) {
                if (crashLines.isEmpty()) {
                    EmptyHint()
                } else {
                    LogsBlock(text = crashLines.joinToString("\n\n"))
                }
            }

            HorizontalDivider()

            Section(title = stringResource(R.string.logs_events)) {
                if (appEventLines.isEmpty()) {
                    EmptyHint()
                } else {
                    LogsBlock(text = appEventLines.joinToString("\n"))
                }
            }

            HorizontalDivider()

            Section(title = stringResource(R.string.logs_logcat)) {
                if (logcatLines.isEmpty()) {
                    EmptyHint()
                } else {
                    LogsBlock(text = logcatLines.joinToString("\n"))
                }
            }

            if (visibleCount > MAX_VISIBLE_LINES) {
                Text(
                    text = stringResource(
                        R.string.logs_truncated,
                        MAX_VISIBLE_LINES,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(text = stringResource(R.string.logs_clear)) },
            text = { Text(text = stringResource(R.string.logs_clear_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        scope.launch {
                            FullLogExport.clear(context)
                            refresh()
                        }
                    },
                ) {
                    Text(text = stringResource(R.string.logs_clear))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text(text = stringResource(R.string.cancel))
                }
            },
        )
    }
}

private fun filterLabel(option: LogFilter): Int = when (option) {
    LogFilter.ALL -> R.string.logs_filter_all
    LogFilter.WARNINGS -> R.string.logs_filter_warnings
    LogFilter.ERRORS -> R.string.logs_filter_errors
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
        )
        content()
    }
}

@Composable
private fun EmptyHint() {
    Text(
        text = stringResource(R.string.logs_empty),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun LogsBlock(text: String) {
    SelectionContainer(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape = RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .horizontalScroll(state = rememberScrollState())
            .padding(8.dp),
    ) {
        Text(
            text = text,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

private fun writeCacheFile(context: Context, text: String): android.net.Uri? = runCatching {
    val directory = File(
        context.cacheDir,
        AppLog.DIRECTORY,
    ).apply { mkdirs() }
    val stamp = AppLog.formatFileStamp(System.currentTimeMillis())
    val file = File(
        directory,
        "nextplayer-logs-$stamp.txt",
    )
    file.writeText(text)
    FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        file,
    )
}.getOrNull()

private fun shareLogs(context: Context, uri: android.net.Uri) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        clipData = ClipData.newRawUri(
            null,
            uri,
        )
        putExtra(
            Intent.EXTRA_STREAM,
            uri,
        )
    }
    val chooser = Intent.createChooser(
        intent,
        context.getString(R.string.logs_share),
    ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(chooser) }
}
