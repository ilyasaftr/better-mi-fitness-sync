package com.bettermifitness.sync.data.export

import com.bettermifitness.sync.data.localstore.LocalHealthRecord
import kotlin.math.abs
import kotlin.math.floor
import kotlin.time.Instant

/** One prepared export archive, ready for the platform share sheet. */
class LocalExportBundle(
    val fileName: String,
    val zipBytes: ByteArray,
    val recordCount: Int,
    val fileNames: List<String>,
)

/** One file inside the export archive. */
internal data class ExportFile(
    val name: String,
    val content: String,
    val rowCount: Int,
)

/** Builds one CSV file: header plus rows, RFC 4180 escaping. */
internal class CsvBuilder(
    private val name: String,
    private val headers: List<String>,
) {
    private val rows = mutableListOf<List<String>>()

    fun row(vararg cells: String) {
        require(cells.size == headers.size) { "CSV row width mismatch in $name" }
        rows += cells.toList()
    }

    fun build(): ExportFile {
        val content = buildString {
            append(headers.joinToString(",") { escapeCsvCell(it) })
            append("\r\n")
            for (row in rows) {
                append(row.joinToString(",") { escapeCsvCell(it) })
                append("\r\n")
            }
        }
        return ExportFile(name = name, content = content, rowCount = rows.size)
    }
}

/** RFC 4180: quote cells containing a comma, quote, or line break. */
internal fun escapeCsvCell(cell: String): String =
    if (cell.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
        "\"" + cell.replace("\"", "\"\"") + "\""
    } else {
        cell
    }

/**
 * Free-text cell. A leading =, +, -, @, tab, or carriage return would
 * be read as a formula by spreadsheet apps, so it is neutralized
 * with a leading apostrophe. Numeric cells never go through here.
 */
internal fun csvText(value: String?): String {
    val text = value.orEmpty()
    return if (text.firstOrNull() in listOf('=', '+', '-', '@', '\t', '\r')) "'$text" else text
}

/** ISO 8601 UTC timestamp, for example 2026-12-17T10:52:00Z. */
internal fun isoUtc(epochSeconds: Long?): String =
    if (epochSeconds == null || epochSeconds <= 0L) {
        ""
    } else {
        Instant.fromEpochSeconds(epochSeconds).toString()
    }

/** Stored timezone offset (15-minute units) as +07:00 / -05:30. */
internal fun timezoneOffset(quarterHours: Int?): String {
    if (quarterHours == null) return ""
    val totalMinutes = quarterHours * 15
    val sign = if (totalMinutes < 0) "-" else "+"
    val absolute = abs(totalMinutes)
    val hours = (absolute / 60).toString().padStart(2, '0')
    val minutes = (absolute % 60).toString().padStart(2, '0')
    return "$sign$hours:$minutes"
}

/** Plain decimal cell: whole numbers without a trailing .0. */
internal fun csvNumber(value: Double?): String = when {
    value == null || !value.isFinite() -> ""
    value == floor(value) && abs(value) < 1e15 -> value.toLong().toString()
    else -> value.toString()
}

internal fun csvNumber(value: Int?): String = value?.toString().orEmpty()

internal fun csvNumber(value: Long?): String = value?.toString().orEmpty()

internal fun csvBoolean(value: Boolean): String = if (value) "true" else "false"

/** Record provenance as a stable, readable value. */
internal fun LocalHealthRecord.csvSource(): String = source.name.lowercase()
