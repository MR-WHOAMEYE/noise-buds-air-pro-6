package com.example.ui.components

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ble.NoiseBleDecoder
import com.example.data.ComponentPresence
import com.example.data.ReadingFreshness
import com.example.ui.theme.MonoSmallStyle
import com.example.ui.theme.NoiseColors
import kotlin.math.abs

/**
 * Tactile haptic utility tailored for crisp mechanical interactions on Android 12–16.
 */
object NoiseHaptics {
    fun tap(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    fun confirm(view: View) {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        view.performHapticFeedback(code)
    }

    fun toggle(view: View, checked: Boolean) {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (checked) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.TOGGLE_OFF
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(code)
    }

    fun reject(view: View) {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        view.performHapticFeedback(code)
    }
}

/**
 * Scroll-driven 3D parallax showcase using Compose graphicsLayer.
 * Translates vertical scroll offset into subtle Z-depth scale, vertical drift, and perspective tilt
 * without triggering any layout pass.
 */
@Composable
fun ParallaxHardwareRender(
    @DrawableRes drawableRes: Int,
    contentDescription: String,
    scrollOffsetPx: () -> Float,
    modifier: Modifier = Modifier,
    imageHeight: Dp = 200.dp,
    parallaxFactor: Float = 0.35f,
    maxTiltDegrees: Float = 14f,
    showStudioSpotlight: Boolean = true,
    horizontalMirror: Boolean = false
) {
    val density = LocalDensity.current.density

    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        if (showStudioSpotlight) {
            Canvas(
                modifier = Modifier
                    .size(imageHeight * 1.18f)
                    .graphicsLayer {
                        val offset = scrollOffsetPx()
                        translationY = offset * (parallaxFactor * 0.45f)
                        alpha = (1f - (abs(offset) / 900f)).coerceIn(0.3f, 1f)
                    }
            ) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xFF282B33).copy(alpha = 0.65f),
                            Color(0xFF14161B).copy(alpha = 0.28f),
                            Color.Transparent
                        ),
                        center = center,
                        radius = size.minDimension * 0.52f
                    )
                )
            }
        }

        Image(
            painter = painterResource(id = drawableRes),
            contentDescription = contentDescription,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .height(imageHeight)
                .graphicsLayer {
                    val offset = scrollOffsetPx()
                    val clampedProgress = (offset / 420f).coerceIn(-1f, 1.35f)
                    translationY = offset * parallaxFactor
                    rotationX = (clampedProgress * maxTiltDegrees).coerceIn(-maxTiltDegrees, maxTiltDegrees)
                    val depthScale = (1f - (clampedProgress * 0.08f)).coerceIn(0.86f, 1.06f)
                    scaleX = if (horizontalMirror) -depthScale else depthScale
                    scaleY = depthScale
                    alpha = (1f - (clampedProgress * 0.28f)).coerceIn(0.45f, 1f)
                    cameraDistance = 12f * density
                }
        )
    }
}

/**
 * Minimal crisp monochrome battery glyph rendered via Canvas with proportional fill.
 */
@Composable
fun MonochromeBatteryIcon(
    percentage: Int?,
    chargingState: NoiseBleDecoder.ChargingState,
    modifier: Modifier = Modifier
) {
    val fillRatio by animateFloatAsState(
        targetValue = ((percentage ?: 0).coerceIn(0, 100)) / 100f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "battery_icon_fill"
    )
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
    ) {
        if (chargingState == NoiseBleDecoder.ChargingState.CHARGING) {
            Icon(
                imageVector = Icons.Rounded.Bolt,
                contentDescription = "Charging",
                tint = onSurface,
                modifier = Modifier
                    .size(16.dp)
                    .padding(end = 2.dp)
            )
        }
        Canvas(
            modifier = Modifier
                .size(width = 28.dp, height = 14.dp)
                .semantics {
                    contentDescription = percentage?.let { "$it percent battery" } ?: "Battery unknown"
                }
        ) {
            val strokePx = 1.4.dp.toPx()
            val capWidth = 2.4.dp.toPx()
            val bodyWidth = size.width - capWidth - 1.5.dp.toPx()
            val bodyHeight = size.height

            // Battery outline
            drawRoundRect(
                color = if (percentage != null) onSurface else muted,
                topLeft = Offset(strokePx / 2f, strokePx / 2f),
                size = Size(bodyWidth - strokePx, bodyHeight - strokePx),
                cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
                style = Stroke(width = strokePx)
            )

            // Terminal cap
            val capHeight = bodyHeight * 0.44f
            drawRoundRect(
                color = if (percentage != null) onSurface else muted,
                topLeft = Offset(bodyWidth + 1.2.dp.toPx(), (bodyHeight - capHeight) / 2f),
                size = Size(capWidth, capHeight),
                cornerRadius = CornerRadius(1.2.dp.toPx(), 1.2.dp.toPx())
            )

            // Inner proportional fill
            if (percentage != null && fillRatio > 0f) {
                val inset = 2.6.dp.toPx()
                val maxInnerWidth = (bodyWidth - inset * 2f).coerceAtLeast(0f)
                val innerWidth = (maxInnerWidth * fillRatio).coerceAtLeast(2.dp.toPx())
                drawRoundRect(
                    color = onSurface,
                    topLeft = Offset(inset, inset),
                    size = Size(innerWidth, bodyHeight - inset * 2f),
                    cornerRadius = CornerRadius(1.4.dp.toPx(), 1.4.dp.toPx())
                )
            }
        }
    }
}

/**
 * Horizontal pill progress bar styled strictly in the monochrome palette.
 */
@Composable
fun MonochromeBatteryProgressBar(
    percentage: Int?,
    modifier: Modifier = Modifier,
    height: Dp = 6.dp
) {
    val animatedProgress by animateFloatAsState(
        targetValue = ((percentage ?: 0).coerceIn(0, 100)) / 100f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "battery_progress_bar"
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(CircleShape)
            .background(NoiseColors.SurfaceContainerHigh)
    ) {
        if (percentage != null && animatedProgress > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(animatedProgress)
                    .height(height)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurface)
            )
        }
    }
}

/**
 * Primary dashboard battery card for Left Bud, Right Bud, and Charging Case.
 */
@Composable
fun MonochromeBatteryCard(
    title: String,
    percentage: Int?,
    chargingState: NoiseBleDecoder.ChargingState,
    statusText: String,
    lastUpdatedText: String,
    testTagName: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val view = LocalView.current

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable {
                NoiseHaptics.tap(view)
                onClick()
            }
            .testTag(testTagName),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    MonochromeBatteryIcon(
                        percentage = percentage,
                        chargingState = chargingState
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = "Open $title details",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Text(
                    text = percentage?.let { "$it%" } ?: "--%",
                    style = MaterialTheme.typography.displayLarge,
                    color = if (percentage != null) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 5.dp)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            MonochromeBatteryProgressBar(percentage = percentage)

            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = lastUpdatedText,
                style = MonoSmallStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Signature medium-dark gray primary button (#45474D) from the Noise Buds Monochrome system.
 */
@Composable
fun NoisePrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isLoading: Boolean = false,
    testTagName: String = "primary_button"
) {
    val view = LocalView.current

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .height(54.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled) {
                NoiseHaptics.confirm(view)
                onClick()
            }
            .testTag(testTagName),
        shape = RoundedCornerShape(12.dp),
        color = if (enabled) MaterialTheme.colorScheme.primary else NoiseColors.SurfaceContainer,
        border = BorderStroke(
            width = 1.dp,
            color = if (enabled) Color(0xFF565961) else MaterialTheme.colorScheme.outline
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary
                )
                Spacer(modifier = Modifier.width(10.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = if (enabled) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}

/**
 * Monochrome pill badge displaying connection or active scan status with optional pulse.
 */
@Composable
fun StatusPillBadge(
    label: String,
    isActive: Boolean,
    isPulsing: Boolean = false,
    modifier: Modifier = Modifier
) {
    val infiniteTransition = rememberInfiniteTransition(label = "status_pulse")
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.25f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 750, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_alpha"
    )

    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(
                    when {
                        isPulsing -> MaterialTheme.colorScheme.onSurface.copy(alpha = pulseAlpha)
                        isActive -> MaterialTheme.colorScheme.onSurface
                        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                    }
                )
        )
        Spacer(modifier = Modifier.width(7.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.4.sp),
            color = if (isActive || isPulsing) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}

/**
 * Formats relative timestamps cleanly for cards and widget metadata.
 */
fun formatRelativeTimestamp(timestampMillis: Long, nowMillis: Long): String {
    if (timestampMillis <= 0L) return "Unavailable"
    val diffSec = ((nowMillis - timestampMillis) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 45 -> "Last updated just now"
        diffSec < 90 -> "Last updated 1 min ago"
        diffSec < 3600 -> "Last updated ${diffSec / 60} mins ago"
        diffSec < 7200 -> "Last updated 1 hr ago"
        diffSec < 86_400 -> "Last updated ${diffSec / 3600} hrs ago"
        else -> "Last updated ${diffSec / 86_400}d ago"
    }
}

fun formatFreshnessTimestamp(
    timestampMillis: Long,
    nowMillis: Long,
    freshness: ReadingFreshness
): String = when (freshness) {
    ReadingFreshness.UNAVAILABLE -> "Unavailable"
    ReadingFreshness.LIVE -> "Live · ${formatRelativeTimestamp(timestampMillis, nowMillis)}"
    ReadingFreshness.STALE -> "Stale · ${formatRelativeTimestamp(timestampMillis, nowMillis)}"
}

fun formatComponentTimestamp(
    percentageUpdatedAt: Long,
    chargingUpdatedAt: Long,
    nowMillis: Long,
    percentageFreshness: ReadingFreshness,
    chargingFreshness: ReadingFreshness,
    chargingState: NoiseBleDecoder.ChargingState,
    presence: ComponentPresence = ComponentPresence.UNKNOWN
): String {
    if (presence == ComponentPresence.ABSENT) return "Unavailable"
    if (percentageFreshness != ReadingFreshness.UNAVAILABLE) {
        return formatFreshnessTimestamp(percentageUpdatedAt, nowMillis, percentageFreshness)
    }
    if (chargingState == NoiseBleDecoder.ChargingState.CHARGING && chargingUpdatedAt > 0L) {
        val prefix = if (chargingFreshness == ReadingFreshness.LIVE) "Charging" else "Stale · Charging"
        return "$prefix · ${formatRelativeTimestamp(chargingUpdatedAt, nowMillis)}"
    }
    return "Unavailable"
}

fun formatCompactSyncTime(timestampMillis: Long, nowMillis: Long): String {
    if (timestampMillis <= 0L) return "--"
    val diffSec = ((nowMillis - timestampMillis) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60 -> "Just now"
        diffSec < 3600 -> "${diffSec / 60}m ago"
        diffSec < 86_400 -> "${diffSec / 3600}h ago"
        else -> "${diffSec / 86_400}d ago"
    }
}

fun formatComponentStatusLabel(
    percentage: Int?,
    chargingState: NoiseBleDecoder.ChargingState,
    freshness: ReadingFreshness,
    chargingText: String,
    notChargingText: String,
    chargingUnknownText: String,
    unavailableText: String,
    presence: ComponentPresence = ComponentPresence.UNKNOWN
): String {
    if (presence == ComponentPresence.ABSENT) return unavailableText
    if (percentage == null) {
        return if (chargingState == NoiseBleDecoder.ChargingState.CHARGING) {
            chargingText
        } else {
            unavailableText
        }
    }
    val base = when (chargingState) {
        NoiseBleDecoder.ChargingState.CHARGING -> chargingText
        NoiseBleDecoder.ChargingState.NOT_CHARGING -> notChargingText
        NoiseBleDecoder.ChargingState.UNKNOWN -> chargingUnknownText
    }
    return if (freshness == ReadingFreshness.STALE) "Stale · $base" else base
}
