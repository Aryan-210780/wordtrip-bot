package com.autobot.wordtrip

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.concurrent.thread
import kotlin.math.hypot

data class WheelTile(
    val id: Int,
    val letter: Char,
    val x: Float,
    val y: Float
)

data class WordPath(
    val word: String,
    val tiles: List<WheelTile>,
    val isCommon: Boolean
)

object AnagramEngine {
    private var commonByLen: Array<ArrayList<String>> = Array(11) { ArrayList() }
    private var fullByLen: Array<ArrayList<String>> = Array(11) { ArrayList() }

    private val COMMON_2_LETTER = listOf(
        "AM", "AN", "AS", "AT", "BE", "BY", "DO", "GO", "HE", "HI",
        "IF", "IN", "IS", "IT", "ME", "MY", "NO", "OF", "OH", "OK",
        "ON", "OR", "OX", "SO", "TO", "UP", "US", "WE", "AD", "AH",
        "AX", "EX", "HA", "HO", "ID", "LA", "LO", "MA", "OW", "PA",
        "PI", "UH", "UM", "YA", "YE", "YO"
    )

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    private var isLoading: Boolean = false

    @Volatile
    var totalWords: Int = 0
        private set

    fun preload(context: Context) {
        if (isLoaded || isLoading) return
        isLoading = true
        val appCtx = context.applicationContext
        thread(name = "wt-dict-loader", isDaemon = true) {
            try {
                val cBuckets = Array(11) { ArrayList<String>(4096) }
                val fBuckets = Array(11) { ArrayList<String>(24000) }
                val commonSet = HashSet<String>(22000)

                for (w2 in COMMON_2_LETTER) {
                    if (commonSet.add(w2)) cBuckets[2].add(w2)
                }

                try {
                    appCtx.assets.open("common.txt").use { ins ->
                        BufferedReader(InputStreamReader(ins)).forEachLine { raw ->
                            val w = raw.trim()
                            if (w.length in 2..10 && commonSet.add(w)) {
                                cBuckets[w.length].add(w)
                            }
                        }
                    }
                } catch (_: Throwable) {
                }

                var count = commonSet.size
                try {
                    appCtx.assets.open("words.txt").use { ins ->
                        BufferedReader(InputStreamReader(ins)).forEachLine { raw ->
                            val w = raw.trim()
                            if (w.length in 2..10 && w !in commonSet) {
                                fBuckets[w.length].add(w)
                                count++
                            }
                        }
                    }
                } catch (_: Throwable) {
                }

                commonByLen = cBuckets
                fullByLen = fBuckets
                totalWords = count
                isLoaded = true
            } finally {
                isLoading = false
            }
        }
    }

    fun findWords(
        tiles: List<WheelTile>,
        tier: Int,
        allowedLengths: Set<Int> = emptySet(),
        slots: List<BoardSlot> = emptyList(),
        alreadyTried: Set<String> = emptySet()
    ): List<WordPath> {
        if (!isLoaded || tiles.size < 2) return emptyList()
        val avail = IntArray(26)
        for (t in tiles) {
            val idx = t.letter - 'A'
            if (idx in 0..25) avail[idx]++
        }

        val maxTileLen = tiles.size.coerceAtMost(10)
        val lengthsToScan = if (allowedLengths.isNotEmpty()) {
            allowedLengths.filter { it in 2..maxTileLen }.sortedDescending()
        } else {
            // Without board filter, skip 2-letter spam when wheel has >= 5 letters
            val minL = if (tiles.size <= 4) 2 else 3
            (maxTileLen downTo minL).toList()
        }

        val buckets = if (tier == 1) commonByLen else fullByLen
        val prioritized = ArrayList<WordPath>(32)
        val normal = ArrayList<WordPath>(64)
        val scratch = IntArray(26)

        val slotsByLen = slots.groupBy { it.length }

        for (len in lengthsToScan) {
            val list = buckets[len]
            val lenSlots = slotsByLen[len].orEmpty()
            val constrainedPatterns = lenSlots.map { it.pattern }.filter { p -> p.any { it != '?' } }
            val hasWildcardSlot = lenSlots.any { s -> s.pattern.all { it == '?' } } || lenSlots.isEmpty()

            for (i in 0 until list.size) {
                val w = list[i]
                if (w in alreadyTried) continue
                if (!canBuild(w, avail, scratch)) continue

                val matchesConstrained = constrainedPatterns.any { pat -> matchesPattern(w, pat) }
                if (!matchesConstrained && !hasWildcardSlot) {
                    continue
                }

                val path = mapWordToTiles(w, tiles) ?: continue
                val wp = WordPath(w, path, tier == 1)
                if (matchesConstrained) prioritized.add(wp) else normal.add(wp)
            }
        }
        prioritized.addAll(normal)
        return prioritized
    }

    private fun matchesPattern(word: String, pattern: String): Boolean {
        if (word.length != pattern.length) return false
        for (i in word.indices) {
            val pc = pattern[i]
            if (pc != '?' && pc != word[i]) return false
        }
        return true
    }

    private fun canBuild(word: String, avail: IntArray, scratch: IntArray): Boolean {
        for (k in 0 until word.length) {
            val idx = word[k] - 'A'
            if (idx !in 0..25) return false
            if (avail[idx] == 0) return false
        }
        java.util.Arrays.fill(scratch, 0)
        for (k in 0 until word.length) {
            val idx = word[k] - 'A'
            scratch[idx]++
            if (scratch[idx] > avail[idx]) return false
        }
        return true
    }

    /**
     * Maps word letters to wheel tiles using greedy nearest-neighbor for duplicate letters
     * so swipe paths are shorter and cleaner (fewer accidental crossings).
     */
    private fun mapWordToTiles(word: String, tiles: List<WheelTile>): List<WheelTile>? {
        val used = BooleanArray(tiles.size)
        val res = ArrayList<WheelTile>(word.length)
        var prev: WheelTile? = null
        for (ch in word) {
            var bestIdx = -1
            var bestDist = Double.MAX_VALUE
            for (i in tiles.indices) {
                if (!used[i] && tiles[i].letter == ch) {
                    if (prev == null) {
                        bestIdx = i
                        break
                    }
                    val d = hypot((tiles[i].x - prev.x).toDouble(), (tiles[i].y - prev.y).toDouble())
                    if (d < bestDist) {
                        bestDist = d
                        bestIdx = i
                    }
                }
            }
            if (bestIdx == -1) return null
            used[bestIdx] = true
            val chosen = tiles[bestIdx]
            res.add(chosen)
            prev = chosen
        }
        return res
    }
}
