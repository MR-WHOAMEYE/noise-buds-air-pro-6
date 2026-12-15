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
import com.example.ble.NoiseBleDecoder
import com.example.ble.NoiseBleScannerManager
import com.example.data.BatteryRepository
import com.example.data.ComponentPresence
import com.example.data.PersistedBudsState
import com.example.data.ReadingFreshness
import com.example.data.RefreshOutcomeStatus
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
 * Observes the same [BatteryRepository] data source as the main Dashboard.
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
                    text = formatWidgetStatus(state = state, nowMillis = nowMillis, compact = true),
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
                    chargingState = state.leftChargingState,
                    presence = state.leftPresence,
                    modifier = GlanceModifier.defaultWeight()
                )
                Spacer(modifier = GlanceModifier.width(4.dp))
                CompactMetricPill(
                    label = "R",
                    percent = state.rightPercent,
                    chargingState = state.rightChargingState,
                    presence = state.rightPresence,
                    modifier = GlanceModifier.defaultWeight()
                )
                Spacer(modifier = GlanceModifier.width(4.dp))
                CompactMetricPill(
                    label = "C",
                    percent = state.casePercent,
                    chargingState = state.caseChargingState,
                    presence = state.casePresence,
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
                    text = formatWidgetStatus(state = state, nowMillis = nowMillis, compact = false),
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
                    chargingState = state.leftChargingState,
                    presence = state.leftPresence,
                    modifier = GlanceModifier.defaultWeight()
                )
                Spacer(modifier = GlanceModifier.width(6.dp))
                WideMetricCard(
                    label = "RIGHT",
                    percent = state.rightPercent,
                    chargingState = state.rightChargingState,
                    presence = state.rightPresence,
                    modifier = GlanceModifier.defaultWeight()
                )
                Spacer(modifier = GlanceModifier.width(6.dp))
                WideMetricCard(
                    label = "CASE",
                    percent = state.casePercent,
                    chargingState = state.caseChargingState,
                    presence = state.casePresence,
                    modifier = GlanceModifier.defaultWeight()
                )
            }
        }
    }

    @Composable
    private fun CompactMetricPill(
        label: String,
        percent: Int?,
        chargingState: NoiseBleDecoder.ChargingState,
        presence: ComponentPresence,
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
                text = formatPercent(percent, chargingState, presence),
                style = TextStyle(
                    color = if (percent != null && presence != ComponentPresence.ABSENT) WidgetColors.OnSurface else WidgetColors.Muted,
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
        chargingState: NoiseBleDecoder.ChargingState,
        presence: ComponentPresence,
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
                    text = formatPercent(percent, chargingState, presence),
                    style = TextStyle(
                        color = if (percent != null && presence != ComponentPresence.ABSENT) WidgetColors.OnSurface else WidgetColors.Muted,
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

    companion object {
        private val COMPACT_2X1 = DpSize(110.dp, 56.dp)
        private val WIDE_4X1 = DpSize(250.dp, 72.dp)
        private const val REFRESH_FEEDBACK_WINDOW_MS = 20_000L

        internal fun formatPercent(
            percent: Int?,
            chargingState: NoiseBleDecoder.ChargingState,
            presence: ComponentPresence = ComponentPresence.UNKNOWN
        ): String {
            if (presence == ComponentPresence.ABSENT) return "--"
            return when {
                percent != null && chargingState == NoiseBleDecoder.ChargingState.CHARGING -> "$percent%+"
                percent != null -> "$percent%"
                chargingState == NoiseBleDecoder.ChargingState.CHARGING -> "--%+"
                else -> "--"
            }
        }

        internal fun formatWidgetStatus(
            state: PersistedBudsState,
            nowMillis: Long,
            compact: Boolean
        ): String {
            val refreshAge = if (state.lastRefreshAt > 0L) (nowMillis - state.lastRefreshAt) else Long.MAX_VALUE
            val recentRefresh = refreshAge in 0L..REFRESH_FEEDBACK_WINDOW_MS
            val freshness = state.overallFreshness(nowMillis = nowMillis, requireLiveSession = false)

            if (state.lastRefreshStatus == RefreshOutcomeStatus.SCANNING && recentRefresh) {
                return "Scanning…"
            }
            if (recentRefresh) {
                when (state.lastRefreshStatus) {
                    RefreshOutcomeStatus.BLUETOOTH_OFF -> return if (compact) "BT Off" else "Bluetooth Off"
                    RefreshOutcomeStatus.PERMISSION_MISSING -> return if (compact) "No Perm" else "Permission Needed"
                    RefreshOutcomeStatus.NO_FRESH_DATA -> {
                        return if (state.hasAnyBatteryData) {
                            if (compact) "Stale" else "No fresh BLE · Stale"
                        } else {
                            if (compact) "No BLE" else "No fresh BLE"
                        }
                    }
                    RefreshOutcomeStatus.ERROR -> return if (compact) "Error" else "Scan Error"
                    else -> Unit
                }
            }

            return when (freshness) {
                ReadingFreshness.LIVE -> {
                    val time = formatCompactSyncTime(state.lastSyncedAt, nowMillis)
                    if (compact) time else "Live · $time"
                }
                ReadingFreshness.STALE -> {
                    val time = formatCompactSyncTime(state.lastSyncedAt, nowMillis)
                    if (compact) "Stale" else "Stale · $time"
                }
                ReadingFreshness.UNAVAILABLE -> if (compact) "--" else "Unavailable"
            }
        }
    }
}

/**
 * Zero-argument Glance ActionCallback that initiates a real passive BLE scan burst, records
 * whether fresh telemetry arrived from the configured earbuds MAC, and updates all active widgets.
 */
class RefreshBatteryWidgetAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        val scanner = NoiseBleScannerManager.getInstance(context)
        scanner.runQuickScanBurst(durationSeconds = 6)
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
