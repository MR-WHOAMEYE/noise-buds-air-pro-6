package com.example.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.LruCache
import androidx.annotation.DrawableRes
import com.example.R
import com.example.ble.NoiseBleDecoder.ChargingState
import com.example.data.ComponentPresence
import com.example.data.PersistedBudsState
import com.example.data.ReadingFreshness
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Hardware slot rendered inside the circular glassmorphism battery dashboard.
 */
enum class WidgetComponentKind(
    @DrawableRes val drawableResId: Int,
    val shortLabel: String,
    val fullLabel: String
) {
    LEFT(R.drawable.img_earbud_left, "L", "LEFT"),
    RIGHT(R.drawable.img_earbud_right, "R", "RIGHT"),
    CASE(R.drawable.img_case_closed, "C", "CASE")
}

/**
 * Responsive widget layout tiers supported by [BudsBatteryWidget].
 */
enum class WidgetLayoutTier {
    COMPACT_2X1,
    WIDE_SHORT_4X1,
    WIDE_FULL_4X2
}

/**
 * Pure input specification for rendering a single circular battery ring + product icon.
 */
data class RingRenderSpec(
    val kind: WidgetComponentKind,
    val percentage: Int?,
    val isCharging: Boolean,
    val presence: ComponentPresence,
    val isStale: Boolean
) {
    fun toCacheKey(sizePx: Int): RingBitmapCacheKey = RingBitmapCacheKey(
        kind = kind,
        clampedPercent = if (presence == ComponentPresence.ABSENT) null else percentage?.coerceIn(0, 100),
        isCharging = isCharging,
        presence = presence,
        isStale = isStale,
        sizePx = sizePx
    )

    companion object {
        fun fromState(
            kind: WidgetComponentKind,
            percent: Int?,
            chargingState: ChargingState,
            presence: ComponentPresence,
            isStale: Boolean
        ): RingRenderSpec {
            val effectivePercent = if (presence == ComponentPresence.ABSENT) null else percent?.coerceIn(0, 100)
            val effectiveCharging = presence != ComponentPresence.ABSENT && chargingState == ChargingState.CHARGING
            return RingRenderSpec(
                kind = kind,
                percentage = effectivePercent,
                isCharging = effectiveCharging,
                presence = presence,
                isStale = isStale
            )
        }
    }
}

/**
 * Cache key discriminating every visual property of a rendered ring bitmap.
 */
data class RingBitmapCacheKey(
    val kind: WidgetComponentKind,
    val clampedPercent: Int?,
    val isCharging: Boolean,
    val presence: ComponentPresence,
    val isStale: Boolean,
    val sizePx: Int
)

private data class ProductAssetKey(
    @DrawableRes val drawableResId: Int,
    val maxDimensionPx: Int
)

/**
 * Pre-rendered ring bitmaps across the three responsive Glance breakpoints,
 * kept well within Android's RemoteViews Binder transaction budget.
 */
data class RenderedWidgetRingSet(
    val fullLeft: Bitmap,
    val fullRight: Bitmap,
    val fullCase: Bitmap,
    val shortLeft: Bitmap,
    val shortRight: Bitmap,
    val shortCase: Bitmap,
    val compactLeft: Bitmap,
    val compactRight: Bitmap,
    val compactCase: Bitmap
)

/**
 * Pure-Kotlin helpers + Canvas renderer for circular progress rings housing the real
 * Noise Air Buds Pro 6 PNG imagery and independent 12 o'clock charging indicators.
 */
object CircularBatteryRingRenderer {

    const val FULL_RING_SIZE_PX = 192
    const val SHORT_RING_SIZE_PX = 120
    const val COMPACT_RING_SIZE_PX = 68

    private val cacheLock = Any()
    private val productCache = LruCache<ProductAssetKey, Bitmap>(12)
    private val ringCache = LruCache<RingBitmapCacheKey, Bitmap>(36)

    /**
     * Resolves responsive widget layout tier from available Glance width and height in dp.
     */
    fun resolveLayoutTier(widthDp: Float, heightDp: Float): WidgetLayoutTier = when {
        widthDp < 200f -> WidgetLayoutTier.COMPACT_2X1
        heightDp < 105f -> WidgetLayoutTier.WIDE_SHORT_4X1
        else -> WidgetLayoutTier.WIDE_FULL_4X2
    }

    /**
     * Converts battery percentage into an accurate 0..360 degree sweep angle.
     * - null -> 0f
     * - 0% -> 0f
     * - 1% -> 3.6f
     * - 50% -> 180f
     * - 99% -> 356.4f
     * - 100% -> 360f
     */
    fun computeSweepAngle(percentage: Int?): Float {
        if (percentage == null) return 0f
        val clamped = percentage.coerceIn(0, 100)
        return when (clamped) {
            0 -> 0f
            100 -> 360f
            else -> (clamped / 100f) * 360f
        }
    }

    /**
     * Maps component state to track color, sweep gradient stops, product silhouette alpha,
     * and charging bolt fill/outline colors.
     */
    fun resolveRingColorSpec(spec: RingRenderSpec): RingColorSpec {
        val clamped = if (spec.presence == ComponentPresence.ABSENT) null else spec.percentage?.coerceIn(0, 100)

        val trackColor = if (spec.presence == ComponentPresence.ABSENT) {
            WidgetGlassPalette.TRACK_ABSENT_ARGB
        } else {
            WidgetGlassPalette.TRACK_COLOR_ARGB
        }

        val isLow = clamped != null && clamped in 1..20
        val gradientColors = when {
            spec.presence == ComponentPresence.ABSENT -> intArrayOf(
                WidgetGlassPalette.TRACK_ABSENT_ARGB,
                WidgetGlassPalette.TRACK_ABSENT_ARGB,
                WidgetGlassPalette.TRACK_ABSENT_ARGB,
                WidgetGlassPalette.TRACK_ABSENT_ARGB
            )
            !spec.isCharging && clamped == null -> intArrayOf(
                WidgetGlassPalette.TRACK_COLOR_ARGB,
                WidgetGlassPalette.TRACK_COLOR_ARGB,
                WidgetGlassPalette.TRACK_COLOR_ARGB,
                WidgetGlassPalette.TRACK_COLOR_ARGB
            )
            spec.isStale && isLow -> intArrayOf(
                WidgetGlassPalette.RING_STALE_LOW_START_ARGB,
                WidgetGlassPalette.RING_STALE_LOW_MID_ARGB,
                WidgetGlassPalette.RING_STALE_LOW_END_ARGB,
                WidgetGlassPalette.RING_STALE_LOW_START_ARGB
            )
            spec.isStale -> intArrayOf(
                WidgetGlassPalette.RING_STALE_GREEN_START_ARGB,
                WidgetGlassPalette.RING_STALE_GREEN_MID_ARGB,
                WidgetGlassPalette.RING_STALE_GREEN_END_ARGB,
                WidgetGlassPalette.RING_STALE_GREEN_START_ARGB
            )
            isLow -> intArrayOf(
                WidgetGlassPalette.RING_LOW_START_ARGB,
                WidgetGlassPalette.RING_LOW_MID_ARGB,
                WidgetGlassPalette.RING_LOW_END_ARGB,
                WidgetGlassPalette.RING_LOW_START_ARGB
            )
            else -> intArrayOf(
                WidgetGlassPalette.RING_GREEN_START_ARGB,
                WidgetGlassPalette.RING_GREEN_MID_ARGB,
                WidgetGlassPalette.RING_GREEN_END_ARGB,
                WidgetGlassPalette.RING_GREEN_START_ARGB
            )
        }

        val productAlpha = when {
            spec.presence == ComponentPresence.ABSENT -> 0.25f
            !spec.isCharging && clamped == null -> 0.44f
            spec.isStale -> 0.78f
            clamped == 0 && !spec.isCharging -> 0.72f
            else -> 0.96f
        }

        val boltFill = if (clamped == 100) {
            WidgetGlassPalette.BOLT_FILL_FULL_ARGB
        } else {
            WidgetGlassPalette.BOLT_FILL_CHARGING_ARGB
        }

        return RingColorSpec(
            trackColorArgb = trackColor,
            gradientColorsArgb = gradientColors,
            productAlpha = productAlpha,
            boltFillArgb = boltFill,
            boltOutlineArgb = WidgetGlassPalette.BOLT_OUTLINE_ARGB
        )
    }

    /**
     * Renders all 9 ring bitmaps (Left, Right, Case x Full, Short, Compact) off the main thread.
     */
    suspend fun renderWidgetSet(
        context: Context,
        state: PersistedBudsState,
        nowMillis: Long
    ): RenderedWidgetRingSet = withContext(Dispatchers.Default) {
        val leftSpec = RingRenderSpec.fromState(
            kind = WidgetComponentKind.LEFT,
            percent = state.leftPercent,
            chargingState = state.leftChargingState,
            presence = state.leftPresence,
            isStale = isComponentVisuallyStale(
                pctFreshness = state.leftFreshness(nowMillis, requireLiveSession = false),
                chargingFreshness = state.leftChargingFreshness(nowMillis, requireLiveSession = false),
                hasData = state.leftPercent != null || state.leftCharging
            )
        )
        val rightSpec = RingRenderSpec.fromState(
            kind = WidgetComponentKind.RIGHT,
            percent = state.rightPercent,
            chargingState = state.rightChargingState,
            presence = state.rightPresence,
            isStale = isComponentVisuallyStale(
                pctFreshness = state.rightFreshness(nowMillis, requireLiveSession = false),
                chargingFreshness = state.rightChargingFreshness(nowMillis, requireLiveSession = false),
                hasData = state.rightPercent != null || state.rightCharging
            )
        )
        val caseSpec = RingRenderSpec.fromState(
            kind = WidgetComponentKind.CASE,
            percent = state.casePercent,
            chargingState = state.caseChargingState,
            presence = state.casePresence,
            isStale = isComponentVisuallyStale(
                pctFreshness = state.caseFreshness(nowMillis, requireLiveSession = false),
                chargingFreshness = state.caseChargingFreshness(nowMillis, requireLiveSession = false),
                hasData = state.casePercent != null || state.caseCharging
            )
        )

        RenderedWidgetRingSet(
            fullLeft = renderRing(context, leftSpec, FULL_RING_SIZE_PX),
            fullRight = renderRing(context, rightSpec, FULL_RING_SIZE_PX),
            fullCase = renderRing(context, caseSpec, FULL_RING_SIZE_PX),
            shortLeft = renderRing(context, leftSpec, SHORT_RING_SIZE_PX),
            shortRight = renderRing(context, rightSpec, SHORT_RING_SIZE_PX),
            shortCase = renderRing(context, caseSpec, SHORT_RING_SIZE_PX),
            compactLeft = renderRing(context, leftSpec, COMPACT_RING_SIZE_PX),
            compactRight = renderRing(context, rightSpec, COMPACT_RING_SIZE_PX),
            compactCase = renderRing(context, caseSpec, COMPACT_RING_SIZE_PX)
        )
    }

    internal fun isComponentVisuallyStale(
        pctFreshness: ReadingFreshness,
        chargingFreshness: ReadingFreshness,
        hasData: Boolean
    ): Boolean {
        if (!hasData) return false
        return pctFreshness != ReadingFreshness.LIVE && chargingFreshness != ReadingFreshness.LIVE
    }

    /**
     * Renders (or returns cached) circular progress ring bitmap with real Noise product artwork
     * and optional 12 o'clock charging lightning bolt.
     */
    suspend fun renderRing(
        context: Context,
        spec: RingRenderSpec,
        sizePx: Int
    ): Bitmap = withContext(Dispatchers.Default) {
        val safeSize = sizePx.coerceIn(32, 320)
        val cacheKey = spec.toCacheKey(safeSize)
        synchronized(cacheLock) {
            ringCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return@withContext it }
        }

        val bitmap = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val colorSpec = resolveRingColorSpec(spec)

        // Symmetric vertical + horizontal margin keeps Left, Right, and Case rings aligned
        // horizontally even when only one or two components display a 12 o'clock charging bolt.
        val strokeWidth = (safeSize * 0.098f).coerceAtLeast(3f)
        val margin = strokeWidth * 1.38f
        val cx = safeSize / 2f
        val cy = safeSize / 2f
        val radius = ((safeSize / 2f) - margin).coerceAtLeast(8f)

        // 1. Frosted radial inner glow so dark gunmetal hardware contrasts clearly on dark glass
        val innerRadius = (radius - strokeWidth * 0.45f).coerceAtLeast(4f)
        val innerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx,
                cy,
                innerRadius,
                WidgetGlassPalette.INNER_GLOW_CENTER_ARGB,
                WidgetGlassPalette.INNER_GLOW_EDGE_ARGB,
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawCircle(cx, cy, innerRadius, innerGlowPaint)

        val innerRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.strokeWidth = (safeSize * 0.01f).coerceAtLeast(1f)
            color = WidgetGlassPalette.INNER_RIM_ARGB
        }
        canvas.drawCircle(cx, cy, innerRadius - innerRimPaint.strokeWidth * 0.5f, innerRimPaint)

        // 2. Translucent background track ring
        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
            strokeCap = Paint.Cap.ROUND
            color = colorSpec.trackColorArgb
        }
        canvas.drawCircle(cx, cy, radius, trackPaint)

        // 3. Battery progress sweep arc starting cleanly from 12 o'clock (-90 deg)
        val effectivePercent = if (spec.presence == ComponentPresence.ABSENT) null else spec.percentage
        val sweepAngle = computeSweepAngle(effectivePercent)
        if (sweepAngle > 0f) {
            val arcRect = RectF(cx - radius, cy - radius, cx + radius, cy + radius)
            val sweepShader = SweepGradient(
                cx,
                cy,
                colorSpec.gradientColorsArgb,
                floatArrayOf(0f, 0.45f, 0.82f, 1f)
            )
            val rotateMatrix = Matrix().apply { setRotate(-90f, cx, cy) }
            sweepShader.setLocalMatrix(rotateMatrix)

            val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                this.strokeWidth = strokeWidth
                strokeCap = Paint.Cap.ROUND
                shader = sweepShader
            }
            canvas.drawArc(arcRect, -90f, sweepAngle, false, arcPaint)
        }

        // 4. Real Noise Air Buds Pro 6 PNG inside the circular ring
        val innerDiameter = ((radius - strokeWidth * 0.65f) * 2f).coerceAtLeast(10f)
        val assetRatio = if (spec.kind == WidgetComponentKind.CASE) 0.74f else 0.84f
        val targetMaxPx = (innerDiameter * assetRatio).roundToInt().coerceAtLeast(10)
        val productBitmap = loadScaledProductBitmap(context, spec.kind.drawableResId, targetMaxPx)
        if (productBitmap != null && !productBitmap.isRecycled) {
            val productPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                alpha = (colorSpec.productAlpha * 255f).roundToInt().coerceIn(0, 255)
            }
            val left = cx - (productBitmap.width / 2f)
            val top = cy - (productBitmap.height / 2f)
            canvas.drawBitmap(productBitmap, left, top, productPaint)
        }

        // 5. Independent 12 o'clock charging lightning bolt (shown even when percentage is null)
        if (spec.isCharging) {
            drawChargingBolt(
                canvas = canvas,
                centerX = cx,
                centerY = cy - radius,
                strokeWidth = strokeWidth,
                fillArgb = colorSpec.boltFillArgb,
                outlineArgb = colorSpec.boltOutlineArgb
            )
        }

        synchronized(cacheLock) {
            ringCache.put(cacheKey, bitmap)
        }
        bitmap
    }

    private fun drawChargingBolt(
        canvas: Canvas,
        centerX: Float,
        centerY: Float,
        strokeWidth: Float,
        fillArgb: Int,
        outlineArgb: Int
    ) {
        val bh = (strokeWidth * 1.12f).coerceAtLeast(3.5f)
        val boltPath = Path().apply {
            moveTo(centerX + 0.16f * bh, centerY - 1.00f * bh)
            lineTo(centerX - 0.60f * bh, centerY + 0.10f * bh)
            lineTo(centerX - 0.04f * bh, centerY + 0.10f * bh)
            lineTo(centerX - 0.22f * bh, centerY + 1.00f * bh)
            lineTo(centerX + 0.60f * bh, centerY - 0.12f * bh)
            lineTo(centerX + 0.04f * bh, centerY - 0.12f * bh)
            close()
        }

        val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.strokeWidth = (strokeWidth * 0.42f).coerceAtLeast(2f)
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            color = outlineArgb
        }
        canvas.drawPath(boltPath, outlinePaint)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillArgb
        }
        canvas.drawPath(boltPath, fillPaint)
    }

    private fun loadScaledProductBitmap(
        context: Context,
        @DrawableRes drawableResId: Int,
        maxDimensionPx: Int
    ): Bitmap? {
        val key = ProductAssetKey(drawableResId, maxDimensionPx)
        synchronized(cacheLock) {
            productCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }
        }

        val resources = context.resources
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeResource(resources, drawableResId, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

        val sampleSize = calculateInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, maxDimensionPx)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeResource(resources, drawableResId, decodeOpts) ?: return null

        val maxSide = max(decoded.width, decoded.height).coerceAtLeast(1)
        val scale = maxDimensionPx.toFloat() / maxSide.toFloat()
        val targetW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
        val targetH = (decoded.height * scale).roundToInt().coerceAtLeast(1)

        val scaled = if (decoded.width == targetW && decoded.height == targetH) {
            decoded
        } else {
            Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                if (it !== decoded) {
                    decoded.recycle()
                }
            }
        }

        synchronized(cacheLock) {
            productCache.put(key, scaled)
        }
        return scaled
    }

    private fun calculateInSampleSize(width: Int, height: Int, reqMaxDim: Int): Int {
        var inSampleSize = 1
        while ((width / inSampleSize) > reqMaxDim * 2 && (height / inSampleSize) > reqMaxDim * 2) {
            inSampleSize *= 2
        }
        return inSampleSize
    }
}
