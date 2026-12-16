package com.example.widget

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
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
import androidx.glance.layout.ContentScale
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
import com.example.ble.NoiseBleDecoder
import com.example.ble.NoiseBleScannerManager
import com.example.data.BatteryRepository
import com.example.data.ComponentPresence
import com.example.data.PersistedBudsState
import com.example.data.ReadingFreshness
import com.example.data.RefreshOutcomeStatus
import com.example.ui.components.formatCompactSyncTime
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Premium glassmorphism Jetpack Glance widget for Noise Air Buds Pro 6.
 * Displays Left earbud, Right earbud, and Charging Case battery levels inside circular
 * progress rings housing real product imagery and independent charging indicators.
 */
class BudsBatteryWidget : GlanceAppWidget() {

    override val sizeMode: SizeMode = SizeMode.Responsive(
        setOf(COMPACT_2X1, WIDE_SHORT_4X1, WIDE_FULL_4X2)
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val state = BatteryRepository.getInstance(context).getCurrentState()
        val nowMillis = System.currentTimeMillis()
        val rings = CircularBatteryRingRenderer.renderWidgetSet(
            context = context,
            state = state,
            nowMillis = nowMillis
        )
        provideContent {
            BudsWidgetContent(
                state = state,
                nowMillis = nowMillis,
                rings = rings
            )
        }
    }

    @Composable
    private fun BudsWidgetContent(
        state: PersistedBudsState,
        nowMillis: Long,
        rings: RenderedWidgetRingSet
    ) {
        val size = LocalSize.current
        val tier = CircularBatteryRingRenderer.resolveLayoutTier(
            widthDp = size.width.value,
            heightDp = size.height.value
        )

        val backdropRes = if (tier == WidgetLayoutTier.COMPACT_2X1) {
            R.drawable.bg_widget_glass_compact
        } else {
            R.drawable.bg_widget_glass
        }
        val cornerRadiusDp = if (tier == WidgetLayoutTier.COMPACT_2X1) 18.dp else 22.dp

        Box(
            modifier = GlanceModifier
                .fillMaxSize()
                .background(ImageProvider(backdropRes))
                .cornerRadius(cornerRadiusDp)
                .clickable(actionStartActivity<MainActivity>()),
            contentAlignment = Alignment.Center
        ) {
            when (tier) {
                WidgetLayoutTier.WIDE_FULL_4X2 -> WideFull4x2Layout(
                    state = state,
                    nowMillis = nowMillis,
                    rings = rings
                )
                WidgetLayoutTier.WIDE_SHORT_4X1 -> WideShort4x1Layout(
                    state = state,
                    nowMillis = nowMillis,
                    rings = rings
                )
                WidgetLayoutTier.COMPACT_2X1 -> Compact2x1Layout(
                    state = state,
                    nowMillis = nowMillis,
                    rings = rings
                )
            }
        }
    }

    @Composable
    private fun WideFull4x2Layout(
        state: PersistedBudsState,
        nowMillis: Long,
        rings: RenderedWidgetRingSet
    ) {
        val statusLabel = formatStatusBadge(state = state, nowMillis = nowMillis, compact = false)
        val statusColor = resolveStatusColor(state = state, nowMillis = nowMillis)

        Column(
            modifier = GlanceModifier
                .fillMaxSize()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Top Header: Device name + Frosted freshness pill
            Row(
                modifier = GlanceModifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = state.deviceName.ifBlank { NoiseBleDecoder.DEFAULT_DEVICE_NAME },
                    style = TextStyle(
                        color = WidgetGlassPalette.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    maxLines = 1,
                    modifier = GlanceModifier.defaultWeight()
                )
                Spacer(modifier = GlanceModifier.width(6.dp))
                Box(
                    modifier = GlanceModifier
                        .background(ImageProvider(R.drawable.bg_widget_glass_pill))
                        .cornerRadius(99.dp)
                        .padding(horizontal = 9.dp, vertical = 2.5.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = statusLabel,
                        style = TextStyle(
                            color = statusColor,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold
                        ),
                        maxLines = 1
                    )
                }
            }

            // Center Trio: Left Earbud | Right Earbud | Charging Case
            Row(
                modifier = GlanceModifier
                    .fillMaxWidth()
                    .defaultWeight(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FullRingColumn(
                    label = "LEFT",
                    ringBitmap = rings.fullLeft,
                    ringSize = 78.dp,
                    percent = state.leftPercent,
                    chargingState = state.leftChargingState,
                    presence = state.leftPresence,
                    isStale = isComponentStale(
                        pctFreshness = state.leftFreshness(nowMillis, requireLiveSession = false),
                        chargingFreshness = state.leftChargingFreshness(nowMillis, requireLiveSession = false),
                        hasData = state.leftPercent != null || state.leftCharging
                    ),
                    contentDesc = "Left earbud ${formatPercent(state.leftPercent, state.leftChargingState, state.leftPresence)}",
                    modifier = GlanceModifier.defaultWeight()
                )
                FullRingColumn(
                    label = "RIGHT",
                    ringBitmap = rings.fullRight,
                    ringSize = 78.dp,
                    percent = state.rightPercent,
                    chargingState = state.rightChargingState,
                    presence = state.rightPresence,
                    isStale = isComponentStale(
                        pctFreshness = state.rightFreshness(nowMillis, requireLiveSession = false),
                        chargingFreshness = state.rightChargingFreshness(nowMillis, requireLiveSession = false),
                        hasData = state.rightPercent != null || state.rightCharging
                    ),
                    contentDesc = "Right earbud ${formatPercent(state.rightPercent, state.rightChargingState, state.rightPresence)}",
                    modifier = GlanceModifier.defaultWeight()
                )
                FullRingColumn(
                    label = "CASE",
                    ringBitmap = rings.fullCase,
                    ringSize = 78.dp,
                    percent = state.casePercent,
                    chargingState = state.caseChargingState,
                    presence = state.casePresence,
                    isStale = isComponentStale(
                        pctFreshness = state.caseFreshness(nowMillis, requireLiveSession = false),
                        chargingFreshness = state.caseChargingFreshness(nowMillis, requireLiveSession = false),
                        hasData = state.casePercent != null || state.caseCharging
                    ),
                    contentDesc = "Charging case ${formatPercent(state.casePercent, state.caseChargingState, state.casePresence)}",
                    modifier = GlanceModifier.defaultWeight()
                )
            }

            // Bottom Footer: Last updated summary + Isolated Refresh pill
            Row(
                modifier = GlanceModifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = formatFooterSummary(state = state, nowMillis = nowMillis),
                    style = TextStyle(
                        color = WidgetGlassPalette.TextMuted,
                        fontSize = 9.5.sp
                    ),
                    maxLines = 1,
                    modifier = GlanceModifier.defaultWeight()
                )
                Spacer(modifier = GlanceModifier.width(8.dp))
                RefreshActionPill()
            }
        }
    }

    @Composable
    private fun WideShort4x1Layout(
        state: PersistedBudsState,
        nowMillis: Long,
        rings: RenderedWidgetRingSet
    ) {
        val statusLabel = formatStatusBadge(state = state, nowMillis = nowMillis, compact = true)
        val statusColor = resolveStatusColor(state = state, nowMillis = nowMillis)

        Row(
            modifier = GlanceModifier
                .fillMaxSize()
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = GlanceModifier
                    .defaultWeight()
                    .fillMaxHeight(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ShortRingColumn(
                    ringBitmap = rings.shortLeft,
                    percent = state.leftPercent,
                    chargingState = state.leftChargingState,
                    presence = state.leftPresence,
                    isStale = isComponentStale(
                        pctFreshness = state.leftFreshness(nowMillis, requireLiveSession = false),
                        chargingFreshness = state.leftChargingFreshness(nowMillis, requireLiveSession = false),
                        hasData = state.leftPercent != null || state.leftCharging
                    ),
                    contentDesc = "Left earbud ${formatPercent(state.leftPercent, state.leftChargingState, state.leftPresence)}",
                    modifier = GlanceModifier.defaultWeight()
                )
                ShortRingColumn(
                    ringBitmap = rings.shortRight,
                    percent = state.rightPercent,
                    chargingState = state.rightChargingState,
                    presence = state.rightPresence,
                    isStale = isComponentStale(
                        pctFreshness = state.rightFreshness(nowMillis, requireLiveSession = false),
                        chargingFreshness = state.rightChargingFreshness(nowMillis, requireLiveSession = false),
                        hasData = state.rightPercent != null || state.rightCharging
                    ),
                    contentDesc = "Right earbud ${formatPercent(state.rightPercent, state.rightChargingState, state.rightPresence)}",
                    modifier = GlanceModifier.defaultWeight()
                )
                ShortRingColumn(
                    ringBitmap = rings.shortCase,
                    percent = state.casePercent,
                    chargingState = state.caseChargingState,
                    presence = state.casePresence,
                    isStale = isComponentStale(
                        pctFreshness = state.caseFreshness(nowMillis, requireLiveSession = false),
                        chargingFreshness = state.caseChargingFreshness(nowMillis, requireLiveSession = false),
                        hasData = state.casePercent != null || state.caseCharging
                    ),
                    contentDesc = "Charging case ${formatPercent(state.casePercent, state.caseChargingState, state.casePresence)}",
                    modifier = GlanceModifier.defaultWeight()
                )
            }

            Spacer(modifier = GlanceModifier.width(6.dp))

            Column(
                modifier = GlanceModifier.width(56.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = statusLabel,
                    style = TextStyle(
                        color = statusColor,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    maxLines = 1
                )
                Spacer(modifier = GlanceModifier.height(3.dp))
                CompactRefreshIconButton(sizeDp = 28)
            }
        }
    }

    @Composable
    private fun Compact2x1Layout(
        state: PersistedBudsState,
        nowMillis: Long,
        rings: RenderedWidgetRingSet
    ) {
        val statusLabel = formatStatusBadge(state = state, nowMillis = nowMillis, compact = true)
        val statusColor = resolveStatusColor(state = state, nowMillis = nowMillis)

        Column(
            modifier = GlanceModifier
                .fillMaxSize()
                .padding(horizontal = 7.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = GlanceModifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "NOISE",
                    style = TextStyle(
                        color = WidgetGlassPalette.TextSecondary,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    maxLines = 1,
                    modifier = GlanceModifier.defaultWeight()
                )
                Text(
                    text = statusLabel,
                    style = TextStyle(
                        color = statusColor,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.Medium
                    ),
                    maxLines = 1
                )
                Spacer(modifier = GlanceModifier.width(4.dp))
                CompactRefreshIconButton(sizeDp = 18)
            }

            Spacer(modifier = GlanceModifier.height(2.dp))

            Row(
                modifier = GlanceModifier
                    .fillMaxWidth()
                    .defaultWeight(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CompactRingColumn(
                    ringBitmap = rings.compactLeft,
                    percent = state.leftPercent,
                    chargingState = state.leftChargingState,
                    presence = state.leftPresence,
                    isStale = isComponentStale(
                        pctFreshness = state.leftFreshness(nowMillis, requireLiveSession = false),
                        chargingFreshness = state.leftChargingFreshness(nowMillis, requireLiveSession = false),
                        hasData = state.leftPercent != null || state.leftCharging
                    ),
                    contentDesc = "Left earbud ${formatPercent(state.leftPercent, state.leftChargingState, state.leftPresence)}",
                    modifier = GlanceModifier.defaultWeight()
                )
                CompactRingColumn(
                    ringBitmap = rings.compactRight,
                    percent = state.rightPercent,
                    chargingState = state.rightChargingState,
                    presence = state.rightPresence,
                    isStale = isComponentStale(
                        pctFreshness = state.rightFreshness(nowMillis, requireLiveSession = false),
                        chargingFreshness = state.rightChargingFreshness(nowMillis, requireLiveSession = false),
                        hasData = state.rightPercent != null || state.rightCharging
                    ),
                    contentDesc = "Right earbud ${formatPercent(state.rightPercent, state.rightChargingState, state.rightPresence)}",
                    modifier = GlanceModifier.defaultWeight()
                )
                CompactRingColumn(
                    ringBitmap = rings.compactCase,
                    percent = state.casePercent,
                    chargingState = state.caseChargingState,
                    presence = state.casePresence,
                    isStale = isComponentStale(
                        pctFreshness = state.caseFreshness(nowMillis, requireLiveSession = false),
                        chargingFreshness = state.caseChargingFreshness(nowMillis, requireLiveSession = false),
                        hasData = state.casePercent != null || state.caseCharging
                    ),
                    contentDesc = "Charging case ${formatPercent(state.casePercent, state.caseChargingState, state.casePresence)}",
                    modifier = GlanceModifier.defaultWeight()
                )
            }
        }
    }

    @Composable
    private fun FullRingColumn(
        label: String,
        ringBitmap: Bitmap,
        ringSize: Dp,
        percent: Int?,
        chargingState: NoiseBleDecoder.ChargingState,
        presence: ComponentPresence,
        isStale: Boolean,
        contentDesc: String,
        modifier: GlanceModifier
    ) {
        val percentText = formatRingPercentText(percent, chargingState, presence)
        val percentColor = resolvePercentTextColor(percent, chargingState, presence, isStale)
        val subLabel = if (presence == ComponentPresence.ABSENT) "ABSENT" else label

        Column(
            modifier = modifier,
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Image(
                provider = ImageProvider(ringBitmap),
                contentDescription = contentDesc,
                contentScale = ContentScale.Fit,
                modifier = GlanceModifier.size(ringSize)
            )
            Spacer(modifier = GlanceModifier.height(4.dp))
            Text(
                text = percentText,
                style = TextStyle(
                    color = percentColor,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold
                ),
                maxLines = 1
            )
            Text(
                text = subLabel,
                style = TextStyle(
                    color = WidgetGlassPalette.TextMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium
                ),
                maxLines = 1
            )
        }
    }

    @Composable
    private fun ShortRingColumn(
        ringBitmap: Bitmap,
        percent: Int?,
        chargingState: NoiseBleDecoder.ChargingState,
        presence: ComponentPresence,
        isStale: Boolean,
        contentDesc: String,
        modifier: GlanceModifier
    ) {
        val percentText = formatRingPercentText(percent, chargingState, presence)
        val percentColor = resolvePercentTextColor(percent, chargingState, presence, isStale)

        Column(
            modifier = modifier,
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Image(
                provider = ImageProvider(ringBitmap),
                contentDescription = contentDesc,
                contentScale = ContentScale.Fit,
                modifier = GlanceModifier.size(42.dp)
            )
            Spacer(modifier = GlanceModifier.height(1.dp))
            Text(
                text = percentText,
                style = TextStyle(
                    color = percentColor,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold
                ),
                maxLines = 1
            )
        }
    }

    @Composable
    private fun CompactRingColumn(
        ringBitmap: Bitmap,
        percent: Int?,
        chargingState: NoiseBleDecoder.ChargingState,
        presence: ComponentPresence,
        isStale: Boolean,
        contentDesc: String,
        modifier: GlanceModifier
    ) {
        val percentText = formatRingPercentText(percent, chargingState, presence)
        val percentColor = resolvePercentTextColor(percent, chargingState, presence, isStale)

        Column(
            modifier = modifier,
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Image(
                provider = ImageProvider(ringBitmap),
                contentDescription = contentDesc,
                contentScale = ContentScale.Fit,
                modifier = GlanceModifier.size(20.dp)
            )
            Spacer(modifier = GlanceModifier.height(1.dp))
            Text(
                text = percentText,
                style = TextStyle(
                    color = percentColor,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold
                ),
                maxLines = 1
            )
        }
    }

    @Composable
    private fun RefreshActionPill() {
        Box(
            modifier = GlanceModifier
                .background(ImageProvider(R.drawable.bg_widget_glass_pill))
                .cornerRadius(99.dp)
                .clickable(actionRunCallback<RefreshBatteryWidgetAction>())
                .padding(horizontal = 9.dp, vertical = 3.5.dp),
            contentAlignment = Alignment.Center
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(
                    provider = ImageProvider(R.drawable.ic_widget_refresh),
                    contentDescription = "Refresh battery",
                    modifier = GlanceModifier.size(12.dp)
                )
                Spacer(modifier = GlanceModifier.width(4.dp))
                Text(
                    text = "Refresh",
                    style = TextStyle(
                        color = WidgetGlassPalette.TextPrimary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    maxLines = 1
                )
            }
        }
    }

    @Composable
    private fun CompactRefreshIconButton(sizeDp: Int) {
        Box(
            modifier = GlanceModifier
                .size(sizeDp.dp)
                .background(ImageProvider(R.drawable.bg_widget_glass_pill))
                .cornerRadius(99.dp)
                .clickable(actionRunCallback<RefreshBatteryWidgetAction>()),
            contentAlignment = Alignment.Center
        ) {
            Image(
                provider = ImageProvider(R.drawable.ic_widget_refresh),
                contentDescription = "Refresh battery",
                modifier = GlanceModifier.size(((sizeDp * 0.56f).toInt()).coerceAtLeast(10).dp)
            )
        }
    }

    private fun resolvePercentTextColor(
        percent: Int?,
        chargingState: NoiseBleDecoder.ChargingState,
        presence: ComponentPresence,
        isStale: Boolean
    ): ColorProvider {
        if (presence == ComponentPresence.ABSENT) return WidgetGlassPalette.TextMuted
        if (percent == null && chargingState != NoiseBleDecoder.ChargingState.CHARGING) {
            return WidgetGlassPalette.TextMuted
        }
        return when {
            isStale -> WidgetGlassPalette.TextSecondary
            percent != null && percent in 1..20 -> WidgetGlassPalette.TextLowBattery
            else -> WidgetGlassPalette.TextPrimary
        }
    }

    private fun resolveStatusColor(state: PersistedBudsState, nowMillis: Long): ColorProvider {
        val refreshAge = if (state.lastRefreshAt > 0L) (nowMillis - state.lastRefreshAt) else Long.MAX_VALUE
        val recentRefresh = refreshAge in 0L..REFRESH_FEEDBACK_WINDOW_MS
        if (state.lastRefreshStatus == RefreshOutcomeStatus.SCANNING && recentRefresh) {
            return WidgetGlassPalette.TextCharging
        }
        if (recentRefresh) {
            when (state.lastRefreshStatus) {
                RefreshOutcomeStatus.BLUETOOTH_OFF,
                RefreshOutcomeStatus.PERMISSION_MISSING,
                RefreshOutcomeStatus.ERROR -> return WidgetGlassPalette.TextWarning
                RefreshOutcomeStatus.NO_FRESH_DATA -> return WidgetGlassPalette.TextLowBattery
                else -> Unit
            }
        }
        return when (state.overallFreshness(nowMillis = nowMillis, requireLiveSession = false)) {
            ReadingFreshness.LIVE -> WidgetGlassPalette.StatusLive
            ReadingFreshness.STALE -> WidgetGlassPalette.TextLowBattery
            ReadingFreshness.UNAVAILABLE -> WidgetGlassPalette.TextMuted
        }
    }

    private fun isComponentStale(
        pctFreshness: ReadingFreshness,
        chargingFreshness: ReadingFreshness,
        hasData: Boolean
    ): Boolean = CircularBatteryRingRenderer.isComponentVisuallyStale(
        pctFreshness = pctFreshness,
        chargingFreshness = chargingFreshness,
        hasData = hasData
    )

    companion object {
        private val COMPACT_2X1 = DpSize(110.dp, 56.dp)
        private val WIDE_SHORT_4X1 = DpSize(250.dp, 72.dp)
        private val WIDE_FULL_4X2 = DpSize(250.dp, 168.dp)
        private const val REFRESH_FEEDBACK_WINDOW_MS = 20_000L

        /**
         * Preserved compact percentage text helper (also verified by BlePipelineVerificationTest).
         */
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

        /**
         * Clean percentage readout below each circular ring. The charging state is already shown
         * visually by the 12 o'clock lightning bolt on the ring, keeping the percentage number bold
         * and free of clutter (matching the reference visual hierarchy).
         */
        internal fun formatRingPercentText(
            percent: Int?,
            chargingState: NoiseBleDecoder.ChargingState,
            presence: ComponentPresence = ComponentPresence.UNKNOWN
        ): String {
            if (presence == ComponentPresence.ABSENT) return "--"
            return when {
                percent != null -> "${percent.coerceIn(0, 100)}%"
                chargingState == NoiseBleDecoder.ChargingState.CHARGING -> "--%"
                else -> "--"
            }
        }

        internal fun formatStatusBadge(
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
                    RefreshOutcomeStatus.PERMISSION_MISSING -> return if (compact) "No Perm" else "Permission"
                    RefreshOutcomeStatus.NO_FRESH_DATA -> {
                        return if (state.hasAnyTelemetryActivity) "Stale" else if (compact) "No BLE" else "No fresh BLE"
                    }
                    RefreshOutcomeStatus.ERROR -> return "Error"
                    else -> Unit
                }
            }

            return when (freshness) {
                ReadingFreshness.LIVE -> "Live"
                ReadingFreshness.STALE -> "Stale"
                ReadingFreshness.UNAVAILABLE -> if (compact) "--" else "Unavailable"
            }
        }

        internal fun formatFooterSummary(
            state: PersistedBudsState,
            nowMillis: Long
        ): String {
            val refreshAge = if (state.lastRefreshAt > 0L) (nowMillis - state.lastRefreshAt) else Long.MAX_VALUE
            val recentRefresh = refreshAge in 0L..REFRESH_FEEDBACK_WINDOW_MS
            if (state.lastRefreshStatus == RefreshOutcomeStatus.SCANNING && recentRefresh) {
                return "Scanning nearby BLE 0x4351…"
            }
            if (recentRefresh) {
                when (state.lastRefreshStatus) {
                    RefreshOutcomeStatus.BLUETOOTH_OFF -> return "Enable Bluetooth to refresh"
                    RefreshOutcomeStatus.PERMISSION_MISSING -> return "Grant Bluetooth permission in app"
                    RefreshOutcomeStatus.ERROR -> return "Scan failed · Tap Refresh"
                    RefreshOutcomeStatus.NO_FRESH_DATA -> {
                        return if (state.lastSyncedAt > 0L) {
                            "Last seen ${formatCompactSyncTime(state.lastSyncedAt, nowMillis)}"
                        } else {
                            "Open case lid and tap Refresh"
                        }
                    }
                    else -> Unit
                }
            }
            return if (state.lastSyncedAt > 0L) {
                val time = formatCompactSyncTime(state.lastSyncedAt, nowMillis)
                if (time == "Just now") "Updated just now" else "Updated $time"
            } else {
                "Open case lid and tap Refresh"
            }
        }

        /**
         * Preserved status summary helper (verified by BlePipelineVerificationTest).
         */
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
 * Zero-argument Glance ActionCallback that initiates a guarded passive BLE scan burst, records
 * whether fresh telemetry arrived from the configured earbuds MAC, and refreshes all active widgets.
 */
class RefreshBatteryWidgetAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        if (!tryAcquireRefresh()) return
        try {
            val scanner = NoiseBleScannerManager.getInstance(context)
            scanner.runQuickScanBurst(durationSeconds = 6)
            WidgetUpdater.refreshAll(context)
        } finally {
            releaseRefresh()
        }
    }

    companion object {
        private val refreshInFlight = AtomicBoolean(false)

        internal fun tryAcquireRefresh(): Boolean = refreshInFlight.compareAndSet(false, true)

        internal fun releaseRefresh() {
            refreshInFlight.set(false)
        }
    }
}

object WidgetUpdater {
    suspend fun refreshAll(context: Context) {
        runCatching {
            BudsBatteryWidget().updateAll(context.applicationContext)
        }
    }
}
