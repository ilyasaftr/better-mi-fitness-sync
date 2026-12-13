package com.bettermifitness.sync.directble

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.core.content.FileProvider
import androidx.compose.ui.platform.LocalContext
import com.bettermifitness.sync.i18n.L10n
import java.io.File

@Composable
internal actual fun rememberDirectBleLogExportActions(): DirectBleLogExportActions {
    val context = LocalContext.current
    val pendingSaveContent = remember { mutableStateOf<String?>(null) }
    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        val content = pendingSaveContent.value
        pendingSaveContent.value = null
        if (uri == null || content == null) return@rememberLauncherForActivityResult

        val result = runCatching {
            val output = context.contentResolver.openOutputStream(uri)
                ?: error("Unable to open selected file")
            output.bufferedWriter(Charsets.UTF_8).use { it.write(content) }
        }
        val message = if (result.isSuccess) {
            L10n.text(L10n.settingsDirectLogSaved)
        } else {
            L10n.text(L10n.settingsDirectLogSaveFailed)
        }
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    return remember(context, saveLauncher) {
        object : DirectBleLogExportActions {
            override fun save(fileName: String, content: String) {
                pendingSaveContent.value = content
                saveLauncher.launch(fileName)
            }

            override fun share(fileName: String, content: String) {
                val result = runCatching {
                    val directory = File(context.cacheDir, DIRECT_LOG_CACHE_DIRECTORY)
                    check(directory.isDirectory || directory.mkdirs()) {
                        "Unable to prepare file for sharing"
                    }
                    val file = File(directory, fileName)
                    file.writeText(content, Charsets.UTF_8)
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        file,
                    )
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, file.name)
                        clipData = ClipData.newUri(context.contentResolver, file.name, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(
                        sendIntent,
                        L10n.text(L10n.settingsDirectShareLog),
                    )
                    if (context !is Activity) {
                        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(chooser)
                }
                if (result.isFailure) {
                    Toast.makeText(
                        context,
                        L10n.text(L10n.settingsDirectLogShareFailed),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }
}

private const val DIRECT_LOG_CACHE_DIRECTORY = "direct-ble-logs"
