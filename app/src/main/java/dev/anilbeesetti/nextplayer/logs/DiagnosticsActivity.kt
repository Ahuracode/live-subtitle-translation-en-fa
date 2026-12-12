package dev.anilbeesetti.nextplayer.logs

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.anilbeesetti.nextplayer.core.common.logs.AppLog
import dev.anilbeesetti.nextplayer.core.ui.R
import dev.anilbeesetti.nextplayer.core.ui.components.ClickablePreferenceItem
import dev.anilbeesetti.nextplayer.core.ui.components.PreferenceSwitch
import dev.anilbeesetti.nextplayer.core.ui.designsystem.NextIcons
import dev.anilbeesetti.nextplayer.core.ui.theme.NextPlayerTheme
import kotlinx.coroutines.launch

/**
 * Settings › Logs & diagnostics: the detailed logging switch, export or share of the full log
 * as one .txt file, the log viewer, and clearing the saved logs.
 */
class DiagnosticsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            NextPlayerTheme {
                DiagnosticsScreen(
                    onBack = { finish() },
                    onViewLogs = {
                        startActivity(
                            Intent(
                                this,
                                SystemLogsActivity::class.java,
                            ),
                        )
                    },
                )
            }
        }
    }
}

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
)
@Composable
private fun DiagnosticsScreen(onBack: () -> Unit, onViewLogs: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val detailed by AppLog.detailedLogging.collectAsStateWithLifecycle()
    var sizeBytes by remember { mutableStateOf<Long?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    val refreshSize: () -> Unit = {
        scope.launch { sizeBytes = FullLogExport.storedBytes(context) }
    }
    LaunchedEffect(Unit) { refreshSize() }

    val saveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        toast(
            context,
            R.string.diagnostics_preparing,
        )
        scope.launch {
            val saved = FullLogExport.saveTo(
                context,
                uri,
            )
            busy = false
            toast(
                context,
                if (saved) R.string.logs_saved else R.string.logs_save_failed,
            )
            refreshSize()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(R.string.diagnostics_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = NextIcons.ArrowBack,
                            contentDescription = stringResource(R.string.navigate_up),
                        )
                    }
                },
            )
        },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(innerPadding)
                .padding(
                    horizontal = 16.dp,
                    vertical = 16.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
        ) {
            Text(
                text = stringResource(
                    R.string.diagnostics_log_size,
                    sizeBytes?.let {
                        Formatter.formatShortFileSize(
                            context,
                            it,
                        )
                    } ?: "…",
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(
                    horizontal = 8.dp,
                    vertical = 8.dp,
                ),
            )
            PreferenceSwitch(
                title = stringResource(R.string.diagnostics_detailed_logging),
                description = stringResource(R.string.diagnostics_detailed_logging_desc),
                icon = NextIcons.BugReport,
                isChecked = detailed,
                onClick = {
                    AppLog.setDetailedLogging(
                        context,
                        !detailed,
                    )
                },
                isFirstItem = true,
            )
            ClickablePreferenceItem(
                title = stringResource(R.string.diagnostics_export_full),
                description = stringResource(R.string.diagnostics_export_full_desc),
                icon = NextIcons.FileOpen,
                enabled = !busy,
                onClick = { saveLauncher.launch(FullLogExport.fileName()) },
            )
            ClickablePreferenceItem(
                title = stringResource(R.string.diagnostics_share_full),
                description = stringResource(R.string.diagnostics_share_full_desc),
                icon = NextIcons.Share,
                enabled = !busy,
                onClick = {
                    busy = true
                    toast(
                        context,
                        R.string.diagnostics_preparing,
                    )
                    scope.launch {
                        val uri = FullLogExport.shareableUri(context)
                        busy = false
                        if (uri == null) {
                            toast(
                                context,
                                R.string.logs_save_failed,
                            )
                        } else {
                            share(
                                context,
                                uri,
                            )
                        }
                        refreshSize()
                    }
                },
            )
            ClickablePreferenceItem(
                title = stringResource(R.string.diagnostics_view_logs),
                description = stringResource(R.string.diagnostics_view_logs_desc),
                icon = NextIcons.Search,
                onClick = onViewLogs,
            )
            ClickablePreferenceItem(
                title = stringResource(R.string.logs_clear),
                description = stringResource(R.string.diagnostics_clear_desc),
                icon = NextIcons.Delete,
                enabled = !busy,
                onClick = { confirmClear = true },
                isLastItem = true,
            )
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
                            toast(
                                context,
                                R.string.diagnostics_cleared,
                            )
                            refreshSize()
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

private fun toast(context: Context, message: Int) {
    Toast.makeText(
        context,
        context.getString(message),
        Toast.LENGTH_SHORT,
    ).show()
}

private fun share(context: Context, uri: Uri) {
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
        context.getString(R.string.diagnostics_share_full),
    )
    runCatching { context.startActivity(chooser) }
}
