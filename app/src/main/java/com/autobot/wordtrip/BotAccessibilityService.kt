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
import kotlin.math.hypot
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

    @Volatile
    private var isBusy = false
    @Volatile
    private var isRestarting = false
    @Volatile
    private var lastBusyMs = 0L

    // Level & anti-repeat state
    private var currentWheelSig = ""
    private var currentWheel: WheelInfo? = null
    private var currentAllTiles: List<WheelTile> = emptyList()
    private var pendingSig = ""
    private var pendingSigCount = 0
    private val triedBySig = LinkedHashMap<String, HashSet<String>>() // LRU up to 8 signatures
    private var currentTier = 1
    private var ignoreBoardFilter = false
    private var confusionTried = false
    private var shuffleCount = 0
    private var nonWheelTries = 0
    private var outsidePkgCount = 0
    private var ocrMissCount = 0
    private var lastEmptyBoxCount = -1
    private var lastProgressMs = 0L
    private var levelStartMs = 0L

    // Watchdog prevents permanent freeze if an OS callback or gesture drops
    private val watchdog = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val now = System.currentTimeMillis()
            if (isBusy && !isRestarting && lastBusyMs > 0L && (now - lastBusyMs) > 14_000L) {
                isBusy = false
                lastBusyMs = now
                updateButton("■ RECOVER")
                handler.postDelayed({ tick() }, 300)
            }
            handler.postDelayed(this, 3000L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AnagramEngine.preload(this)
        setupFloatingButton()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Deterministic polling loop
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
    private fun autoRestart() = prefs().getBoolean("auto_restart", false)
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
            textSize = 12.5f
            setPadding(24, 14, 24, 14)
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
            x = 20
            y = 220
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
        lastBusyMs = System.currentTimeMillis()
        triedBySig.clear()
        currentWheelSig = ""
        pendingSig = ""
        pendingSigCount = 0
        outsidePkgCount = 0
        nonWheelTries = 0
        ocrMissCount = 0
        resetSearchCounters()
        acquireWakeLock()
        updateButton("■ SCAN...", true)
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, 3000L)
        scheduleNext(300)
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

    private fun markIdle(nextDelayMs: Long) {
        isBusy = false
        lastBusyMs = System.currentTimeMillis()
        scheduleNext(nextDelayMs)
    }

    private fun isIgnoredSystemPkg(pkg: String): Boolean {
        return pkg.isEmpty() ||
            pkg == "com.android.systemui" ||
            pkg == packageName ||
            pkg.startsWith("com.coloros.") ||
            pkg.startsWith("com.oppo.") ||
            pkg.startsWith("com.oplus.") ||
            pkg.startsWith("com.miui.") ||
            pkg == "android"
    }

    private fun tick() {
        if (!isRunning || isBusy || isRestarting) return
        isBusy = true
        lastBusyMs = System.currentTimeMillis()

        // 1. Check if we accidentally left the game (require 2 consecutive ticks to avoid ColorOS flicker)
        val pkg = try { rootInActiveWindow?.packageName?.toString() ?: "" } catch (_: Throwable) { "" }
        val target = targetPkg()
        if (!isIgnoredSystemPkg(pkg) && pkg != target) {
            outsidePkgCount++
            if (outsidePkgCount >= 2) {
                outsidePkgCount = 0
                updateButton("■ RETURN")
                performGlobalAction(GLOBAL_ACTION_BACK)
                handler.postDelayed({
                    if (isRunning) {
                        launchTargetGame()
                        markIdle(2200)
                    }
                }, 600)
                return
            }
        } else {
            outsidePkgCount = 0
        }

        if (!AnagramEngine.isLoaded) {
            updateButton("■ DICT...")
            markIdle(600)
            return
        }

        captureScreen { bmp ->
            if (bmp == null || !isRunning) {
                if (isRunning) {
                    updateButton("■ NO CAP")
                    markIdle(1000)
                } else {
                    isBusy = false
                }
                return@captureScreen
            }
            processFrame(bmp)
        }
    }

    private fun captureScreen(cb: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(res: ScreenshotResult) {
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(res.hardwareBuffer, res.colorSpace)
                            res.hardwareBuffer.close()
                            val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                            hw?.recycle()
                            cb(soft)
                        } catch (_: Throwable) {
                            cb(null)
                        }
                    }
                    override fun onFailure(errorCode: Int) {
                        cb(null)
                    }
                })
            } catch (_: Throwable) {
                cb(null)
            }
        } else {
            cb(ScreenCaptureService.captureBitmap())
        }
    }

    private fun processFrame(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height

        bgExec.execute {
            try {
                val wheel = WheelDetector.detectWheel(bmp)
                val blobs = if (wheel != null) WheelDetector.extractLetterBlobs(bmp, wheel) else emptyList()

                if (wheel == null || blobs.size < 3 || blobs.size > 10) {
                    val info = if (wheel == null) "W:0" else "B:${blobs.size}"
                    handler.post {
                        updateButton("■ $info")
                        handleNonWheelScreen(bmp, w, h)
                    }
                    return@execute
                }

                nonWheelTries = 0
                if (levelStartMs == 0L) {
                    val now = System.currentTimeMillis()
                    levelStartMs = now
                    lastProgressMs = now
                }

                // Upper board crop for revealed-letter OCR
                val yStart = (h * 0.095f).toInt().coerceAtLeast(0)
                val wheelTop = (wheel.cy - wheel.radius - h * 0.015f).toInt()
                val yEnd = min(wheelTop, (h * 0.56f).toInt()).coerceAtMost(h)
                val upperCrop = if (yEnd - yStart > 40) Bitmap.createBitmap(bmp, 0, yStart, w, yEnd - yStart) else null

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
                        try {
                            val board = BoardScanner.scanBoard(bmp, wheel, upperText, yStart)
                            if (!bmp.isRecycled) bmp.recycle()
                            handler.post {
                                if (isRunning) {
                            currentWheel = wheel
                            currentAllTiles = wheelTiles
                            handleWheelAndBoard(wheelTiles, blobs.size, board, w, h)
                        }
                                else isBusy = false
                            }
                        } catch (_: Throwable) {
                            if (!bmp.isRecycled) bmp.recycle()
                            handler.post {
                                updateButton("■ ERR B")
                                markIdle(900)
                            }
                        }
                    }
                }

                readBlobsWithFallback(bmp, wheel, blobs) { tiles ->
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
            } catch (_: Throwable) {
                if (!bmp.isRecycled) bmp.recycle()
                handler.post {
                    updateButton("■ ERR F")
                    markIdle(900)
                }
            }
        }
    }

    private fun readBlobsWithFallback(
        bmp: Bitmap,
        wheel: WheelInfo,
        blobs: List<LetterBlob>,
        cb: (List<WheelTile>) -> Unit
    ) {
        val results = arrayOfNulls<WheelTile>(blobs.size)
        val remaining = AtomicInteger(blobs.size)

        blobs.forEachIndexed { idx, blob ->
            val crop = try { WheelDetector.cropCrispLetter(bmp, blob.box) } catch (_: Throwable) { null }
            if (crop == null) {
                if (remaining.decrementAndGet() == 0) finishBlobOcr(bmp, wheel, blobs, results, cb)
                return@forEachIndexed
            }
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
                        finishBlobOcr(bmp, wheel, blobs, results, cb)
                    }
                }
        }
    }

    private fun finishBlobOcr(
        bmp: Bitmap,
        wheel: WheelInfo,
        blobs: List<LetterBlob>,
        results: Array<WheelTile?>,
        cb: (List<WheelTile>) -> Unit
    ) {
        val missingIndices = blobs.indices.filter { results[it] == null }
        if (missingIndices.isEmpty()) {
            cb(results.filterNotNull())
            return
        }

        // Fallback: OCR the entire binarized wheel and match nearest symbol/element to missing blobs
        bgExec.execute {
            val triple = try { WheelDetector.cropBinarizedWheel(bmp, wheel) } catch (_: Throwable) { null }
            if (triple == null) {
                cb(results.filterNotNull())
                return@execute
            }
            val (wCrop, ox, oy) = triple
            recognizer.process(InputImage.fromBitmap(wCrop, 0))
                .addOnSuccessListener { text ->
                    val elems = ArrayList<Triple<Char, Float, Float>>()
                    for (block in text.textBlocks) {
                        for (line in block.lines) {
                            for (el in line.elements) {
                                val box = el.boundingBox ?: continue
                                val raw = el.text.trim().uppercase()
                                if (raw.length == 1) {
                                    val ch = WheelDetector.cleanOcrChar(raw)
                                    if (ch != null) elems.add(Triple(ch, ox + box.exactCenterX(), oy + box.exactCenterY()))
                                } else {
                                    for (sym in el.symbols) {
                                        val sbox = sym.boundingBox ?: continue
                                        val ch = WheelDetector.cleanOcrChar(sym.text)
                                        if (ch != null) elems.add(Triple(ch, ox + sbox.exactCenterX(), oy + sbox.exactCenterY()))
                                    }
                                }
                            }
                        }
                    }
                    val maxDist = wheel.radius * 0.45f
                    for (mi in missingIndices) {
                        val b = blobs[mi]
                        val best = elems.minByOrNull { hypot((it.second - b.cx).toDouble(), (it.third - b.cy).toDouble()) }
                        if (best != null && hypot((best.second - b.cx).toDouble(), (best.third - b.cy).toDouble()) <= maxDist) {
                            results[mi] = WheelTile(mi, best.first, b.cx, b.cy)
                        }
                    }
                }
                .addOnCompleteListener {
                    if (!wCrop.isRecycled) wCrop.recycle()
                    cb(results.filterNotNull())
                }
        }
    }

    private fun handleWheelAndBoard(tiles: List<WheelTile>, blobCount: Int, board: BoardState, w: Int, h: Int) {
        if (tiles.size < 3) {
            ocrMissCount++
            updateButton("■ B:$blobCount OCR:${tiles.size}")
            if (ocrMissCount >= 2) {
                ocrMissCount = 0
                tap(w * 0.095f, h * 0.585f) { markIdle(950) }
            } else {
                markIdle(700)
            }
            return
        }
        ocrMissCount = 0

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
                updateButton("■ CHK $sig")
                markIdle(450)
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
                if (currentTier > 1 && !ignoreBoardFilter) currentTier = 1
            }
        }

        val tried = getTriedSet(currentWheelSig)
        val stallMs = now - lastProgressMs

        if (board.emptyBoxCount == 0 && tried.isNotEmpty() && stallMs < 4000L) {
            updateButton("■ DONE?")
            markIdle(800)
            return
        }

        val useBoard = board.reliable && !ignoreBoardFilter
        val allowedLens = if (useBoard) board.neededLengths else emptySet()
        val slots = if (useBoard) board.slots else emptyList()
        val lenTag = if (allowedLens.isNotEmpty()) allowedLens.sorted().joinToString(",") else "ALL"

        // Tier 1 (Common 20k) -> Tier 2 (Full 172k)
        while (currentTier <= 2) {
            val words = AnagramEngine.findWords(
                tiles = tiles,
                tier = currentTier,
                allowedLengths = allowedLens,
                slots = slots,
                alreadyTried = tried
            )
            if (words.isNotEmpty()) {
                val batchSize = if (isFastMode()) 16 else 12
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

        // Recovery B: If board filter was active, relax it once
        if (board.reliable && !ignoreBoardFilter) {
            ignoreBoardFilter = true
            currentTier = 1
            confusionTried = false
            updateButton("■ ALL LEN")
            markIdle(250)
            return
        }

        // Recovery C: Tap Shuffle to re-read letters from new positions (NEVER clear triedWords!)
        if (shuffleCount < 2) {
            shuffleCount++
            currentTier = 1
            confusionTried = false
            ignoreBoardFilter = false
            updateButton("■ SHUFFLE")
            tap(w * 0.095f, h * 0.585f) { markIdle(950) }
            return
        }

        // Recovery D: Optional Hint tap
        if (autoHint() && stallMs < 160_000L) {
            updateButton("■ HINT")
            tap(w * 0.905f, h * 0.585f) {
                currentTier = 1
                ignoreBoardFilter = false
                markIdle(1400)
            }
            return
        }

        // Recovery E: Only force-stop if user explicitly enabled it AND stuck 3+ min
        if (autoRestart() && stallMs >= 180_000L) {
            updateButton("■ RESTART")
            closeAndReopenGame()
        } else {
            updateButton("■ WAIT (${stallMs / 1000}s)")
            markIdle(2500)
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
                if (out.size >= 16) return out
            }
        }
        return out
    }

    private fun executeWordPaths(paths: List<WordPath>, index: Int) {
        if (!isRunning) { isBusy = false; return }
        lastBusyMs = System.currentTimeMillis()
        if (index >= paths.size) {
            markIdle(if (isFastMode()) 800L else 1150L)
            return
        }
        val wp = paths[index]
        val fast = isFastMode()

        // Compute distance-scaled duration + per-letter dwell time for Unity 60Hz precision
        var totalDist = 0.0
        for (i in 1 until wp.tiles.size) {
            totalDist += hypot(
                (wp.tiles[i].x - wp.tiles[i - 1].x).toDouble(),
                (wp.tiles[i].y - wp.tiles[i - 1].y).toDouble()
            )
        }
        val dwellPerTile = if (fast) 55.0 else 85.0
        val msPerPx = if (fast) 0.16 else 0.24
        val dur = (wp.tiles.size * dwellPerTile + totalDist * msPerPx)
            .toLong()
            .coerceIn(if (fast) 280L else 400L, if (fast) 980L else 1350L)
        val gap = if (fast) 115L else 165L

        updateButton("■ ${wp.word} (${index + 1}/${paths.size})")
        multiSwipe(wp.tiles, dur) { ok ->
            if (!ok) updateButton("■ SWP FAIL")
            handler.postDelayed({ executeWordPaths(paths, index + 1) }, gap)
        }
    }

    /**
     * Precision multi-point swipe:
     * 1. Adds a tiny 5px micro-dwell diamond at each tile center so Android's uniform
     *    arc-length Path sampling spends extra ms inside every letter's hitbox.
     * 2. Curves slightly inward toward wheel center via quadTo if a segment passes too close
     *    to an unselected letter tile.
     */
    private fun multiSwipe(tiles: List<WheelTile>, durationMs: Long, onDone: (Boolean) -> Unit) {
        if (tiles.size < 2) { onDone(false); return }
        val wheel = currentWheel
        val allTiles = currentAllTiles
        val avoidRadius = if (wheel != null) (wheel.radius * 0.30f).coerceIn(28f, 68f) else 42f
        val d = 5f // micro-dwell diamond radius in px (well inside ~60px letter hitbox)

        fun addDwell(path: Path, x: Float, y: Float) {
            path.lineTo(x + d, y)
            path.lineTo(x, y + d)
            path.lineTo(x - d, y)
            path.lineTo(x, y)
        }

        val path = Path().apply {
            val t0 = tiles[0]
            moveTo(t0.x, t0.y)
            addDwell(this, t0.x, t0.y)

            for (i in 1 until tiles.size) {
                val a = tiles[i - 1]
                val b = tiles[i]

                // Check if segment A->B passes dangerously close to any unselected tile
                val hitsOther = allTiles.any { c ->
                    c.id != a.id && c.id != b.id &&
                        pointToSegmentDist(c.x, c.y, a.x, a.y, b.x, b.y) < avoidRadius
                }

                if (hitsOther && wheel != null) {
                    val mx = (a.x + b.x) * 0.5f
                    val my = (a.y + b.y) * 0.5f
                    // Pull control point 42% toward wheel center to cleanly dodge the obstacle letter
                    val ctrlX = mx + (wheel.cx - mx) * 0.42f
                    val ctrlY = my + (wheel.cy - my) * 0.42f
                    quadTo(ctrlX, ctrlY, b.x, b.y)
                } else {
                    lineTo(b.x, b.y)
                }
                addDwell(this, b.x, b.y)
            }
        }

        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val dispatched = try {
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) = onDone(true)
                override fun onCancelled(g: GestureDescription?) = onDone(false)
            }, handler)
        } catch (_: Throwable) {
            false
        }
        if (!dispatched) {
            onDone(false)
        }
    }

    private fun pointToSegmentDist(px: Float, py: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1f) return hypot((px - x1).toDouble(), (py - y1).toDouble()).toFloat()
        val t = (((px - x1) * dx + (py - y1) * dy) / lenSq).coerceIn(0f, 1f)
        val projX = x1 + t * dx
        val projY = y1 + t * dy
        return hypot((px - projX).toDouble(), (py - projY).toDouble()).toFloat()
    }

    private fun tap(x: Float, y: Float, onDone: () -> Unit) {
        lastBusyMs = System.currentTimeMillis()
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 70L))
            .build()
        val dispatched = try {
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) = onDone()
                override fun onCancelled(g: GestureDescription?) = onDone()
            }, handler)
        } catch (_: Throwable) {
            false
        }
        if (!dispatched) onDone()
    }

    private fun handleNonWheelScreen(bmp: Bitmap, w: Int, h: Int) {
        val nodeBtn = try { PopupKiller.findCloseNode(rootInActiveWindow, w, h) } catch (_: Throwable) { null }
        if (nodeBtn != null) {
            if (!bmp.isRecycled) bmp.recycle()
            nonWheelTries = 0
            updateButton("■ CLOSE X")
            tap(nodeBtn.x, nodeBtn.y) { markIdle(1000) }
            return
        }

        val mapBtn = if (nonWheelTries >= 1) {
            try { PopupKiller.findActiveMapNode(bmp, w, h) } catch (_: Throwable) { null }
        } else null
        if (mapBtn != null) {
            if (!bmp.isRecycled) bmp.recycle()
            nonWheelTries = 0
            updateButton("■ MAP LVL")
            tap(mapBtn.x, mapBtn.y) { markIdle(1600) }
            return
        }

        val img = InputImage.fromBitmap(bmp, 0)
        recognizer.process(img)
            .addOnSuccessListener { text ->
                if (!bmp.isRecycled) bmp.recycle()
                if (!isRunning) { isBusy = false; return@addOnSuccessListener }

                val btn = PopupKiller.findSafeButton(text, w, h)
                if (btn != null) {
                    nonWheelTries = 0
                    updateButton("■ ${btn.label.take(8)}")
                    tap(btn.x, btn.y) { markIdle(1300) }
                    return@addOnSuccessListener
                }

                nonWheelTries++
                when {
                    nonWheelTries in 1..3 -> {
                        updateButton("■ WAIT...")
                        markIdle(1400)
                    }
                    nonWheelTries == 4 || nonWheelTries == 7 || nonWheelTries == 10 -> {
                        updateButton("■ BACK")
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        markIdle(1500)
                    }
                    nonWheelTries == 5 || nonWheelTries == 8 -> {
                        updateButton("■ TAP X")
                        tap(w * 0.88f, h * 0.16f) { markIdle(1500) }
                    }
                    nonWheelTries == 6 || nonWheelTries == 9 -> {
                        updateButton("■ TAP X2")
                        tap(w * 0.84f, h * 0.24f) { markIdle(1500) }
                    }
                    nonWheelTries >= 14 && autoRestart() -> {
                        nonWheelTries = 0
                        closeAndReopenGame()
                    }
                    else -> {
                        updateButton("■ POPUP?")
                        markIdle(2000)
                    }
                }
            }
            .addOnFailureListener {
                if (!bmp.isRecycled) bmp.recycle()
                markIdle(1000)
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
            markIdle(3500)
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
