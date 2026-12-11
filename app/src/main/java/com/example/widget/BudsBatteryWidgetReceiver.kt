package com.example.widget

import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver

/**
 * Primary 4x1 home screen widget receiver (resizable down to 2x1).
 */
class BudsBatteryWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = BudsBatteryWidget()
}

/**
 * Dedicated 2x1 compact home screen widget receiver (resizable up to 4x1).
 */
class BudsBatteryCompactWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = BudsBatteryWidget()
}
