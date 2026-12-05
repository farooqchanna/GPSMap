package com.example.gpsmapcamera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class StampConfig(
    val style: Int = STAMP_STYLE_DUAL_BOX,
    val title: String = "",
    val address: String = "",
    val coords: String = "",
    val dateText: String = "",
    val lat: Double = 25.366589,
    val lon: Double = 68.505276,
    val time: Date = Date(),
    val fontSizeSp: Float = 14f,
    val fontColor: Int = Color.WHITE,
    val mapSizeDp: Float = 94f,
    val showAddress: Boolean = true,
    val showCoordinates: Boolean = true,
    val showDateTime: Boolean = true,
    val mapBitmap: Bitmap? = null,
    val mapAttribution: String = "",
    val badgeIcon: Bitmap? = null
) {
    companion object {
        const val STAMP_STYLE_DUAL_BOX = 0
        const val STAMP_STYLE_BOTTOM_BAND = 1
        const val STAMP_STYLE_CLASSIC_CARD = 2
    }
}

object StampRenderer {

    fun formatDate(date: Date): String {
        val zone = TimeZone.getDefault()
        val base = SimpleDateFormat("EEEE, dd/MM/yyyy hh:mm a 'GMT' XXX", Locale.ENGLISH)
        base.timeZone = zone
        return base.format(date)
    }

    fun getBadgeIconBitmap(context: Context, sizePx: Int): Bitmap {
        val safeSize = sizePx.coerceAtLeast(16)
        val bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val d = ContextCompat.getDrawable(context, R.drawable.ic_gps_camera_lens_logo)
            ?: ContextCompat.getDrawable(context, R.drawable.ic_gps_badge_logo)
        d?.setBounds(0, 0, safeSize, safeSize)
        d?.draw(c)
        return bmp
    }

    fun getTileBadgeIconBitmap(context: Context, sizePx: Int): Bitmap {
        val safeSize = sizePx.coerceAtLeast(16)
        val bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val d = ContextCompat.getDrawable(context, R.drawable.ic_gps_camera_tile_logo)
            ?: ContextCompat.getDrawable(context, R.drawable.ic_gps_camera_lens_logo)
        d?.setBounds(0, 0, safeSize, safeSize)
        d?.draw(c)
        return bmp
    }

    fun generateFallbackMapBitmap(): Bitmap {
        val size = 256
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        p.color = Color.rgb(36, 44, 38)
        c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), p)

        p.color = Color.rgb(46, 58, 48)
        c.drawRect(20f, 15f, 110f, 120f, p)
        c.drawRect(130f, 30f, 240f, 100f, p)
        c.drawRect(15f, 140f, 125f, 245f, p)
        c.drawRect(145f, 120f, 245f, 240f, p)

        p.color = Color.rgb(75, 85, 78)
        p.strokeWidth = 3f
        p.style = Paint.Style.STROKE
        c.drawLine(0f, 130f, 256f, 115f, p)
        c.drawLine(125f, 0f, 135f, 256f, p)
        p.style = Paint.Style.FILL

        return bmp
    }

    /** Draws the configured GPS stamp onto a copy of [source] (for photos). */
    fun drawStampOnBitmap(context: Context, source: Bitmap, config: StampConfig): Bitmap {
        val out = source.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        drawStampOnCanvas(context, canvas, out.width.toFloat(), out.height.toFloat(), config)
        return out
    }

    /** Creates a transparent [width]x[height] ARGB_8888 bitmap containing only the stamp overlay (for video compositing). */
    fun createTransparentStampOverlay(context: Context, width: Int, height: Int, config: StampConfig): Bitmap {
        val overlay = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(overlay)
        drawStampOnCanvas(context, canvas, width.toFloat(), height.toFloat(), config)
        return overlay
    }

    private fun drawStampOnCanvas(
        context: Context,
        canvas: Canvas,
        w: Float,
        h: Float,
        config: StampConfig
    ) {
        when (config.style) {
            StampConfig.STAMP_STYLE_BOTTOM_BAND -> {
                val s = minOf(w / 1200f, (h * 0.30f) / 345f)
                val badge = config.badgeIcon ?: getBadgeIconBitmap(context, (68f * s).toInt().coerceAtLeast(34))
                drawStyle2OnCanvas(canvas, w, h, config.copy(badgeIcon = badge))
            }
            StampConfig.STAMP_STYLE_CLASSIC_CARD -> {
                val s = minOf(w / 1024f, (h * 0.30f) / 292f)
                val badge = getTileBadgeIconBitmap(context, (26f * s).toInt().coerceAtLeast(24))
                drawStyle3OnCanvas(canvas, w, h, config.copy(badgeIcon = badge))
            }
            else -> {
                drawStyle1OnCanvas(canvas, w, h, config)
            }
        }
    }

    private fun drawStyle1OnCanvas(
        canvas: Canvas,
        w: Float,
        h: Float,
        config: StampConfig
    ) {
        // Keep exact photo proportions in portrait while preventing oversized stamps on landscape videos
        val refW = minOf(w, h * 0.78f)
        val marginX = w * 0.038f
        val marginY = h * 0.032f
        val gap = refW * 0.024f
        val baselineBottom = h - marginY

        val mapSize = refW * 0.285f
        val mapRect = RectF(marginX, baselineBottom - mapSize, marginX + mapSize, baselineBottom)

        val infoLeft = marginX + mapSize + gap
        val infoRight = w - marginX
        val infoWidth = (infoRight - infoLeft).coerceAtLeast(100f)
        val scaleRef = minOf(infoWidth, refW * 0.615f)

        val cornerRadius = refW * 0.022f
        val padX = scaleRef * 0.060f
        val padY = scaleRef * 0.052f
        val contentWidth = (infoWidth - padX * 2).coerceAtLeast(40f)

        val titleSize = scaleRef * 0.066f
        val bodySize = scaleRef * 0.043f

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = config.fontColor
            textSize = titleSize
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setShadowLayer(2f, 0f, 1f, Color.argb(120, 0, 0, 0))
        }

        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = config.fontColor
            textSize = bodySize
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setShadowLayer(2f, 0f, 1f, Color.argb(120, 0, 0, 0))
        }

        fun ellipsizeText(text: String, paint: Paint, maxW: Float): String {
            if (paint.measureText(text) <= maxW) return text
            var t = text
            while (t.isNotEmpty() && paint.measureText("$t…") > maxW) {
                t = t.dropLast(1)
            }
            return if (t.isEmpty()) "" else "$t…"
        }

        val linesToDraw = mutableListOf<Pair<String, Paint>>()
        linesToDraw.add(Pair(config.title, titlePaint))
        if (config.showAddress && config.address.isNotBlank()) {
            linesToDraw.add(Pair(config.address, bodyPaint))
        }
        if (config.showCoordinates && config.coords.isNotBlank()) {
            linesToDraw.add(Pair(config.coords, bodyPaint))
        }
        if (config.showDateTime && config.dateText.isNotBlank()) {
            linesToDraw.add(Pair(config.dateText, bodyPaint))
        }
        linesToDraw.add(Pair("Note : Captured by GPS Map Camera", bodyPaint))

        val lineSpacing = bodySize * 0.32f
        var totalTextHeight = titleSize
        for (i in 1 until linesToDraw.size) {
            totalTextHeight += lineSpacing + bodySize
        }
        val infoHeight = totalTextHeight + padY * 2
        val infoRect = RectF(infoLeft, baselineBottom - infoHeight, infoRight, baselineBottom)

        val badgeHeight = scaleRef * 0.13f
        val badgePaddingX = badgeHeight * 0.40f
        val badgeBottom = infoRect.top
        val badgeTop = badgeBottom - badgeHeight

        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = badgeHeight * 0.46f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            color = Color.WHITE
        }
        val badgeText = "GPS Map Camera"
        val badgeTextWidth = badgePaint.measureText(badgeText)
        val iconSize = badgeHeight * 0.62f
        val iconGap = badgeHeight * 0.22f
        val badgeWidth = badgePaddingX * 2 + iconSize + iconGap + badgeTextWidth
        val badgeLeft = infoRect.right - badgeWidth
        val badgeRight = infoRect.right
        val badgeRect = RectF(badgeLeft, badgeTop, badgeRight, badgeBottom)
        val badgeRadius = badgeHeight * 0.30f

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        paint.style = Paint.Style.FILL
        paint.color = Color.argb(184, 21, 23, 27)
        canvas.drawRoundRect(infoRect, cornerRadius, cornerRadius, paint)
        val badgeTabPath = Path().apply {
            addRoundRect(
                badgeRect,
                floatArrayOf(badgeRadius, badgeRadius, badgeRadius, badgeRadius, 0f, 0f, 0f, 0f),
                Path.Direction.CW
            )
        }
        canvas.drawPath(badgeTabPath, paint)

        val iconCenterX = badgeRect.left + badgePaddingX + iconSize / 2f
        val iconCenterY = badgeRect.centerY()
        val r = iconSize / 2f

        paint.color = Color.rgb(255, 184, 0)
        canvas.drawCircle(iconCenterX, iconCenterY, r, paint)
        paint.color = Color.rgb(69, 77, 96)
        canvas.drawCircle(iconCenterX, iconCenterY, r * 0.77f, paint)
        paint.color = Color.rgb(38, 42, 54)
        canvas.drawCircle(iconCenterX, iconCenterY, r * 0.58f, paint)
        paint.color = Color.rgb(17, 19, 24)
        canvas.drawCircle(iconCenterX, iconCenterY, r * 0.38f, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(iconCenterX + r * 0.22f, iconCenterY - r * 0.22f, r * 0.16f, paint)
        canvas.drawCircle(iconCenterX + r * 0.38f, iconCenterY + r * 0.10f, r * 0.08f, paint)

        val badgeTextBaseline = badgeRect.centerY() - (badgePaint.descent() + badgePaint.ascent()) / 2f
        canvas.drawText(badgeText, badgeRect.left + badgePaddingX + iconSize + iconGap, badgeTextBaseline, badgePaint)

        val mapClipPath = Path().apply {
            addRoundRect(mapRect, cornerRadius, cornerRadius, Path.Direction.CW)
        }
        canvas.save()
        canvas.clipPath(mapClipPath)
        val currentSnapshot = config.mapBitmap ?: generateFallbackMapBitmap()
        canvas.drawBitmap(currentSnapshot, null, mapRect, paint)

        drawCenterRedPin(canvas, mapRect.centerX(), mapRect.centerY(), mapSize * 0.22f)

        if (config.mapAttribution.isNotBlank() && config.mapBitmap != null) {
            paint.color = Color.WHITE
            paint.textSize = mapSize * 0.09f
            paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            paint.setShadowLayer(3f, 1f, 1f, Color.argb(180, 0, 0, 0))
            canvas.drawText(config.mapAttribution, mapRect.left + mapSize * 0.06f, mapRect.bottom - mapSize * 0.06f, paint)
            paint.clearShadowLayer()
        }
        canvas.restore()

        var currentY = infoRect.top + padY + titleSize * 0.88f
        for (i in linesToDraw.indices) {
            val (text, p) = linesToDraw[i]
            val truncated = ellipsizeText(text, p, contentWidth)
            canvas.drawText(truncated, infoRect.left + padX, currentY, p)
            if (i < linesToDraw.size - 1) {
                val nextSize = linesToDraw[i + 1].second.textSize
                currentY += nextSize + lineSpacing
            }
        }
    }

    private fun drawStyle2OnCanvas(
        c: Canvas,
        W: Float,
        H: Float,
        config: StampConfig
    ) {
        val s = minOf(W / 1200f, (H * 0.30f) / 345f)

        val bandH = 345f * s
        val bandTop = H - bandH
        c.drawRect(0f, bandTop, W, H, Paint().apply { color = 0x80000000.toInt() })

        val mapSize = 285f * s
        val mapRect = RectF(0f, bandTop, mapSize, bandTop + mapSize)
        val currentSnapshot = config.mapBitmap ?: generateFallbackMapBitmap()
        c.drawBitmap(currentSnapshot, null, mapRect, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))

        drawCenterRedPin(c, mapSize / 2f, bandTop + mapSize / 2f, 40f * s)

        if (config.mapAttribution.isNotBlank() && config.mapBitmap != null) {
            val attrPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 22f * s
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setShadowLayer(3f * s, 1f * s, 1f * s, Color.argb(180, 0, 0, 0))
            }
            c.drawText(config.mapAttribution, 12f * s, bandTop + mapSize - 12f * s, attrPaint)
        }

        val shadow = { p: TextPaint -> p.setShadowLayer(2f * s, 1f * s, 1f * s, 0x66000000) }
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = config.fontColor
            textSize = 54f * s
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            shadow(this)
        }
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = config.fontColor
            textSize = 36f * s
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            shadow(this)
        }
        val x = 307f * s
        val textW = (W - x - 20f * s).toInt().coerceAtLeast(10)
        val y = bandTop + 75f * s
        c.drawText(config.title, x, y, titlePaint)

        if (config.showAddress && config.address.isNotBlank()) {
            val layout = StaticLayout.Builder
                .obtain(config.address, 0, config.address.length, bodyPaint, textW)
                .setLineSpacing(0f, 1.1f).setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END).build()
            c.save()
            c.translate(x, bandTop + 75f * s + 12f * s)
            layout.draw(c)
            c.restore()
        }

        var detailY = bandTop + 217f * s
        if (config.showCoordinates) {
            val coordText = config.coords.ifBlank {
                "Lat ${"%.6f".format(Locale.US, config.lat)}° Long ${"%.5f".format(Locale.US, config.lon)}°"
            }
            c.drawText(coordText, x, detailY, bodyPaint)
            detailY += 45f * s
        }
        if (config.showDateTime) {
            val gmt = config.dateText.ifBlank { formatDate(config.time) }
            c.drawText(gmt, x, detailY, bodyPaint)
        }

        val bx1 = W
        val bx0 = W - 232f * s
        val by1 = bandTop
        val by0 = bandTop - 55f * s
        val path = Path().apply {
            addRoundRect(
                RectF(bx0, by0, bx1, by1),
                floatArrayOf(14f * s, 14f * s, 0f, 0f, 0f, 0f, 0f, 0f),
                Path.Direction.CW
            )
        }
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x8C000000.toInt() })
        config.badgeIcon?.let {
            c.drawBitmap(
                it,
                null,
                RectF(bx0 + 12f * s, by0 + 10f * s, bx0 + 46f * s, by0 + 44f * s),
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            )
        }
        val badgeText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 22f * s
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        c.drawText("GPS Map Camera", bx0 + 54f * s, by0 + 36f * s, badgeText)
    }

    /** Style 3: Equal-height dark card + square map + flush tile badge (exact 1024px blueprint) */
    private fun drawStyle3OnCanvas(
        canvas: Canvas,
        w: Float,
        h: Float,
        config: StampConfig
    ) {
        val s = minOf(w / 1024f, (h * 0.30f) / 292f)

        val marginX = 49f * s
        val marginBottom = 21f * s
        val gap = 21f * s
        val baselineBottom = h - marginBottom

        val mapSize = 245f * s
        val mapRect = RectF(marginX, baselineBottom - mapSize, marginX + mapSize, baselineBottom)

        val infoLeft = marginX + mapSize + gap
        val infoRight = w - marginX
        val infoWidth = (infoRight - infoLeft).coerceAtLeast(100f)
        val cornerR = 11f * s

        val padLeft = 22f * s
        val padRight = 18f * s
        val textW = (infoWidth - padLeft - padRight).toInt().coerceAtLeast(40)

        val shadow = { p: TextPaint -> p.setShadowLayer(2f * s, 1f * s, 1f * s, 0x80000000.toInt()) }
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = config.fontColor
            textSize = 43.5f * s
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            shadow(this)
        }
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = config.fontColor
            textSize = 28f * s
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            shadow(this)
        }

        val titleEllipsized = TextUtils.ellipsize(config.title, titlePaint, textW.toFloat(), TextUtils.TruncateAt.END).toString()
        val titleFm = titlePaint.fontMetrics
        val titleHeight = titleFm.descent - titleFm.ascent

        val addrLayout = if (config.showAddress && config.address.isNotBlank()) {
            StaticLayout.Builder
                .obtain(config.address, 0, config.address.length, bodyPaint, textW)
                .setLineSpacing(5f * s, 1.0f)
                .setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build()
        } else null

        val bodyFm = bodyPaint.fontMetrics
        val bodyHeight = bodyFm.descent - bodyFm.ascent
        val lineGap = 6f * s

        val coordText = if (config.showCoordinates) {
            val raw = config.coords.ifBlank {
                "Lat ${"%.6f".format(Locale.US, config.lat)}° Long ${"%.5f".format(Locale.US, config.lon)}°"
            }
            TextUtils.ellipsize(raw, bodyPaint, textW.toFloat(), TextUtils.TruncateAt.END).toString()
        } else ""

        val dateText = if (config.showDateTime) {
            val raw = config.dateText.ifBlank { formatDate(config.time) }
            TextUtils.ellipsize(raw, bodyPaint, textW.toFloat(), TextUtils.TruncateAt.END).toString()
        } else ""

        var blockHeight = titleHeight
        if (addrLayout != null) blockHeight += lineGap + addrLayout.height
        if (coordText.isNotEmpty()) blockHeight += lineGap + bodyHeight
        if (dateText.isNotEmpty()) blockHeight += lineGap + bodyHeight

        val infoHeight = maxOf(mapSize, blockHeight + 48f * s)
        val infoRect = RectF(infoLeft, baselineBottom - infoHeight, infoRight, baselineBottom)

        // Draw Info Box (square top-right corner flush under badge)
        val infoPath = Path().apply {
            addRoundRect(
                infoRect,
                floatArrayOf(cornerR, cornerR, 0f, 0f, cornerR, cornerR, cornerR, cornerR),
                Path.Direction.CW
            )
        }
        canvas.drawPath(infoPath, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xA3000000.toInt() })

        // Draw Top-Right Flush Badge ("GPS Map Camera" + square tile icon)
        val badgeH = 47f * s
        val badgePadX = 10f * s
        val iconSize = 26f * s
        val iconGap = 11f * s
        val badgeText = "GPS Map Camera"
        val badgePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 18.2f * s
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val badgeW = maxOf(204f * s, badgePadX * 2 + iconSize + iconGap + badgePaint.measureText(badgeText))
        val badgeRect = RectF(infoRight - badgeW, infoRect.top - badgeH, infoRight, infoRect.top)
        val badgeR = 9f * s
        val badgePath = Path().apply {
            addRoundRect(
                badgeRect,
                floatArrayOf(badgeR, badgeR, badgeR, badgeR, 0f, 0f, 0f, 0f),
                Path.Direction.CW
            )
        }
        canvas.drawPath(badgePath, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB50C1016.toInt() })

        config.badgeIcon?.let { icon ->
            val ix = badgeRect.left + badgePadX
            val iy = badgeRect.centerY() - iconSize / 2f
            canvas.drawBitmap(
                icon,
                null,
                RectF(ix, iy, ix + iconSize, iy + iconSize),
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            )
        }
        val badgeTextBaseline = badgeRect.centerY() - (badgePaint.descent() + badgePaint.ascent()) / 2f
        canvas.drawText(
            badgeText,
            badgeRect.left + badgePadX + iconSize + iconGap,
            badgeTextBaseline,
            badgePaint
        )

        // Draw Square Map Box
        val mapClip = Path().apply { addRoundRect(mapRect, cornerR, cornerR, Path.Direction.CW) }
        val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.save()
        canvas.clipPath(mapClip)
        val currentSnapshot = config.mapBitmap ?: generateFallbackMapBitmap()
        canvas.drawBitmap(currentSnapshot, null, mapRect, bmpPaint)

        // Blue heading/accuracy cone pointing to pin tip
        val pinCenterX = mapRect.centerX()
        val pinCenterY = mapRect.centerY()
        val pinHeight = 50f * s
        val pinTipY = pinCenterY + pinHeight * 0.40f
        val conePath = Path().apply {
            moveTo(pinCenterX, pinTipY)
            lineTo(pinCenterX + 74f * s, mapRect.bottom)
            lineTo(pinCenterX - 74f * s, mapRect.bottom)
            close()
        }
        canvas.drawPath(conePath, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x593F51B5 })

        drawCenterRedPin(canvas, pinCenterX, pinCenterY, pinHeight)

        if (config.mapAttribution.isNotBlank() && config.mapBitmap != null) {
            val attrPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 20f * s
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setShadowLayer(3f * s, 1f * s, 1f * s, Color.argb(180, 0, 0, 0))
            }
            canvas.drawText(config.mapAttribution, mapRect.left + 12f * s, mapRect.bottom - 12f * s, attrPaint)
        }
        canvas.restore()

        // Draw Info Text Lines vertically centered in Info Box
        val textX = infoLeft + padLeft
        var curTop = infoRect.top + (infoHeight - blockHeight) / 2f

        canvas.drawText(titleEllipsized, textX, curTop - titleFm.ascent, titlePaint)
        curTop += titleHeight

        if (addrLayout != null) {
            curTop += lineGap
            canvas.save()
            canvas.translate(textX, curTop)
            addrLayout.draw(canvas)
            canvas.restore()
            curTop += addrLayout.height
        }

        if (coordText.isNotEmpty()) {
            curTop += lineGap
            canvas.drawText(coordText, textX, curTop - bodyFm.ascent, bodyPaint)
            curTop += bodyHeight
        }

        if (dateText.isNotEmpty()) {
            curTop += lineGap
            canvas.drawText(dateText, textX, curTop - bodyFm.ascent, bodyPaint)
        }
    }

    private fun drawCenterRedPin(canvas: Canvas, pinCenterX: Float, pinCenterY: Float, pinHeight: Float) {
        val pinWidth = pinHeight * 0.75f
        val pinRadius = pinWidth / 2f
        val pinTipY = pinCenterY + pinHeight * 0.40f
        val headCenterY = pinTipY - pinHeight + pinRadius

        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(90, 0, 0, 0)
        }
        canvas.drawOval(
            RectF(
                pinCenterX - pinRadius * 0.7f,
                pinTipY - pinRadius * 0.15f,
                pinCenterX + pinRadius * 0.7f,
                pinTipY + pinRadius * 0.35f
            ),
            shadowPaint
        )

        val pinPath = Path().apply {
            moveTo(pinCenterX, pinTipY)
            cubicTo(
                pinCenterX + pinRadius * 0.9f, pinTipY - pinHeight * 0.35f,
                pinCenterX + pinRadius, headCenterY + pinRadius * 0.5f,
                pinCenterX + pinRadius, headCenterY
            )
            arcTo(
                RectF(pinCenterX - pinRadius, headCenterY - pinRadius, pinCenterX + pinRadius, headCenterY + pinRadius),
                0f, -180f, false
            )
            cubicTo(
                pinCenterX - pinRadius, headCenterY + pinRadius * 0.5f,
                pinCenterX - pinRadius * 0.9f, pinTipY - pinHeight * 0.35f,
                pinCenterX, pinTipY
            )
            close()
        }
        val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(234, 67, 53)
            style = Paint.Style.FILL
        }
        canvas.drawPath(pinPath, pinPaint)
        canvas.drawCircle(pinCenterX, headCenterY, pinRadius * 0.42f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
    }
}
