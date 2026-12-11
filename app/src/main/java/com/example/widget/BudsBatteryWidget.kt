package com.example.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.example.MainActivity
import com.example.R
import com.example.ble.NoiseBleScannerManager
import com.example.data.BatteryRepository
import com.example.data.PersistedBudsState
import com.example.ui.components.formatCompactSyncTime

private object WidgetColors {
    val Surface = ColorProvider(Color(0xFF000000))
    val Card = ColorProvider(Color(0xFF24262C))
    val ActionBg = ColorProvider(Color(0xFF2E3036))
    val OnSurface = ColorProvider(Color(0xFFE8E8EF))
    val Muted = ColorProvider(Color(0xFFA7A9B2))
}

/**
 * Pure-black charcoal monochrome Jetpack Glance widget supporting both 2x1 compact and 4x1 wide
 * responsive layouts with tap-to-open and tap-to-refresh passive BLE scan bursts.
 */
class BudsBatteryWidget : GlanceAppWidget() {

    override val sizeMode: SizeMode = SizeMode.Responsive(
        setOf(COMPACT_2X1, WIDE_4X1)
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val state = BatteryRepository.getInstance(context).getCurrentState()
        val nowMillis = System.currentTimeMillis()
        provideContent {
            BudsWidgetContent(state = state, nowMillis = nowMillis)
        }
    }

    @Composable
    private fun BudsWidgetContent(
        state: PersistedBudsState,
        nowMillis: Long
    ) {
        val size = LocalSize.current
        val isWide = size.width >= 210.dp

        Box(
            modifier = GlanceModifier
                .fillMaxSize()
                .background(WidgetColors.Surface)
                .cornerRadius(16.dp)
                .clickable(actionStartActivity<MainActivity>())
                .padding(horizontal = if (isWide) 12.dp else 8.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            if (isWide) {
                Wide4x1Layout(state = state, nowMillis = nowMillis)
            } else {
                Compact2x1Layout(state = state, nowMillis = nowMillis)
            }
        }
    }

    @Composable
    private fun Compact2x1Layout(
        state: PersistedBudsState,
        nowMillis: Long
    ) {
        Column(
            modifier = GlanceModifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = GlanceModifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "NOISE",
                    style = TextStyle(
                        color = WidgetColors.Muted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    modifier = GlanceModifier.defaultWeight()
                )
                Text(
                    text = formatCompactSyncTime(state.lastSyncedAt, nowMillis),
                    style = TextStyle(
                        color = WidgetColors.Muted,
                        fontSize = 9.sp
                    )
                )
                Spacer(modifier = GlanceModifier.width(4.dp))
                WidgetRefreshButton(sizeDp = 22)
            }

            Spacer(modifier = GlanceModifier.height(6.dp))

            Row(
                modifier = GlanceModifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CompactMetricPill(
                    label = "L",
                    percent = state.leftPercent,
                    charging = state.leftCharging,
                    modifier = GlanceModifier.defaultWeight()
                )
                Spacer(modifier = GlanceModifier.width(4.dp))
                CompactMetricPill(
                    label = "R",
                    percent = state.rightPercent,
                    charging = state.rightCharging,
                    modifier = GlanceModifier.defaultWeight()
                )
                Spacer(modifier = GlanceModifier.width(4.dp))
                CompactMetricPill(
                    label = "C",
                    percent = state.casePercent,
                    charging = state.caseCharging,
                    modifier = GlanceModifier.defaultWeight()
                )
            }
        }
    }

    @Composable
    private fun Wide4x1Layout(
        state: PersistedBudsState,
        nowMillis: Long
    ) {
        Column(
            modifier = GlanceModifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = GlanceModifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "NOISE BUDS",
                    style = TextStyle(
                        color = WidgetColors.OnSurface,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    modifier = GlanceModifier.defaultWeight()
                )
                Text(
                    text = if (state.lastSyncedAt > 0L) {
                        "Synced ${formatCompactSyncTime(state.lastSyncedAt, nowMillis)}"
                    } else {
                        "Tap refresh"
                    },
                    style = TextStyle(
                        color = WidgetColors.Muted,
                        fontSize = 10.sp
                    )
                )
                Spacer(modifier = GlanceModifier.width(8.dp))
                WidgetRefreshButton(sizeDp = 26)
            }

            Spacer(modifier = GlanceModifier.height(8.dp))

            Row(
                modifier = GlanceModifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                WideMetricCard(
                    label = "LEFT",
                    percent = state.leftPercent,
                    charging = state.leftCharging,
                    modifier = GlanceModifier.defaultWeight()
                )
                Spacer(modifier = GlanceModifier.width(6.dp))
                WideMetricCard(
                    label = "RIGHT",
                    percent = state.rightPercent,
                    charging = state.rightCharging,
                    modifier = GlanceModifier.defaultWeight()
                )
                Spacer(modifier = GlanceModifier.width(6.dp))
                WideMetricCard(
                    label = "CASE",
                    percent = state.casePercent,
                    charging = state.caseCharging,
                    modifier = GlanceModifier.defaultWeight()
                )
            }
        }
    }

    @Composable
    private fun CompactMetricPill(
        label: String,
        percent: Int?,
        charging: Boolean,
        modifier: GlanceModifier
    ) {
        Column(
            modifier = modifier
                .background(WidgetColors.Card)
                .cornerRadius(8.dp)
                .padding(vertical = 4.dp, horizontal = 3.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = label,
                style = TextStyle(
                    color = WidgetColors.Muted,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Medium
                )
            )
            Text(
                text = formatPercent(percent, charging),
                style = TextStyle(
                    color = WidgetColors.OnSurface,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            )
        }
    }

    @Composable
    private fun WideMetricCard(
        label: String,
        percent: Int?,
        charging: Boolean,
        modifier: GlanceModifier
    ) {
        Row(
            modifier = modifier
                .background(WidgetColors.Card)
                .cornerRadius(10.dp)
                .padding(horizontal = 8.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = GlanceModifier.defaultWeight()) {
                Text(
                    text = label,
                    style = TextStyle(
                        color = WidgetColors.Muted,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Medium
                    )
                )
                Text(
                    text = formatPercent(percent, charging),
                    style = TextStyle(
                        color = WidgetColors.OnSurface,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                )
            }
        }
    }

    @Composable
    private fun WidgetRefreshButton(sizeDp: Int) {
        Box(
            modifier = GlanceModifier
                .size(sizeDp.dp)
                .background(WidgetColors.ActionBg)
                .cornerRadius(99.dp)
                .clickable(actionRunCallback<RefreshBatteryWidgetAction>()),
            contentAlignment = Alignment.Center
        ) {
            Image(
                provider = ImageProvider(R.drawable.ic_widget_refresh),
                contentDescription = "Refresh battery",
                modifier = GlanceModifier.size((sizeDp - 8).dp)
            )
        }
    }

    private fun formatPercent(percent: Int?, charging: Boolean): String {
        val value = percent ?: return "--%"
        return if (charging) "$value%+" else "$value%"
    }

    companion object {
        private val COMPACT_2X1 = DpSize(110.dp, 56.dp)
        private val WIDE_4X1 = DpSize(250.dp, 72.dp)
    }
}

/**
 * Zero-argument Glance ActionCallback that runs a quick passive BLE scan burst and updates all
 * active Noise Buds home screen widgets. Never starts a Foreground Service from background.
 */
class RefreshBatteryWidgetAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        val scanner = NoiseBleScannerManager.getInstance(context)
        scanner.runQuickScanBurst(durationSeconds = 5)
        WidgetUpdater.refreshAll(context)
    }
}

object WidgetUpdater {
    suspend fun refreshAll(context: Context) {
        runCatching {
            BudsBatteryWidget().updateAll(context.applicationContext)
        }
    }
}
