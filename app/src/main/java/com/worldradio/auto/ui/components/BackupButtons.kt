package com.worldradio.auto.ui.components

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.worldradio.auto.ui.theme.ElectricEmerald
import com.worldradio.auto.ui.theme.TextHighEmphasis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BackupLaunchers(
    val launchExport: () -> Unit,
    val launchImport: () -> Unit
)

@Composable
fun rememberStationBackupLaunchers(
    onExportJson: suspend () -> String,
    onImportJson: suspend (String) -> Result<Int>,
    onAfterImport: () -> Unit = {}
): BackupLaunchers {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = runCatching {
                val json = onExportJson()
                writeTextToUri(context, uri, json)
            }
            val message = if (result.isSuccess) {
                "Backup exported"
            } else {
                "Export failed: ${result.exceptionOrNull()?.message ?: "Unknown error"}"
            }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = runCatching {
                val json = readTextFromUri(context, uri)
                onImportJson(json).getOrThrow()
            }
            result.onSuccess { count ->
                onAfterImport()
                val msg = if (count == 0) {
                    "Backup had no stations to import"
                } else {
                    "Imported $count stations"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }.onFailure { error ->
                Toast.makeText(
                    context,
                    "Import failed: ${error.message ?: "Invalid file"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    return BackupLaunchers(
        launchExport = {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
            exportLauncher.launch("world-radio-backup-$stamp.json")
        },
        launchImport = {
            importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream", "*/*"))
        }
    )
}

@Composable
fun StationBackupButtons(
    launchers: BackupLaunchers,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(
            onClick = launchers.launchExport,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = ElectricEmerald)
        ) {
            Icon(
                imageVector = Icons.Default.Upload,
                contentDescription = null,
                modifier = Modifier.size(16.dp).padding(end = 4.dp)
            )
            Text("Export", fontSize = 12.sp)
        }

        OutlinedButton(
            onClick = launchers.launchImport,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = TextHighEmphasis)
        ) {
            Icon(
                imageVector = Icons.Default.Download,
                contentDescription = null,
                modifier = Modifier.size(16.dp).padding(end = 4.dp)
            )
            Text("Import", fontSize = 12.sp)
        }
    }
}

private suspend fun writeTextToUri(context: Context, uri: Uri, text: String) = withContext(Dispatchers.IO) {
    val stream = context.contentResolver.openOutputStream(uri)
        ?: throw IllegalStateException("Could not open file for writing")
    stream.bufferedWriter(Charsets.UTF_8).use { writer ->
        writer.write(text)
    }
}

private suspend fun readTextFromUri(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
    val stream = context.contentResolver.openInputStream(uri)
        ?: throw IllegalStateException("Could not open selected file")
    stream.bufferedReader(Charsets.UTF_8).use { reader ->
        reader.readText()
    }
}
