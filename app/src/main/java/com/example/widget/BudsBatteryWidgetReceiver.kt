package com.example.widget

import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver

/**
 * Primary 4x2 glassmorphism home screen widget receiver (resizable down to 4x1 and 2x1).
 */
class BudsBatteryWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = BudsBatteryWidget()
}

/**
 * Compact 2x1 glassmorphism home screen widget receiver (resizable up to 4x1 and 4x2).
 */
class BudsBatteryCompactWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = BudsBatteryWidget()
}
