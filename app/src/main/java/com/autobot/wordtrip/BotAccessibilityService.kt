package com.autobot.wordtrip

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.min

class BotAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: BotAccessibilityService? = null
            private set

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private val bgExec = Executors.newSingleThreadExecutor()
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var wm: WindowManager? = null
    private var floatBtn: TextView? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var isBusy = false
    private var isRestarting = false

    // Level & anti-repeat state
    private var currentWheelSig = ""
    private var pendingSig = ""
    private var pendingSigCount = 0
    private val triedBySig = LinkedHashMap<String, HashSet<String>>() // LRU up to 8 signatures
    private var currentTier = 1
    private var ignoreBoardFilter = false
    private var confusionTried = false
    private var shuffleCount = 0
    private var nonWheelTries = 0
    private var lastEmptyBoxCount = -1
    private var lastProgressMs = 0L
    private var levelStartMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AnagramEngine.preload(this)
        setupFloatingButton()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Handled by deterministic polling loop
    }

    override fun onInterrupt() {
        stopBot()
    }

    override fun onDestroy() {
        stopBot()
        removeFloatingButton()
        instance = null
        super.onDestroy()
    }

    private fun prefs() = getSharedPreferences("wt_prefs", Context.MODE_PRIVATE)
    private fun targetPkg() = prefs().getString("pkg", "in.playsimple.wordtrip")?.trim().orEmpty().ifEmpty { "in.playsimple.wordtrip" }
    private fun isFastMode() = prefs().getBoolean("fast_mode", true)
    private fun autoRestart() = prefs().getBoolean("auto_restart", false) // Default OFF — never randomly force-stop!
    private fun autoHint() = prefs().getBoolean("auto_hint", false)

    private fun getTriedSet(sig: String): HashSet<String> {
        val existing = triedBySig.remove(sig)
        if (existing != null) {
            triedBySig[sig] = existing
            return existing
        }
        val created = HashSet<String>()
        triedBySig[sig] = created
        if (triedBySig.size > 8) {
            val oldest = triedBySig.keys.firstOrNull()
            if (oldest != null) triedBySig.remove(oldest)
        }
        return created
    }

    private fun setupFloatingButton() {
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val btn = TextView(this).apply {
            text = "▶ START"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(28, 16, 28, 16)
            setBackgroundResource(R.drawable.bg_pill_start)
            elevation = 10f
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 260
        }

        var dX = 0f
        var dY = 0f
        var downX = 0f
        var downY = 0f
        btn.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    dX = params.x - ev.rawX
                    dY = params.y - ev.rawY
                    downX = ev.rawX
                    downY = ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (ev.rawX + dX).toInt()
                    params.y = (ev.rawY + dY).toInt()
                    try { wm?.updateViewLayout(btn, params) } catch (_: Throwable) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (abs(ev.rawX - downX) < 12 && abs(ev.rawY - downY) < 12) {
                        if (isRunning) stopBot() else startBot()
                    }
                    true
                }
                else -> false
            }
        }
        try {
            wm?.addView(btn, params)
            floatBtn = btn
        } catch (_: Throwable) {}
    }

    private fun removeFloatingButton() {
        floatBtn?.let { try { wm?.removeView(it) } catch (_: Throwable) {} }
        floatBtn = null
    }

    private fun updateButton(text: String, running: Boolean = isRunning) {
        handler.post {
            floatBtn?.text = text
            floatBtn?.setBackgroundResource(if (running) R.drawable.bg_pill_stop else R.drawable.bg_pill_start)
        }
    }

    fun startBot() {
        if (isRunning) return
        AnagramEngine.preload(this)
        isRunning = true
        isBusy = false
        isRestarting = false
        triedBySig.clear()
        currentWheelSig = ""
        pendingSig = ""
        pendingSigCount = 0
        resetSearchCounters()
        acquireWakeLock()
        updateButton("■ SCAN...", true)
        scheduleNext(350)
    }

    fun stopBot() {
        isRunning = false
        isBusy = false
        isRestarting = false
        handler.removeCallbacksAndMessages(null)
        releaseWakeLock()
        updateButton("▶ START", false)
    }

    private fun resetSearchCounters() {
        currentTier = 1
        ignoreBoardFilter = false
        confusionTried = false
        shuffleCount = 0
        lastEmptyBoxCount = -1
        val now = System.currentTimeMillis()
        levelStartMs = now
        lastProgressMs = now
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            wakeLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "wt:bot")
            wakeLock?.acquire(10 * 60 * 60 * 1000L)
        } catch (_: Throwable) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {}
        wakeLock = null
    }

    private fun scheduleNext(delayMs: Long) {
        if (!isRunning) return
        handler.postDelayed({ tick() }, delayMs)
    }

    private fun tick() {
        if (!isRunning || isBusy || isRestarting) return
        isBusy = true

        // 1. Check if we accidentally left the game (e.g. ad opened Play Store / browser)
        val pkg = rootInActiveWindow?.packageName?.toString() ?: ""
        val target = targetPkg()
        if (pkg.isNotEmpty() && pkg != target && pkg != "com.android.systemui" && pkg != packageName) {
            updateButton("■ RETURN")
            performGlobalAction(GLOBAL_ACTION_BACK)
            handler.postDelayed({
                if (isRunning) {
                    launchTargetGame()
                    isBusy = false
                    scheduleNext(2200)
                }
            }, 600)
            return
        }

        if (!AnagramEngine.isLoaded) {
            updateButton("■ DICT...")
            isBusy = false
            scheduleNext(600)
            return
        }

        captureScreen { bmp ->
            if (bmp == null || !isRunning) {
                isBusy = false
                if (isRunning) {
                    updateButton("■ NO CAP")
                    scheduleNext(1000)
                }
                return@captureScreen
            }
            processFrame(bmp)
        }
    }

    private fun captureScreen(cb: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(res: ScreenshotResult) {
                    val hw = Bitmap.wrapHardwareBuffer(res.hardwareBuffer, res.colorSpace)
                    res.hardwareBuffer.close()
                    val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    hw?.recycle()
                    cb(soft)
                }
                override fun onFailure(errorCode: Int) {
                    cb(null)
                }
            })
        } else {
            cb(ScreenCaptureService.captureBitmap())
        }
    }

    private fun processFrame(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height

        bgExec.execute {
            val wheel = WheelDetector.detectWheel(bmp)
            val blobs = if (wheel != null) WheelDetector.extractLetterBlobs(bmp, wheel) else emptyList()

            if (wheel == null || blobs.size < 3 || blobs.size > 10) {
                handler.post { handleNonWheelScreen(bmp, w, h) }
                return@execute
            }

            nonWheelTries = 0
            if (levelStartMs == 0L) {
                val now = System.currentTimeMillis()
                levelStartMs = now
                lastProgressMs = now
            }

            // Prepare upper board crop for revealed-letter OCR
            val yStart = (h * 0.095f).toInt().coerceAtLeast(0)
            val wheelTop = (wheel.cy - wheel.radius - h * 0.015f).toInt()
            val yEnd = min(wheelTop, (h * 0.56f).toInt()).coerceAtMost(h)
            val upperCrop = if (yEnd - yStart > 40) Bitmap.createBitmap(bmp, 0, yStart, w, yEnd - yStart) else null

            // Run wheel blob OCR + upper board OCR concurrently
            var upperText: Text? = null
            var wheelTiles: List<WheelTile> = emptyList()
            val pendingTasks = AtomicInteger(if (upperCrop != null) 2 else 1)

            fun onAllOcrDone() {
                if (!isRunning) {
                    if (!bmp.isRecycled) bmp.recycle()
                    isBusy = false
                    return
                }
                bgExec.execute {
                    val board = BoardScanner.scanBoard(bmp, wheel, upperText, yStart)
                    if (!bmp.isRecycled) bmp.recycle()
                    handler.post {
                        if (isRunning) handleWheelAndBoard(wheelTiles, board, w, h)
                        else isBusy = false
                    }
                }
            }

            readBlobsConcurrently(bmp, blobs) { tiles ->
                wheelTiles = tiles
                if (pendingTasks.decrementAndGet() == 0) onAllOcrDone()
            }

            if (upperCrop != null) {
                recognizer.process(InputImage.fromBitmap(upperCrop, 0))
                    .addOnSuccessListener { upperText = it }
                    .addOnCompleteListener {
                        if (!upperCrop.isRecycled) upperCrop.recycle()
                        if (pendingTasks.decrementAndGet() == 0) onAllOcrDone()
                    }
            }
        }
    }

    private fun readBlobsConcurrently(bmp: Bitmap, blobs: List<LetterBlob>, cb: (List<WheelTile>) -> Unit) {
        val results = arrayOfNulls<WheelTile>(blobs.size)
        val remaining = AtomicInteger(blobs.size)

        blobs.forEachIndexed { idx, blob ->
            val crop = WheelDetector.cropCrispLetter(bmp, blob.box)
            recognizer.process(InputImage.fromBitmap(crop, 0))
                .addOnSuccessListener { text ->
                    val ch = WheelDetector.cleanOcrChar(text.text)
                    if (ch != null) {
                        results[idx] = WheelTile(idx, ch, blob.cx, blob.cy)
                    }
                }
                .addOnCompleteListener {
                    if (!crop.isRecycled) crop.recycle()
                    if (remaining.decrementAndGet() == 0) {
                        cb(results.filterNotNull())
                    }
                }
        }
    }

    private fun handleWheelAndBoard(tiles: List<WheelTile>, board: BoardState, w: Int, h: Int) {
        if (tiles.size < 3) {
            isBusy = false
            scheduleNext(800)
            return
        }

        val sig = tiles.map { it.letter }.sorted().joinToString("")
        val now = System.currentTimeMillis()

        // 2-frame signature confirmation to avoid wiping progress on a 1-frame OCR flicker
        if (currentWheelSig.isEmpty()) {
            currentWheelSig = sig
            resetSearchCounters()
        } else if (sig != currentWheelSig) {
            val isSameLen = sig.length == currentWheelSig.length
            val diffCount = if (isSameLen) countMultisetDiff(sig, currentWheelSig) else abs(sig.length - currentWheelSig.length) + 1
            if (sig == pendingSig) {
                pendingSigCount++
            } else {
                pendingSig = sig
                pendingSigCount = 1
            }
            if (pendingSigCount >= 2 || diffCount >= 2) {
                currentWheelSig = sig
                pendingSig = ""
                pendingSigCount = 0
                resetSearchCounters()
            } else {
                // Single-frame flicker — wait briefly and re-scan instead of repeating words!
                isBusy = false
                scheduleNext(450)
                return
            }
        } else {
            pendingSig = ""
            pendingSigCount = 0
        }

        // Track empty box progress
        if (board.emptyBoxCount > 0) {
            if (lastEmptyBoxCount == -1 || board.emptyBoxCount < lastEmptyBoxCount) {
                lastEmptyBoxCount = board.emptyBoxCount
                lastProgressMs = now
                // If a new word filled in, reset tier to 1 so common words matching remaining lengths run first
                if (currentTier > 1 && !ignoreBoardFilter) currentTier = 1
            }
        }

        val tried = getTriedSet(currentWheelSig)
        val stallMs = now - lastProgressMs

        // If board has 0 empty boxes and we already tried words, wait briefly for level-complete animation
        if (board.emptyBoxCount == 0 && tried.isNotEmpty() && stallMs < 4000L) {
            updateButton("■ DONE?")
            isBusy = false
            scheduleNext(800)
            return
        }

        val useBoard = board.reliable && !ignoreBoardFilter
        val allowedLens = if (useBoard) board.neededLengths else emptySet()
        val slots = if (useBoard) board.slots else emptyList()
        val lenTag = if (allowedLens.isNotEmpty()) allowedLens.sorted().joinToString(",") else "ALL"

        // Tier 1 (Common 20k) -> Tier 2 (Full 172k) strictly filtered by board lengths & patterns
        while (currentTier <= 2) {
            val words = AnagramEngine.findWords(
                tiles = tiles,
                tier = currentTier,
                allowedLengths = allowedLens,
                slots = slots,
                alreadyTried = tried
            )
            if (words.isNotEmpty()) {
                val batchSize = if (isFastMode()) 24 else 18
                val batch = words.take(batchSize)
                batch.forEach { tried.add(it.word) }
                val tag = if (currentTier == 1) "C" else "F"
                updateButton("■ $currentWheelSig [$lenTag] $tag:${batch.size}")
                executeWordPaths(batch, 0)
                return
            }
            currentTier++
        }

        // Recovery A: OCR 1-letter confusion swap (without clearing triedWords!)
        if (!confusionTried) {
            confusionTried = true
            val altWords = buildConfusionBatch(tiles, allowedLens, slots, tried)
            if (altWords.isNotEmpty()) {
                altWords.forEach { tried.add(it.word) }
                updateButton("■ FIX (${altWords.size})")
                executeWordPaths(altWords, 0)
                return
            }
        }

        // Recovery B: If board filter was active, relax it once in case a box wasn't detected
        if (board.reliable && !ignoreBoardFilter) {
            ignoreBoardFilter = true
            currentTier = 1
            confusionTried = false
            updateButton("■ ALL LEN")
            isBusy = false
            scheduleNext(250)
            return
        }

        // Recovery C: Tap Shuffle to re-read letters from new positions (NEVER clear triedWords!)
        if (shuffleCount < 2) {
            shuffleCount++
            currentTier = 1
            confusionTried = false
            ignoreBoardFilter = false
            updateButton("■ SHUFFLE")
            tap(w * 0.095f, h * 0.585f) {
                isBusy = false
                scheduleNext(950)
            }
            return
        }

        // Recovery D: Optional Hint tap (only if user enabled it)
        if (autoHint() && stallMs < 160_000L) {
            updateButton("■ HINT")
            tap(w * 0.905f, h * 0.585f) {
                currentTier = 1
                ignoreBoardFilter = false
                isBusy = false
                scheduleNext(1400)
            }
            return
        }

        // Recovery E: Only force-stop if user explicitly enabled it AND stuck with zero progress for 3+ minutes
        if (autoRestart() && stallMs >= 180_000L) {
            updateButton("■ RESTART")
            closeAndReopenGame()
        } else {
            // Stay calm, wait and check again (maybe a reward/popup is settling or user will tap hint)
            updateButton("■ WAIT (${stallMs / 1000}s)")
            isBusy = false
            scheduleNext(2500)
        }
    }

    private fun countMultisetDiff(a: String, b: String): Int {
        val ca = IntArray(26)
        val cb = IntArray(26)
        for (ch in a) if (ch in 'A'..'Z') ca[ch - 'A']++
        for (ch in b) if (ch in 'A'..'Z') cb[ch - 'A']++
        var diff = 0
        for (i in 0..25) diff += abs(ca[i] - cb[i])
        return diff / 2
    }

    private fun buildConfusionBatch(
        tiles: List<WheelTile>,
        allowedLens: Set<Int>,
        slots: List<BoardSlot>,
        tried: Set<String>
    ): List<WordPath> {
        val swaps = mapOf(
            'I' to 'L', 'L' to 'I',
            'O' to 'Q', 'Q' to 'O',
            'C' to 'G', 'G' to 'C',
            'M' to 'W', 'W' to 'M',
            'E' to 'F', 'F' to 'E',
            'P' to 'R', 'R' to 'P',
            'U' to 'V', 'V' to 'U'
        )
        val out = ArrayList<WordPath>()
        val seen = HashSet<String>(tried)
        for (i in tiles.indices) {
            val alt = swaps[tiles[i].letter] ?: continue
            val mod = tiles.toMutableList()
            mod[i] = tiles[i].copy(letter = alt)
            val hits = AnagramEngine.findWords(mod, tier = 1, allowedLengths = allowedLens, slots = slots, alreadyTried = seen)
            for (h in hits) {
                if (seen.add(h.word)) out.add(h)
                if (out.size >= 18) return out
            }
        }
        return out
    }

    private fun executeWordPaths(paths: List<WordPath>, index: Int) {
        if (!isRunning) { isBusy = false; return }
        if (index >= paths.size) {
            isBusy = false
            scheduleNext(if (isFastMode()) 650L else 1050L)
            return
        }
        val wp = paths[index]
        val fast = isFastMode()
        val perHop = if (fast) 52L else 85L
        val dur = (wp.tiles.size * perHop).coerceIn(if (fast) 140L else 220L, if (fast) 440L else 650L)
        val gap = if (fast) 42L else 85L

        multiSwipe(wp.tiles, dur) {
            handler.postDelayed({ executeWordPaths(paths, index + 1) }, gap)
        }
    }

    private fun multiSwipe(tiles: List<WheelTile>, durationMs: Long, onDone: () -> Unit) {
        if (tiles.size < 2) { onDone(); return }
        val path = Path().apply {
            moveTo(tiles[0].x, tiles[0].y)
            for (i in 1 until tiles.size) {
                lineTo(tiles[i].x, tiles[i].y)
            }
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) = onDone()
            override fun onCancelled(g: GestureDescription?) = onDone()
        }, null)
    }

    private fun tap(x: Float, y: Float, onDone: () -> Unit) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60L))
            .build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) = onDone()
            override fun onCancelled(g: GestureDescription?) = onDone()
        }, null)
    }

    private fun handleNonWheelScreen(bmp: Bitmap, w: Int, h: Int) {
        // 1. Check Accessibility Node Tree for image-only Close/X buttons
        val nodeBtn = PopupKiller.findCloseNode(rootInActiveWindow, w, h)
        if (nodeBtn != null) {
            if (!bmp.isRecycled) bmp.recycle()
            nonWheelTries = 0
            updateButton("■ CLOSE X")
            tap(nodeBtn.x, nodeBtn.y) {
                isBusy = false
                scheduleNext(1000)
            }
            return
        }

        // 2. Run OCR for safe text buttons (NEXT, CLAIM, NO THANKS, CONTINUE, PLAY, OK)
        val img = InputImage.fromBitmap(bmp, 0)
        recognizer.process(img)
            .addOnSuccessListener { text ->
                if (!bmp.isRecycled) bmp.recycle()
                if (!isRunning) { isBusy = false; return@addOnSuccessListener }

                val btn = PopupKiller.findSafeButton(text, w, h)
                if (btn != null) {
                    nonWheelTries = 0
                    updateButton("■ ${btn.label.take(8)}")
                    tap(btn.x, btn.y) {
                        isBusy = false
                        scheduleNext(1300)
                    }
                    return@addOnSuccessListener
                }

                // 3. Patient escalating recovery on unknown popup / splash / ad
                nonWheelTries++
                when {
                    nonWheelTries in 1..3 -> {
                        updateButton("■ WAIT...")
                        isBusy = false
                        scheduleNext(1400)
                    }
                    nonWheelTries == 4 || nonWheelTries == 7 || nonWheelTries == 10 -> {
                        updateButton("■ BACK")
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        isBusy = false
                        scheduleNext(1500)
                    }
                    nonWheelTries == 5 || nonWheelTries == 8 -> {
                        // Common popup top-right X (avoiding top status bar & settings gear)
                        updateButton("■ TAP X")
                        tap(w * 0.88f, h * 0.16f) {
                            isBusy = false
                            scheduleNext(1500)
                        }
                    }
                    nonWheelTries == 6 || nonWheelTries == 9 -> {
                        // Tap center-top or slightly lower-right X used by some dialogs
                        updateButton("■ TAP X2")
                        tap(w * 0.84f, h * 0.24f) {
                            isBusy = false
                            scheduleNext(1500)
                        }
                    }
                    nonWheelTries >= 14 && autoRestart() -> {
                        nonWheelTries = 0
                        closeAndReopenGame()
                    }
                    else -> {
                        updateButton("■ POPUP?")
                        isBusy = false
                        scheduleNext(2000)
                    }
                }
            }
            .addOnFailureListener {
                if (!bmp.isRecycled) bmp.recycle()
                isBusy = false
                scheduleNext(1000)
            }
    }

    private fun closeAndReopenGame() {
        isRestarting = true
        updateButton("■ KILLING")
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${targetPkg()}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(intent)
            handler.postDelayed({ clickForceStopStep(1) }, 900)
        } catch (_: Throwable) {
            finishRestart()
        }
    }

    private fun clickForceStopStep(step: Int) {
        if (!isRunning) { isRestarting = false; isBusy = false; return }
        val root = rootInActiveWindow
        val labels = if (step == 1) listOf("FORCE STOP", "FORCE CLOSE") else listOf("OK", "FORCE STOP")
        if (root != null && clickNodeByText(root, labels)) {
            if (step == 1) {
                handler.postDelayed({ clickForceStopStep(2) }, 700)
            } else {
                handler.postDelayed({ finishRestart() }, 900)
            }
        } else {
            finishRestart()
        }
    }

    private fun clickNodeByText(root: AccessibilityNodeInfo, labels: List<String>): Boolean {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        while (q.isNotEmpty()) {
            val n = q.removeFirst()
            val t = (n.text?.toString() ?: "").uppercase().trim()
            if (t in labels && n.isEnabled) {
                var target: AccessibilityNodeInfo? = n
                while (target != null && !target.isClickable) target = target.parent
                if (target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return true
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return false
    }

    private fun finishRestart() {
        triedBySig.clear()
        currentWheelSig = ""
        pendingSig = ""
        pendingSigCount = 0
        resetSearchCounters()
        launchTargetGame()
        handler.postDelayed({
            isRestarting = false
            isBusy = false
            if (isRunning) scheduleNext(3500)
        }, 2500)
    }

    private fun launchTargetGame() {
        try {
            val i = packageManager.getLaunchIntentForPackage(targetPkg())
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                startActivity(i)
            }
        } catch (_: Throwable) {}
    }
}
