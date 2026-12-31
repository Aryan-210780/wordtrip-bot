package com.autobot.wordtrip

import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.min
import android.view.accessibility.AccessibilityNodeInfo
import com.google.mlkit.vision.text.Text

data class ActionTap(
    val label: String,
    val x: Float,
    val y: Float,
    val isDismiss: Boolean
)

object PopupKiller {

    // Safe buttons to advance level or dismiss popups
    private val SAFE_DISMISS = listOf(
        "NO THANKS", "NOT NOW", "MAYBE LATER", "LATER", "SKIP", "CLOSE", "DISMISS",
        "OK", "OKAY", "GOT IT", "CANCEL", "NO", "DONE"
    )
    private val SAFE_ADVANCE = listOf(
        "NEXT", "CONTINUE", "CLAIM", "COLLECT", "PLAY", "START",
        "TAP TO CONTINUE", "KEEP GOING", "TAP HERE"
    )

    // Never tap these (ads, IAP, rewarded video, hints, rating)
    private val DANGER_WORDS = listOf(
        "FREE", "WATCH", "VIDEO", "BUY", "OPEN", "INSTALL", "DOWNLOAD",
        "SHOP", "STORE", "RATE", "STAR", "STARS", "UNLOCK", "SUBSCRIBE",
        "OFFER", "DEAL", "SAVE", "2X", "DOUBLE", "FACEBOOK", "LEARN MORE",
        "SIGN UP", "GET NOW", "TRY NOW", "PRIVACY", "TERMS"
    )

    fun findSafeButton(text: Text, w: Int, h: Int): ActionTap? {
        val candidates = ArrayList<ActionTap>()
        val maxSafeY = h * 0.885f // Strictly avoid bottom ad banner!
        val minSafeY = h * 0.08f  // Avoid status bar

        for (block in text.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val cy = box.exactCenterY()
                val cx = box.exactCenterX()
                if (cy < minSafeY || cy > maxSafeY) continue

                val up = line.text.trim().uppercase().replace(Regex("[^A-Z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
                if (up.isEmpty()) continue
                if (up.any { it == '$' || it == '₹' }) continue
                if (DANGER_WORDS.any { up.contains(it) }) continue

                // Check exact/contained dismiss buttons first (highest priority)
                if (SAFE_DISMISS.any { up == it || (it.length >= 5 && up.contains(it)) }) {
                    candidates.add(ActionTap(up, cx, cy, isDismiss = true))
                    continue
                }
                if (SAFE_ADVANCE.any { up == it || (it.length >= 5 && up.contains(it)) }) {
                    candidates.add(ActionTap(up, cx, cy, isDismiss = false))
                }
            }
        }

        // Prefer dismiss buttons over advance buttons, then prefer lower-center buttons
        return candidates
            .sortedWith(compareByDescending<ActionTap> { it.isDismiss }.thenByDescending { it.y })
            .firstOrNull()
    }

    /**
     * Checks Android Accessibility Node Tree for clickable Close/Dismiss/X buttons (useful for image-only X icons).
     */
    fun findCloseNode(root: AccessibilityNodeInfo?, w: Int, h: Int): ActionTap? {
        if (root == null) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val rect = Rect()
        val maxSafeY = (h * 0.88f).toInt()

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isVisibleToUser && node.isClickable) {
                val desc = (node.contentDescription?.toString() ?: "").uppercase()
                val txt = (node.text?.toString() ?: "").uppercase()
                val combined = "$desc $txt".trim()
                if (combined in listOf("CLOSE", "DISMISS", "SKIP", "NO THANKS", "X", "×", "✕", "CLOSE AD")) {
                    node.getBoundsInScreen(rect)
                    if (rect.centerY() in (h * 0.04f).toInt()..maxSafeY && rect.centerX() in 10..(w - 10)) {
                        return ActionTap("NODE_X", rect.exactCenterX(), rect.exactCenterY(), isDismiss = true)
                    }
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    /**
     * Detects the glowing purple/magenta active level circle on the World/Country Map screen
     * (shown every 10-20 levels between countries) so the bot enters the next level automatically.
     */
    fun findActiveMapNode(bmp: Bitmap, w: Int, h: Int): ActionTap? {
        val scale = min(1f, 200f / w)
        val sw = (w * scale).toInt().coerceAtLeast(60)
        val sh = (h * scale).toInt().coerceAtLeast(120)
        val small = Bitmap.createScaledBitmap(bmp, sw, sh, false)
        val pixels = IntArray(sw * sh)
        small.getPixels(pixels, 0, sw, 0, 0, sw, sh)
        small.recycle()

        // Active level node sits in middle band (avoiding top bar & bottom nav/ad banner)
        val yStart = (sh * 0.24f).toInt()
        val yEnd = (sh * 0.72f).toInt()
        val xStart = (sw * 0.16f).toInt()
        val xEnd = (sw * 0.84f).toInt()

        var sumX = 0.0
        var sumY = 0.0
        var count = 0

        for (y in yStart until yEnd) {
            val off = y * sw
            for (x in xStart until xEnd) {
                val p = pixels[off + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                // Vivid purple/magenta active level circle in Word Trip map
                if (r in 105..205 && g < 85 && b in 155..255 && (b - g) > 95) {
                    sumX += x
                    sumY += y
                    count++
                }
            }
        }

        // Expect a compact circle (roughly 0.4% to 6% of downsampled screen area)
        val minPts = (sw * sh * 0.004f).toInt().coerceAtLeast(60)
        val maxPts = (sw * sh * 0.07f).toInt()
        if (count in minPts..maxPts) {
            return ActionTap("MAP LVL", (sumX / count).toFloat() / scale, (sumY / count).toFloat() / scale, isDismiss = false)
        }
        return null
    }
}
