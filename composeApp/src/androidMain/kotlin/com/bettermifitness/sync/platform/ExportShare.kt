package com.bettermifitness.sync.platform

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.bettermifitness.sync.data.export.LocalExportBundle
import java.io.File

/**
 * Writes the export archive to the app cache and opens the system
 * share sheet. The file stays in app-private cache storage; the
 * receiving app gets a one-time read grant for this URI only.
 * Returns false when no app can take the share or writing fails.
 */
fun shareLocalExport(context: Context, bundle: LocalExportBundle, title: String): Boolean =
    try {
        val directory = File(context.cacheDir, "exports").apply { mkdirs() }
        // Only the newest export is kept in cache.
        directory.listFiles()?.forEach { it.delete() }
        val file = File(directory, bundle.fileName)
        file.writeBytes(bundle.zipBytes)
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, title))
        true
    } catch (_: Exception) {
        false
    }
