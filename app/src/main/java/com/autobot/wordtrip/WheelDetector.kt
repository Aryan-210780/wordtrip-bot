package com.autobot.wordtrip

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class WheelInfo(
    val cx: Float,
    val cy: Float,
    val radius: Float,
    val confidence: Float
)

data class LetterBlob(
    val cx: Float,
    val cy: Float,
    val box: Rect,
    val area: Int,
    val angle: Double
)

object WheelDetector {

    /**
     * Dynamically locates the circular translucent letter wheel in the lower half of the screen.
     * Excludes the bottom ad banner (y > 0.895 * h) and side margins.
     */
    fun detectWheel(bmp: Bitmap): WheelInfo? {
        val w = bmp.width
        val h = bmp.height
        if (w < 100 || h < 200) return null

        // Downsample for fast pixel scanning
        val scale = min(1f, 320f / w)
        val sw = (w * scale).toInt().coerceAtLeast(80)
        val sh = (h * scale).toInt().coerceAtLeast(160)
        val small = Bitmap.createScaledBitmap(bmp, sw, sh, false)
        val pixels = IntArray(sw * sh)
        small.getPixels(pixels, 0, sw, 0, 0, sw, sh)
        small.recycle()

        val yStart = (sh * 0.52f).toInt()
        val yEnd = (sh * 0.895f).toInt()
        val xStart = (sw * 0.14f).toInt()
        val xEnd = (sw * 0.86f).toInt()

        var sumX = 0.0
        var sumY = 0.0
        var count = 0
        var minX = xEnd
        var maxX = xStart
        var minY = yEnd
        var maxY = yStart

        for (y in yStart until yEnd) {
            val rowOff = y * sw
            for (x in xStart until xEnd) {
                val p = pixels[rowOff + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val lum = (0.299 * r + 0.587 * g + 0.114 * b).toInt()
                val sat = max(r, max(g, b)) - min(r, min(g, b))
                // Translucent white wheel pixels
                if (lum > 175 && sat < 45) {
                    sumX += x
                    sumY += y
                    count++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }

        val defaultCx = w * 0.50f
        val defaultCy = h * 0.73f
        val defaultR = w * 0.30f

        if (count < (sw * sh * 0.020).toInt()) {
            // Relaxed pass for tinted/darker wheel themes
            sumX = 0.0; sumY = 0.0; count = 0
            minX = xEnd; maxX = xStart; minY = yEnd; maxY = yStart
            for (y in yStart until yEnd) {
                val rowOff = y * sw
                for (x in xStart until xEnd) {
                    val p = pixels[rowOff + x]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    val lum = (0.299 * r + 0.587 * g + 0.114 * b).toInt()
                    val sat = max(r, max(g, b)) - min(r, min(g, b))
                    if (lum > 140 && sat < 65) {
                        sumX += x; sumY += y; count++
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            if (count < (sw * sh * 0.020).toInt()) return null
        }

        val cxS = (sumX / count).toFloat()
        val cyS = (sumY / count).toFloat()

        // Measure approximate circular radius around (cxS, cyS)
        val spanR = min(maxX - minX, maxY - minY) * 0.5f
        val estR = spanR.coerceIn(sw * 0.22f, sw * 0.38f)

        // Verify bright pixels are actually concentrated inside this circle (circularity check)
        var inCircle = 0
        var totalCircle = 0
        val rInt = estR.toInt()
        for (dy in -rInt..rInt step 2) {
            val yy = (cyS + dy).toInt()
            if (yy !in yStart until yEnd) continue
            for (dx in -rInt..rInt step 2) {
                if (dx * dx + dy * dy > rInt * rInt) continue
                val xx = (cxS + dx).toInt()
                if (xx !in xStart until xEnd) continue
                totalCircle++
                val p = pixels[yy * sw + xx]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val lum = (0.299 * r + 0.587 * g + 0.114 * b).toInt()
                val sat = max(r, max(g, b)) - min(r, min(g, b))
                if (lum > 150 && sat < 55) inCircle++
            }
        }

        val conf = if (totalCircle > 0) inCircle.toFloat() / totalCircle else 0f
        if (conf < 0.42f) {
            // Check if standard center works (e.g., very bright snowy background skewing centroid)
            return WheelInfo(defaultCx, defaultCy, defaultR, conf)
        }

        return WheelInfo(
            cx = (cxS / scale).coerceIn(w * 0.38f, w * 0.62f),
            cy = (cyS / scale).coerceIn(h * 0.60f, h * 0.82f),
            radius = (estR / scale).coerceIn(w * 0.24f, w * 0.37f),
            confidence = conf
        )
    }

    /**
     * Finds 3..10 dark letter blobs positioned along the wheel ring (works for any letter count & position).
     */
    fun extractLetterBlobs(bmp: Bitmap, wheel: WheelInfo): List<LetterBlob> {
        val w = bmp.width
        val h = bmp.height
        val r = wheel.radius
        val x0 = (wheel.cx - r).toInt().coerceAtLeast(0)
        val y0 = (wheel.cy - r).toInt().coerceAtLeast(0)
        val x1 = (wheel.cx + r).toInt().coerceAtMost(w - 1)
        val y1 = (wheel.cy + r).toInt().coerceAtMost((h * 0.895f).toInt())
        val cw = x1 - x0
        val ch = y1 - y0
        if (cw < 40 || ch < 40) return emptyList()

        // Downsample crop to ~220px wide for fast BFS connected components
        val scale = min(1f, 220f / cw)
        val sw = (cw * scale).toInt().coerceAtLeast(40)
        val sh = (ch * scale).toInt().coerceAtLeast(40)
        val crop = Bitmap.createBitmap(bmp, x0, y0, cw, ch)
        val small = Bitmap.createScaledBitmap(crop, sw, sh, false)
        crop.recycle()

        val pixels = IntArray(sw * sh)
        small.getPixels(pixels, 0, sw, 0, 0, sw, sh)
        small.recycle()

        val mask = BooleanArray(sw * sh)
        val cxLocal = (wheel.cx - x0) * scale
        val cyLocal = (wheel.cy - y0) * scale
        val rLocal = r * scale

        for (y in 0 until sh) {
            val dy = y - cyLocal
            val rowOff = y * sw
            for (x in 0 until sw) {
                val dx = x - cxLocal
                val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                // Ignore very outer border & extreme dead-center
                if (dist > rLocal * 0.90f) continue
                val p = pixels[rowOff + x]
                val pr = (p shr 16) and 0xFF
                val pg = (p shr 8) and 0xFF
                val pb = p and 0xFF
                val lum = (0.299 * pr + 0.587 * pg + 0.114 * pb).toInt()
                val sat = max(pr, max(pg, pb)) - min(pr, min(pg, pb))
                if (lum < 95 && sat < 70) {
                    mask[rowOff + x] = true
                }
            }
        }

        // BFS connected components
        val visited = BooleanArray(sw * sh)
        val queue = IntArray(sw * sh)
        val blobs = ArrayList<LetterBlob>(12)
        val minArea = (sw * sh * 0.0018f).toInt().coerceAtLeast(18)
        val maxArea = (sw * sh * 0.08f).toInt()
        val dx4 = intArrayOf(1, -1, 0, 0)
        val dy4 = intArrayOf(0, 0, 1, -1)

        for (i in 0 until sw * sh) {
            if (!mask[i] || visited[i]) continue
            var head = 0
            var tail = 0
            queue[tail++] = i
            visited[i] = true

            var area = 0
            var sx = 0.0
            var sy = 0.0
            var bMinX = sw
            var bMaxX = 0
            var bMinY = sh
            var bMaxY = 0

            while (head < tail) {
                val cur = queue[head++]
                val cx = cur % sw
                val cy = cur / sw
                area++
                sx += cx
                sy += cy
                if (cx < bMinX) bMinX = cx
                if (cx > bMaxX) bMaxX = cx
                if (cy < bMinY) bMinY = cy
                if (cy > bMaxY) bMaxY = cy

                for (d in 0..3) {
                    val nx = cx + dx4[d]
                    val ny = cy + dy4[d]
                    if (nx in 0 until sw && ny in 0 until sh) {
                        val ni = ny * sw + nx
                        if (mask[ni] && !visited[ni]) {
                            visited[ni] = true
                            queue[tail++] = ni
                        }
                    }
                }
            }

            if (area in minArea..maxArea) {
                val bw = bMaxX - bMinX + 1
                val bh = bMaxY - bMinY + 1
                val aspect = bw.toFloat() / bh.toFloat()
                // Letters have reasonable height and aspect ratio (I is thin ~0.2, W is wide ~1.6)
                if (bh >= (sh * 0.07f).toInt() && bh <= (sh * 0.36f).toInt() && aspect in 0.14f..1.8f) {
                    val absCx = x0 + (bMinX + bMaxX + 1) * 0.5f / scale
                    val absCy = y0 + (bMinY + bMaxY + 1) * 0.5f / scale
                    val dist = hypot((absCx - wheel.cx).toDouble(), (absCy - wheel.cy).toDouble()).toFloat()
                    // Must sit in the wheel letter ring
                    if (dist >= r * 0.18f && dist <= r * 0.88f) {
                        val box = Rect(
                            (x0 + bMinX / scale).toInt(),
                            (y0 + bMinY / scale).toInt(),
                            (x0 + (bMaxX + 1) / scale).toInt(),
                            (y0 + (bMaxY + 1) / scale).toInt()
                        )
                        val angle = atan2((absCy - wheel.cy).toDouble(), (absCx - wheel.cx).toDouble())
                        blobs.add(LetterBlob(absCx, absCy, box, area, angle))
                    }
                }
            }
        }

        // Deduplicate accidental split strokes (e.g. broken letter parts closer than 22% of wheel radius)
        val merged = ArrayList<LetterBlob>(blobs.size)
        val minSep = r * 0.22f
        for (b in blobs.sortedByDescending { it.area }) {
            val tooClose = merged.any { hypot((it.cx - b.cx).toDouble(), (it.cy - b.cy).toDouble()).toFloat() < minSep }
            if (!tooClose) merged.add(b)
        }
        blobs.clear()
        blobs.addAll(merged)

        // Filter stray background noise using median letter height & ring radius consistency
        if (blobs.size >= 3) {
            val hs = blobs.map { it.box.height() }.sorted()
            val medH = hs[hs.size / 2].toFloat()
            val dists = blobs.map { hypot((it.cx - wheel.cx).toDouble(), (it.cy - wheel.cy).toDouble()).toFloat() }.sorted()
            val medD = dists[dists.size / 2]
            val filtered = blobs.filter { b ->
                val d = hypot((b.cx - wheel.cx).toDouble(), (b.cy - wheel.cy).toDouble()).toFloat()
                b.box.height().toFloat() in (medH * 0.65f)..(medH * 1.38f) && d in (medD * 0.62f)..(medD * 1.38f)
            }
            if (filtered.size >= 3) {
                return filtered.sortedBy { it.angle }
            }
        }
        blobs.sortBy { it.angle }
        return blobs
    }

    /**
     * Produces a crisp, high-contrast black-on-white padded bitmap for a single letter blob
     * so ML Kit reads it accurately without word autocorrection.
     */
    fun cropCrispLetter(bmp: Bitmap, box: Rect): Bitmap {
        val margin = max(4, (max(box.width(), box.height()) * 0.12f).toInt())
        val x0 = (box.left - margin).coerceAtLeast(0)
        val y0 = (box.top - margin).coerceAtLeast(0)
        val x1 = (box.right + margin).coerceAtMost(bmp.width)
        val y1 = (box.bottom + margin).coerceAtMost(bmp.height)
        val cw = (x1 - x0).coerceAtLeast(4)
        val ch = (y1 - y0).coerceAtLeast(4)

        val src = IntArray(cw * ch)
        bmp.getPixels(src, 0, cw, x0, y0, cw, ch)
        val dst = IntArray(cw * ch)
        for (i in src.indices) {
            val p = src[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val lum = (0.299 * r + 0.587 * g + 0.114 * b).toInt()
            val sat = max(r, max(g, b)) - min(r, min(g, b))
            dst[i] = if (lum < 120 && sat < 85) Color.BLACK else Color.WHITE
        }
        val bin = Bitmap.createBitmap(dst, cw, ch, Bitmap.Config.ARGB_8888)

        // Scale letter to ~110px tall so ML Kit never drops tiny single-char crops
        val targetH = 110f
        val scale = (targetH / ch).coerceIn(1.0f, 4.0f)
        val sw = (cw * scale).toInt().coerceAtLeast(16)
        val sh = (ch * scale).toInt().coerceAtLeast(16)
        val scaled = Bitmap.createScaledBitmap(bin, sw, sh, true)
        bin.recycle()

        val pad = 36
        val out = Bitmap.createBitmap(sw + pad * 2, sh + pad * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(scaled, pad.toFloat(), pad.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG))
        scaled.recycle()
        return out
    }

    /**
     * Binarized crop of the entire wheel (with top-left offset) used as ML Kit fallback
     * if any individual letter blob returned empty OCR.
     */
    fun cropBinarizedWheel(bmp: Bitmap, wheel: WheelInfo): Triple<Bitmap, Int, Int>? {
        val r = wheel.radius
        val x0 = (wheel.cx - r).toInt().coerceAtLeast(0)
        val y0 = (wheel.cy - r).toInt().coerceAtLeast(0)
        val x1 = (wheel.cx + r).toInt().coerceAtMost(bmp.width)
        val y1 = (wheel.cy + r).toInt().coerceAtMost(bmp.height)
        val cw = x1 - x0
        val ch = y1 - y0
        if (cw < 40 || ch < 40) return null

        val src = IntArray(cw * ch)
        bmp.getPixels(src, 0, cw, x0, y0, cw, ch)
        val dst = IntArray(cw * ch)
        val cxL = wheel.cx - x0
        val cyL = wheel.cy - y0
        val rSq = (r * 0.90f) * (r * 0.90f)
        for (y in 0 until ch) {
            val dy = y - cyL
            val off = y * cw
            for (x in 0 until cw) {
                val dx = x - cxL
                if (dx * dx + dy * dy > rSq) {
                    dst[off + x] = Color.WHITE
                    continue
                }
                val p = src[off + x]
                val pr = (p shr 16) and 0xFF
                val pg = (p shr 8) and 0xFF
                val pb = p and 0xFF
                val lum = (0.299 * pr + 0.587 * pg + 0.114 * pb).toInt()
                val sat = max(pr, max(pg, pb)) - min(pr, min(pg, pb))
                dst[off + x] = if (lum < 120 && sat < 85) Color.BLACK else Color.WHITE
            }
        }
        val out = Bitmap.createBitmap(dst, cw, ch, Bitmap.Config.ARGB_8888)
        return Triple(out, x0, y0)
    }

    fun cleanOcrChar(raw: String): Char? {
        val up = raw.trim().uppercase()
        for (ch in up) {
            when (ch) {
                in 'A'..'Z' -> return ch
                '0' -> return 'O'
                '1', '|', '!' -> return 'I'
                '5' -> return 'S'
                '8' -> return 'B'
                '4' -> return 'A'
                '3' -> return 'E'
                '6' -> return 'G'
                '7' -> return 'T'
                '2' -> return 'Z'
            }
        }
        return null
    }
}
