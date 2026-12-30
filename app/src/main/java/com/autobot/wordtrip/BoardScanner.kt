package com.autobot.wordtrip

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class EmptyBox(
    val cx: Float,
    val cy: Float,
    val w: Float,
    val h: Float
)

data class BoardSlot(
    val length: Int,
    val pattern: String, // '?' for empty, 'A'..'Z' for revealed letter
    val emptyCount: Int,
    val cy: Float
)

data class BoardState(
    val emptyBoxCount: Int,
    val slots: List<BoardSlot>,
    val neededLengths: Set<Int>,
    val reliable: Boolean
)

data class RevealedLetter(
    val ch: Char,
    val cx: Float,
    val cy: Float
)

private class RowCell(
    val cx: Float,
    val cy: Float,
    val ch: Char // '?' if empty
)

object BoardScanner {

    fun scanBoard(bmp: Bitmap, wheel: WheelInfo, upperOcr: Text? = null, ocrOffsetY: Int = 0): BoardState {
        val w = bmp.width
        val h = bmp.height
        val yStart = (h * 0.095f).toInt().coerceAtLeast(0)
        val wheelTop = (wheel.cy - wheel.radius - h * 0.015f).toInt()
        val yEnd = min(wheelTop, (h * 0.56f).toInt()).coerceAtMost(h)
        val regionH = yEnd - yStart
        if (w < 100 || regionH < 40) {
            return BoardState(0, emptyList(), emptySet(), false)
        }

        // Downsample upper board to ~260px wide for fast BFS
        val scale = min(1f, 260f / w)
        val sw = (w * scale).toInt().coerceAtLeast(60)
        val sh = (regionH * scale).toInt().coerceAtLeast(24)
        val crop = Bitmap.createBitmap(bmp, 0, yStart, w, regionH)
        val small = Bitmap.createScaledBitmap(crop, sw, sh, false)
        crop.recycle()

        val pixels = IntArray(sw * sh)
        small.getPixels(pixels, 0, sw, 0, 0, sw, sh)
        small.recycle()

        // Try strict white first, then slightly relaxed for tinted/dimmed themes
        var rawBoxes = findWhiteSquares(pixels, sw, sh, scale, yStart, minLum = 212, maxSat = 28)
        if (rawBoxes.size < 2) {
            val relaxed = findWhiteSquares(pixels, sw, sh, scale, yStart, minLum = 192, maxSat = 40)
            if (relaxed.size > rawBoxes.size) rawBoxes = relaxed
        }

        if (rawBoxes.isEmpty()) {
            return BoardState(0, emptyList(), emptySet(), false)
        }

        // Filter to consistent square box dimensions (within +-30% of median)
        val widths = rawBoxes.map { it.w }.sorted()
        val heights = rawBoxes.map { it.h }.sorted()
        val medW = widths[widths.size / 2]
        val medH = heights[heights.size / 2]

        val boxes = rawBoxes.filter { b ->
            b.w in (medW * 0.70f)..(medW * 1.32f) && b.h in (medH * 0.70f)..(medH * 1.32f)
        }
        if (boxes.isEmpty()) {
            return BoardState(0, emptyList(), emptySet(), false)
        }

        // Extract revealed single uppercase letters from upper board OCR (if available)
        val revealed = ArrayList<RevealedLetter>()
        if (upperOcr != null) {
            for (block in upperOcr.textBlocks) {
                for (line in block.lines) {
                    for (el in line.elements) {
                        val txt = el.text.trim().uppercase()
                        val box = el.boundingBox ?: continue
                        val lcx = box.exactCenterX()
                        val lcy = box.exactCenterY() + ocrOffsetY
                        if (txt.length == 1 && txt[0] in 'A'..'Z') {
                            // Ignore letters that overlap an already-empty white box
                            val onEmpty = boxes.any { abs(it.cx - lcx) < medW * 0.35f && abs(it.cy - lcy) < medH * 0.35f }
                            if (!onEmpty) {
                                revealed.add(RevealedLetter(txt[0], lcx, lcy))
                            }
                        } else if (txt.length in 2..10 && txt.all { it in 'A'..'Z' } && box.height() <= medH * 1.4f) {
                            // Sometimes ML Kit merges adjacent revealed letters into one element
                            val charW = box.width().toFloat() / txt.length
                            for (i in txt.indices) {
                                val ccx = box.left + charW * (i + 0.5f)
                                val onEmpty = boxes.any { abs(it.cx - ccx) < medW * 0.35f && abs(it.cy - lcy) < medH * 0.35f }
                                if (!onEmpty) {
                                    revealed.add(RevealedLetter(txt[i], ccx, lcy))
                                }
                            }
                        }
                    }
                }
            }
        }

        // Estimate horizontal center-to-center step from adjacent empty boxes
        val steps = ArrayList<Float>()
        for (i in boxes.indices) {
            for (j in i + 1 until boxes.size) {
                val a = boxes[i]
                val b = boxes[j]
                if (abs(a.cy - b.cy) < medH * 0.35f) {
                    val dx = abs(a.cx - b.cx)
                    if (dx in (medW * 0.90f)..(medW * 1.45f)) {
                        steps.add(dx)
                    }
                }
            }
        }
        val stepX = if (steps.isNotEmpty()) {
            steps.sort()
            steps[steps.size / 2]
        } else {
            medW * 1.12f
        }

        // Combine empty boxes + revealed letters into horizontal rows
        val allCells = ArrayList<RowCell>(boxes.size + revealed.size)
        boxes.forEach { allCells.add(RowCell(it.cx, it.cy, '?')) }
        revealed.forEach { allCells.add(RowCell(it.cx, it.cy, it.ch)) }

        allCells.sortBy { it.cy }
        val rows = ArrayList<ArrayList<RowCell>>()
        for (cell in allCells) {
            val targetRow = rows.firstOrNull { r ->
                val avgY = r.map { it.cy }.average().toFloat()
                abs(cell.cy - avgY) < medH * 0.42f
            }
            if (targetRow != null) {
                targetRow.add(cell)
            } else {
                rows.add(arrayListOf(cell))
            }
        }

        val slots = ArrayList<BoardSlot>()
        val maxAdjDist = stepX * 1.45f

        for (row in rows) {
            row.sortBy { it.cx }
            // Deduplicate overlapping cells on same slot position
            val dedup = ArrayList<RowCell>()
            for (c in row) {
                if (dedup.isNotEmpty() && abs(c.cx - dedup.last().cx) < medW * 0.45f) {
                    // Prefer '?' (empty white box) over stray OCR letter
                    if (dedup.last().ch != '?' && c.ch == '?') {
                        dedup[dedup.lastIndex] = c
                    }
                } else {
                    dedup.add(c)
                }
            }

            // Split into contiguous horizontal word runs (handles 2-column layouts)
            var run = ArrayList<RowCell>()
            fun flushRun(rList: List<RowCell>) {
                val emptyCnt = rList.count { it.ch == '?' }
                if (emptyCnt > 0 && rList.size in 3..10) {
                    val pat = rList.map { it.ch }.joinToString("")
                    val avgY = rList.map { it.cy }.average().toFloat()
                    slots.add(BoardSlot(rList.size, pat, emptyCnt, avgY))
                }
            }

            for (c in dedup) {
                if (run.isEmpty() || (c.cx - run.last().cx) <= maxAdjDist) {
                    run.add(c)
                } else {
                    flushRun(run)
                    run = arrayListOf(c)
                }
            }
            if (run.isNotEmpty()) flushRun(run)
        }

        val needed = slots.map { it.length }.toSet()
        return BoardState(
            emptyBoxCount = boxes.size,
            slots = slots,
            neededLengths = needed,
            reliable = needed.isNotEmpty()
        )
    }

    private fun findWhiteSquares(
        pixels: IntArray,
        sw: Int,
        sh: Int,
        scale: Float,
        yOffset: Int,
        minLum: Int,
        maxSat: Int
    ): List<EmptyBox> {
        val mask = BooleanArray(sw * sh)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val lum = (0.299 * r + 0.587 * g + 0.114 * b).toInt()
            val sat = max(r, max(g, b)) - min(r, min(g, b))
            if (lum >= minLum && sat <= maxSat) {
                mask[i] = true
            }
        }

        val visited = BooleanArray(sw * sh)
        val queue = IntArray(sw * sh)
        val out = ArrayList<EmptyBox>(32)
        val minDim = (sw * 0.055f).toInt().coerceAtLeast(10)
        val maxDim = (sw * 0.22f).toInt().coerceAtLeast(28)
        val dx4 = intArrayOf(1, -1, 0, 0)
        val dy4 = intArrayOf(0, 0, 1, -1)

        for (i in 0 until sw * sh) {
            if (!mask[i] || visited[i]) continue
            var head = 0
            var tail = 0
            queue[tail++] = i
            visited[i] = true

            var area = 0
            var minX = sw
            var maxX = 0
            var minY = sh
            var maxY = 0

            while (head < tail) {
                val cur = queue[head++]
                val x = cur % sw
                val y = cur / sw
                area++
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y

                for (d in 0..3) {
                    val nx = x + dx4[d]
                    val ny = y + dy4[d]
                    if (nx in 0 until sw && ny in 0 until sh) {
                        val ni = ny * sw + nx
                        if (mask[ni] && !visited[ni]) {
                            visited[ni] = true
                            queue[tail++] = ni
                        }
                    }
                }
            }

            val bw = maxX - minX + 1
            val bh = maxY - minY + 1
            if (bw in minDim..maxDim && bh in minDim..maxDim) {
                val aspect = bw.toFloat() / bh.toFloat()
                val fill = area.toFloat() / (bw * bh).toFloat()
                if (aspect in 0.68f..1.45f && fill >= 0.72f) {
                    out.add(
                        EmptyBox(
                            cx = (minX + maxX + 1) * 0.5f / scale,
                            cy = yOffset + (minY + maxY + 1) * 0.5f / scale,
                            w = bw / scale,
                            h = bh / scale
                        )
                    )
                }
            }
        }
        return out
    }
}
