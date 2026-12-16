package com.bettermifitness.sync.platform

/** Android plain-text helpers for the Compose [Clipboard] API. */

import android.content.ClipData
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.toClipEntry

suspend fun Clipboard.setPlainText(text: String) {
    setClipEntry(ClipData.newPlainText("text", text).toClipEntry())
}

suspend fun Clipboard.getPlainText(): String? {
    val entry = getClipEntry() ?: return null
    val data = entry.clipData
    if (data.itemCount <= 0) return null
    return data.getItemAt(0)?.coerceToText(null)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
}
