package com.visor.rapido

import uniffi.photo_core.PhotoEntry
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

sealed class TimelineRow {
    data class MonthHeader(
        val monthKey: Long,
        val title: String,
        val count: Int
    ) : TimelineRow()

    data class PhotoCell(
        val entry: PhotoEntry,
        val flatIndex: Int
    ) : TimelineRow()
}

object TimelineBuilder {
    fun buildMonthlyRows(photos: List<PhotoEntry>): List<TimelineRow> {
        if (photos.isEmpty()) return emptyList()

        val monthFormatter = SimpleDateFormat("MMMM yyyy", Locale.getDefault())
        val cal = Calendar.getInstance()
        val rows = ArrayList<TimelineRow>(photos.size + 24)

        var currentKey = Long.MIN_VALUE
        var headerIndex = -1
        var monthCount = 0

        photos.forEachIndexed { index, entry ->
            cal.timeInMillis = entry.dateTakenMs
            val key = cal.get(Calendar.YEAR).toLong() * 100L + (cal.get(Calendar.MONTH) + 1).toLong()

            if (key != currentKey) {
                if (headerIndex >= 0) {
                    val prev = rows[headerIndex] as TimelineRow.MonthHeader
                    rows[headerIndex] = prev.copy(count = monthCount)
                }
                currentKey = key
                monthCount = 0
                val rawTitle = monthFormatter.format(Date(entry.dateTakenMs))
                val prettyTitle = rawTitle.replaceFirstChar {
                    if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString()
                }
                headerIndex = rows.size
                rows.add(TimelineRow.MonthHeader(monthKey = key, title = prettyTitle, count = 0))
            }

            monthCount++
            rows.add(TimelineRow.PhotoCell(entry = entry, flatIndex = index))
        }

        if (headerIndex >= 0) {
            val last = rows[headerIndex] as TimelineRow.MonthHeader
            rows[headerIndex] = last.copy(count = monthCount)
        }

        return rows
    }

    fun shortCategoryLabel(bucketName: String): String? {
        val lower = bucketName.lowercase()
        return when {
            lower == "camera" || lower == "cámara" || lower == "dcim" -> null
            lower.contains("whatsapp") -> "WhatsApp"
            lower.contains("screenshot") || lower.contains("captura") -> "Captura"
            lower.contains("download") || lower.contains("descarga") -> "Descarga"
            lower.contains("telegram") -> "Telegram"
            lower.contains("instagram") -> "Instagram"
            bucketName.isBlank() -> null
            else -> bucketName
        }
    }
}
