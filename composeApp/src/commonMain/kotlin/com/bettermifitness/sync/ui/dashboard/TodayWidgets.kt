package com.bettermifitness.sync.ui.dashboard

/** Customizable Today widgets. Order in the stored list is display order. */
enum class TodayWidget(val key: String, val title: String) {
    BaraInsight("bara_insight", "Coach Bara insight"),
    StepsRing("steps_ring", "Steps ring"),
    Sleep("sleep", "Sleep"),
    HeartRate("heart_rate", "Heart rate"),
    RestingHeartRate("resting_heart_rate", "Resting HR"),
    Spo2("spo2", "SpO2"),
    Stress("stress", "Stress"),
    Calories("active_calories", "Active calories"),
    Distance("distance", "Distance"),
    WeekChart("week_chart", "7-day chart"),
    ;

    companion object {
        val defaults: List<TodayWidget> = entries.toList()

        fun decode(raw: String?): List<TodayWidget> {
            if (raw.isNullOrBlank()) return defaults
            val parsed = raw.split(",").mapNotNull { key ->
                entries.firstOrNull { it.key == key.trim() }
            }.distinct()
            return parsed.ifEmpty { defaults }
        }

        fun encode(widgets: List<TodayWidget>): String =
            widgets.distinct().joinToString(",") { it.key }
    }
}

data class TodayWidgetConfig(
    val visibleInOrder: List<TodayWidget> = TodayWidget.defaults,
) {
    fun isVisible(widget: TodayWidget): Boolean = widget in visibleInOrder

    fun toggled(widget: TodayWidget, visible: Boolean): TodayWidgetConfig {
        val next = if (visible) {
            if (widget in visibleInOrder) visibleInOrder else visibleInOrder + widget
        } else {
            visibleInOrder - widget
        }
        return copy(visibleInOrder = next)
    }

    fun moved(widget: TodayWidget, delta: Int): TodayWidgetConfig {
        val index = visibleInOrder.indexOf(widget)
        if (index < 0) return this
        val target = (index + delta).coerceIn(0, visibleInOrder.lastIndex)
        if (target == index) return this
        val next = visibleInOrder.toMutableList()
        next.removeAt(index)
        next.add(target, widget)
        return copy(visibleInOrder = next)
    }
}
