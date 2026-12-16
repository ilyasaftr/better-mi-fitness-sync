package com.bettermifitness.sync.util

/**
 * Storage size for the Settings local-data row: whole KB below 1 MB,
 * one-decimal MB/GB above it, decimal (1000-based) units like the
 * platform file-size formatters. [decimalSeparator] comes from the app
 * locale; the unit abbreviations stay Latin in every locale, matching
 * platform convention.
 */
object LocalDataSizeFormatter {
    private const val KB = 1_000L
    private const val MB = 1_000_000L
    private const val GB = 1_000_000_000L

    fun format(bytes: Long, decimalSeparator: Char = '.'): String {
        val safe = bytes.coerceAtLeast(0L)
        if (safe < MB) {
            val kb = (safe + KB / 2) / KB
            // 999.5 KB rounds to 1000 KB; promote instead of showing that.
            if (kb < KB) return "$kb KB"
        }
        if (safe < GB) {
            val tenths = (safe + MB / 20) / (MB / 10)
            if (tenths < 10_000L) return "${oneDecimal(tenths, decimalSeparator)} MB"
        }
        val tenths = (safe + GB / 20) / (GB / 10)
        return "${oneDecimal(tenths, decimalSeparator)} GB"
    }

    private fun oneDecimal(tenths: Long, decimalSeparator: Char): String =
        "${tenths / 10}$decimalSeparator${tenths % 10}"
}
