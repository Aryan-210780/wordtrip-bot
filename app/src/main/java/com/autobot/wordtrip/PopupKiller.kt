package com.autobot.wordtrip

import android.graphics.Rect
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
        "NEXT", "CONTINUE", "CLAIM", "COLLECT", "PLAY", "START", "GREAT",
        "AWESOME", "AMAZING", "TAP TO CONTINUE", "KEEP GOING"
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
}
