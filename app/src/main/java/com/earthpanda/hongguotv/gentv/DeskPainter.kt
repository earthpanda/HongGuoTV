package com.earthpanda.hongguotv.gentv

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import kotlin.math.max
import kotlin.math.min

/**
 * Paints desk art in the app's "lacquer theatre" look: ink-burgundy grounds, a vermilion glow,
 * ivory type and sugar-gold accents. Posters stay the hero; everything else frames them.
 */
internal object DeskPainter {
    private const val INK = 0xFF14070A.toInt()
    private const val INK_DEEP = 0xFF0C0305.toInt()
    private const val LACQUER = 0xFF3D0F19.toInt()
    private const val RED = 0xFFF2263B.toInt()
    private const val IVORY = 0xFFFFF4E8.toInt()
    private const val GOLD_LIGHT = 0xFFF7E0B4.toInt()
    private const val GOLD = 0xFFE6BE82.toInt()
    private const val GOLD_DEEP = 0xFFB98650.toInt()

    private val bold: Typeface = Typeface.create("sans-serif", Typeface.BOLD)
    private val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val condensed: Typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD_ITALIC)

    /** 480 × 600. The host darkens the top and writes title, subtitle and progress there. */
    fun lead(poster: Bitmap): Bitmap = canvas(480, 600) { c, w, h ->
        c.drawColor(INK)
        drawCover(c, poster, RectF(0f, 0f, w, h), alignY = 1f)
        // Posters bake their own title near the top; sink it so the host's caption reads cleanly.
        c.drawRect(0f, 0f, w, h * 0.56f, vertical(0f, h * 0.56f, intArrayOf(alpha(INK_DEEP, 0.94f), alpha(INK_DEEP, 0.7f), alpha(INK_DEEP, 0.25f), 0)))
        c.drawRect(0f, h * 0.72f, w, h, vertical(h * 0.72f, h, intArrayOf(0, alpha(INK_DEEP, 0.55f))))
    }

    /** 480 × 300. Three posters fanned into the glow, with the call to action on the left. */
    fun shuffle(posters: List<Bitmap>): Bitmap = canvas(480, 300) { c, w, h ->
        c.drawRect(0f, 0f, w, h, linear(0f, 0f, w, h, intArrayOf(LACQUER, INK, INK_DEEP)))
        glow(c, w * 0.74f, h * 0.55f, 230f, 0.42f)
        val cardH = 206f
        val cardW = cardH * 0.7f
        // Back-left, back-right, then the front card; the right one runs off the edge on purpose.
        val slots = listOf(Triple(326f, -10f, 0.7f), Triple(446f, 9f, 0.78f), Triple(386f, -1f, 1f))
        posters.take(3).let { list -> if (list.size < 3) list + List(3 - list.size) { null } else list }
            .zip(slots).sortedBy { it.second.third }
            .forEach { (poster, slot) ->
                val (cx, angle, light) = slot
                c.save()
                c.rotate(angle, cx, h * 0.56f)
                val rect = RectF(cx - cardW / 2, h * 0.56f - cardH / 2, cx + cardW / 2, h * 0.56f + cardH / 2)
                shadow(c, rect, 14f)
                if (poster != null) roundedCover(c, poster, rect, 14f) else c.drawRoundRect(rect, 14f, 14f, fill(LACQUER))
                if (light < 1f) c.drawRoundRect(rect, 14f, 14f, fill(alpha(INK_DEEP, 1f - light)))
                c.drawRoundRect(rect, 14f, 14f, stroke(alpha(IVORY, 0.16f), 1.5f))
                c.restore()
            }
        // Fade the fan into the text side.
        c.drawRect(0f, 0f, 268f, h, horizontal(0f, 268f, intArrayOf(alpha(INK, 0.96f), alpha(INK, 0.88f), 0)))

        val title = text(58f, IVORY, bold).apply { letterSpacing = 0.04f }
        c.drawText("随心看", 32f, 132f, title)
        c.drawText("打开就播 · 上下换剧", 34f, 174f, text(21f, alpha(IVORY, 0.66f), medium))
        val pill = RectF(34f, 204f, 178f, 248f)
        c.drawRoundRect(pill, 22f, 22f, fill(RED))
        val play = Path().apply { moveTo(56f, 215f); lineTo(73f, 226f); lineTo(56f, 237f); close() }
        c.drawPath(play, fill(IVORY).apply { strokeJoin = Paint.Join.ROUND; strokeWidth = 4f; style = Paint.Style.FILL_AND_STROKE })
        c.drawText("一键开播", 84f, 234f, text(21f, IVORY, bold))
    }

    /** 480 × 300, cover only: the host shows no caption, so label, title and heat are part of the art. */
    fun feature(poster: Bitmap, label: String, title: String, heat: String): Bitmap = canvas(480, 300) { c, w, h ->
        c.drawBitmap(blurred(poster, w.toInt(), h.toInt()), 0f, 0f, null)
        c.drawRect(0f, 0f, w, h, horizontal(0f, w, intArrayOf(alpha(INK_DEEP, 0.55f), alpha(INK, 0.82f), alpha(INK_DEEP, 0.92f))))
        glow(c, 120f, h / 2, 170f, 0.30f)
        val cover = RectF(26f, 24f, 26f + 252f * 0.7f, 276f)
        shadow(c, cover, 14f)
        roundedCover(c, poster, cover, 14f)
        c.drawRoundRect(cover, 14f, 14f, stroke(alpha(IVORY, 0.18f), 1.5f))

        val left = cover.right + 26f
        val width = (w - left - 22f).toInt()
        val labelPaint = text(19f, GOLD, bold).apply { letterSpacing = 0.1f }
        val titleLayout = layout(title, text(36f, IVORY, bold), width, maxLines = 3)
        val heatPaint = text(21f, alpha(IVORY, 0.75f), medium)
        val block = 24f + titleLayout.height + (if (heat.isBlank()) 0f else 40f)
        var y = (h - block) / 2
        c.drawText(TextUtils.ellipsize(label, labelPaint, width.toFloat(), TextUtils.TruncateAt.END).toString(), left, y + 17f, labelPaint)
        y += 30f
        c.save(); c.translate(left, y); titleLayout.draw(c); c.restore()
        y += titleLayout.height + 18f
        if (heat.isNotBlank()) {
            heatBars(c, left, y + 2f)
            c.drawText(TextUtils.ellipsize(heat, heatPaint, width - 24f, TextUtils.TruncateAt.END).toString(), left + 24f, y + 17f, heatPaint)
        }
    }

    /** 320 × 200 list thumbnail: rank numeral in sugar-gold, poster fading in from the right. */
    fun ranked(poster: Bitmap, rank: Int): Bitmap = canvas(320, 200) { c, w, h ->
        c.drawColor(INK)
        val posterLeft = 112f
        drawCover(c, poster, RectF(posterLeft, 0f, w, h), alignY = 0.38f)
        c.drawRect(posterLeft, 0f, posterLeft + 90f, h, horizontal(posterLeft, posterLeft + 90f, intArrayOf(INK, alpha(INK, 0f))))
        glow(c, 60f, h * 0.62f, 120f, if (rank <= 3) 0.42f else 0.22f)
        val digits = rank.coerceIn(1, 99).toString()
        val size = if (digits.length == 1) 176f else 128f
        val paint = text(size, GOLD, condensed).apply {
            shader = LinearGradient(0f, h * 0.2f, 0f, h, intArrayOf(GOLD_LIGHT, GOLD, GOLD_DEEP), null, Shader.TileMode.CLAMP)
            setShadowLayer(18f, 0f, 6f, alpha(INK_DEEP, 0.85f))
        }
        val x = (posterLeft + 6f - paint.measureText(digits)) / 2 + 6f
        c.drawText(digits, max(4f, x), h * 0.86f, paint)
    }

    /** 320 × 200 list thumbnail for a series in progress. */
    fun resume(poster: Bitmap, fraction: Float): Bitmap = canvas(320, 200) { c, w, h ->
        drawCover(c, poster, RectF(0f, 0f, w, h), alignY = 0.38f)
        c.drawRect(0f, h * 0.45f, w, h, vertical(h * 0.45f, h, intArrayOf(0, alpha(INK_DEEP, 0.8f))))
        c.drawCircle(w / 2, h * 0.46f, 34f, fill(alpha(IVORY, 0.92f)).apply { setShadowLayer(16f, 0f, 4f, alpha(INK_DEEP, 0.6f)) })
        val play = Path().apply { moveTo(w / 2 - 9f, h * 0.46f - 15f); lineTo(w / 2 + 16f, h * 0.46f); lineTo(w / 2 - 9f, h * 0.46f + 15f); close() }
        c.drawPath(play, fill(RED).apply { style = Paint.Style.FILL_AND_STROKE; strokeWidth = 5f; strokeJoin = Paint.Join.ROUND })
        val track = RectF(18f, h - 24f, w - 18f, h - 14f)
        c.drawRoundRect(track, 5f, 5f, fill(alpha(IVORY, 0.28f)))
        val done = RectF(track.left, track.top, track.left + track.width() * fraction.coerceIn(0.04f, 1f), track.bottom)
        c.drawRoundRect(done, 5f, 5f, fill(RED))
    }

    /**
     * 480 × 300 for the media_row fallback; the host captions it, so no text is baked in. Row cards are wider
     * than 16:10 and the host centre-crops them, so everything that matters stays in the middle 70% of the height.
     */
    fun poster(poster: Bitmap, rank: Int?): Bitmap = canvas(480, 300) { c, w, h ->
        c.drawBitmap(blurred(poster, w.toInt(), h.toInt()), 0f, 0f, null)
        c.drawRect(0f, 0f, w, h, fill(alpha(INK_DEEP, 0.6f)))
        val ph = 196f
        val pw = ph * 0.7f
        val centerX = if (rank == null) w / 2 else w * 0.58f
        glow(c, centerX, h / 2, 190f, 0.28f)
        val rect = RectF(centerX - pw / 2, (h - ph) / 2, centerX + pw / 2, (h + ph) / 2)
        shadow(c, rect, 12f)
        roundedCover(c, poster, rect, 12f)
        c.drawRoundRect(rect, 12f, 12f, stroke(alpha(IVORY, 0.18f), 1.5f))
        if (rank != null) {
            val digits = rank.toString()
            val paint = text(if (digits.length == 1) 150f else 112f, GOLD, condensed).apply {
                shader = LinearGradient(0f, rect.top, 0f, rect.bottom, intArrayOf(GOLD_LIGHT, GOLD, GOLD_DEEP), null, Shader.TileMode.CLAMP)
                setShadowLayer(18f, 0f, 6f, alpha(INK_DEEP, 0.9f))
            }
            c.drawText(digits, rect.left - 16f - paint.measureText(digits), rect.bottom - 6f, paint)
        }
    }

    /**
     * 480 × 270; the host scales it to the screen. It is a blur anyway, and GenTV gives backgrounds two seconds
     * on a shared two-thread decoder, so small keeps it on time. Dark enough that the dock stays readable.
     */
    fun backdrop(poster: Bitmap): Bitmap = canvas(480, 270) { c, w, h ->
        c.drawBitmap(blurred(poster, w.toInt(), h.toInt(), tiny = 14), 0f, 0f, null)
        c.drawRect(0f, 0f, w, h, fill(alpha(INK_DEEP, 0.66f)))
        glow(c, w * 0.3f, h * 0.42f, w * 0.55f, 0.22f)
        c.drawRect(0f, h * 0.5f, w, h, vertical(h * 0.5f, h, intArrayOf(0, alpha(INK_DEEP, 0.72f))))
        val vignette = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(w / 2, h / 2, w * 0.72f, intArrayOf(0, 0, alpha(INK_DEEP, 0.7f)), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        }
        c.drawRect(0f, 0f, w, h, vignette)
    }

    /** 320 × 320 white glyph on transparent; the host tints it. */
    fun glyph(kind: GlyphKind): Bitmap = canvas(320, 320, transparent = true) { c, _, _ ->
        val line = stroke(Color.WHITE, 22f).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        when (kind) {
            GlyphKind.PLAY -> {
                c.drawCircle(160f, 160f, 118f, line)
                val p = Path().apply { moveTo(130f, 108f); lineTo(212f, 160f); lineTo(130f, 212f); close() }
                c.drawPath(p, fill(Color.WHITE).apply { style = Paint.Style.FILL_AND_STROKE; strokeWidth = 16f; strokeJoin = Paint.Join.ROUND })
            }
            GlyphKind.HISTORY -> {
                c.drawArc(RectF(42f, 42f, 278f, 278f), 200f, 300f, false, line)
                val head = Path().apply { moveTo(38f, 96f); lineTo(50f, 160f); lineTo(108f, 132f) }
                c.drawPath(head, line)
                val hands = Path().apply { moveTo(160f, 100f); lineTo(160f, 166f); lineTo(206f, 196f) }
                c.drawPath(hands, line)
            }
            GlyphKind.FLAME -> {
                val outer = Path().apply {
                    moveTo(160f, 36f)
                    cubicTo(178f, 96f, 250f, 128f, 250f, 204f)
                    cubicTo(250f, 254f, 210f, 290f, 160f, 290f)
                    cubicTo(110f, 290f, 70f, 254f, 70f, 204f)
                    cubicTo(70f, 160f, 96f, 140f, 112f, 112f)
                    cubicTo(118f, 140f, 130f, 152f, 142f, 158f)
                    cubicTo(140f, 112f, 148f, 72f, 160f, 36f)
                    close()
                }
                c.drawPath(outer, line)
                val inner = Path().apply {
                    moveTo(160f, 190f)
                    cubicTo(176f, 214f, 196f, 226f, 196f, 248f)
                    cubicTo(196f, 266f, 180f, 278f, 160f, 278f)
                    cubicTo(140f, 278f, 124f, 266f, 124f, 248f)
                    cubicTo(124f, 226f, 146f, 214f, 160f, 190f)
                    close()
                }
                c.drawPath(inner, fill(Color.WHITE))
            }
        }
    }

    // ---- helpers ----

    private inline fun canvas(width: Int, height: Int, transparent: Boolean = false, draw: (Canvas, Float, Float) -> Unit): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val c = Canvas(bitmap)
        if (!transparent) c.drawColor(INK)
        draw(c, width.toFloat(), height.toFloat())
        return bitmap
    }

    /** Centre-crop horizontally, place vertically by [alignY] (0 top, 1 bottom). */
    private fun drawCover(c: Canvas, image: Bitmap, dst: RectF, alignY: Float) {
        val scale = max(dst.width() / image.width, dst.height() / image.height)
        val sw = dst.width() / scale
        val sh = dst.height() / scale
        val sx = (image.width - sw) / 2
        val sy = (image.height - sh) * alignY
        c.drawBitmap(image, Rect(sx.toInt(), sy.toInt(), (sx + sw).toInt(), (sy + sh).toInt()), dst, Paint(Paint.FILTER_BITMAP_FLAG))
    }

    private fun roundedCover(c: Canvas, image: Bitmap, dst: RectF, radius: Float) {
        val scale = max(dst.width() / image.width, dst.height() / image.height)
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dst.left + (dst.width() - image.width * scale) / 2, dst.top + (dst.height() - image.height * scale) / 2)
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(matrix) }
        }
        c.drawRoundRect(dst, radius, radius, paint)
    }

    /** Down-then-up sampling: cheap, smooth enough for a backdrop, and free of RenderScript. */
    private fun blurred(image: Bitmap, width: Int, height: Int, tiny: Int = 18): Bitmap {
        val scale = max(width.toFloat() / image.width, height.toFloat() / image.height)
        val cropW = (width / scale).toInt().coerceAtMost(image.width)
        val cropH = (height / scale).toInt().coerceAtMost(image.height)
        val crop = Bitmap.createBitmap(image, (image.width - cropW) / 2, (image.height - cropH) / 2, cropW, cropH)
        val smallW = tiny.coerceAtLeast(4)
        val smallH = max(4, smallW * height / width)
        val small = Bitmap.createScaledBitmap(crop, smallW, smallH, true)
        val mid = Bitmap.createScaledBitmap(small, smallW * 4, smallH * 4, true)
        return Bitmap.createScaledBitmap(mid, width, height, true)
    }

    private fun shadow(c: Canvas, rect: RectF, radius: Float) {
        c.drawRoundRect(rect, radius, radius, fill(INK_DEEP).apply { setShadowLayer(26f, 0f, 12f, alpha(Color.BLACK, 0.75f)) })
    }

    private fun glow(c: Canvas, x: Float, y: Float, r: Float, strength: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(x, y, r, intArrayOf(alpha(0xFFFF2B3D.toInt(), strength), 0), null, Shader.TileMode.CLAMP)
        }
        c.drawCircle(x, y, r, p)
    }

    /** Three rising bars: "trending", legible at a glance. */
    private fun heatBars(c: Canvas, x: Float, top: Float) {
        val paint = fill(RED)
        listOf(7f, 12f, 18f).forEachIndexed { i, height ->
            val left = x + i * 6.5f
            c.drawRoundRect(RectF(left, top + 18f - height, left + 4.5f, top + 18f), 2f, 2f, paint)
        }
    }

    private fun layout(text: String, paint: TextPaint, width: Int, maxLines: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(4f, 1f)
            .setIncludePad(false)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setMaxLines(maxLines)
            .build()

    private fun text(size: Float, color: Int, face: Typeface) = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textSize = size; this.color = color; typeface = face
    }

    private fun fill(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

    private fun stroke(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; style = Paint.Style.STROKE; strokeWidth = width
    }

    private fun vertical(top: Float, bottom: Float, colors: IntArray) =
        Paint().apply { shader = LinearGradient(0f, top, 0f, bottom, colors, null, Shader.TileMode.CLAMP) }

    private fun horizontal(left: Float, right: Float, colors: IntArray) =
        Paint().apply { shader = LinearGradient(left, 0f, right, 0f, colors, null, Shader.TileMode.CLAMP) }

    private fun linear(x0: Float, y0: Float, x1: Float, y1: Float, colors: IntArray) =
        Paint().apply { shader = LinearGradient(x0, y0, x1, y1, colors, null, Shader.TileMode.CLAMP) }

    private fun alpha(color: Int, a: Float): Int = (min(255f, max(0f, a * 255f)).toInt() shl 24) or (color and 0xFFFFFF)
}
