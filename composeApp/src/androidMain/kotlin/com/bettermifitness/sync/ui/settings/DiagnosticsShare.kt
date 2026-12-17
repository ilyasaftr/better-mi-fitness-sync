package com.bettermifitness.sync.ui.settings

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File

/**
 * Shares the diagnostics bundle as a plain-text file through the
 * system share sheet. The file lives in the app cache under
 * `diagnostics/` (the only path the FileProvider exposes) and is
 * replaced on every share, so stale bundles do not pile up.
 */
fun shareDiagnostics(context: Context, text: String) {
    val dir = File(context.cacheDir, "diagnostics").apply { mkdirs() }
    dir.listFiles()?.forEach { it.delete() }
    val file = File(dir, "better-mi-fitness-sync-diagnostics.txt")
    file.writeText(text)
    val uri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        file,
    )
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "Better Mi Fitness Sync diagnostics")
        clipData = ClipData.newUri(context.contentResolver, "diagnostics", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(send, null).apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(chooser)
}
