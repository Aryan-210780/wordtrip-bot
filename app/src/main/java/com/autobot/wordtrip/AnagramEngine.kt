package com.autobot.wordtrip

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.concurrent.thread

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

                try {
                    appCtx.assets.open("common.txt").use { ins ->
                        BufferedReader(InputStreamReader(ins)).forEachLine { raw ->
                            val w = raw.trim()
                            if (w.length in 3..10 && commonSet.add(w)) {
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
                            if (w.length in 3..10 && w !in commonSet) {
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

    /**
     * Generates valid words from the wheel tiles (handles duplicate letters like two E's).
     * Tier 1: Common English words (ordered by rank/length).
     * Tier 2: Full dictionary words (ordered longest first).
     */
    fun findWords(
        tiles: List<WheelTile>,
        tier: Int,
        minLen: Int = 3,
        maxLen: Int = tiles.size.coerceAtMost(10),
        alreadyTried: Set<String> = emptySet()
    ): List<WordPath> {
        if (!isLoaded || tiles.size < 3) return emptyList()
        val avail = IntArray(26)
        for (t in tiles) {
            val idx = t.letter - 'A'
            if (idx in 0..25) avail[idx]++
        }

        val buckets = if (tier == 1) commonByLen else fullByLen
        val out = ArrayList<WordPath>(64)
        val scratch = IntArray(26)

        // Longer words first (clears main puzzle rows fastest)
        for (len in maxLen downTo minLen.coerceAtLeast(3)) {
            if (len > 10) continue
            val list = buckets[len]
            for (i in 0 until list.size) {
                val w = list[i]
                if (w in alreadyTried) continue
                if (canBuild(w, avail, scratch)) {
                    val path = mapWordToTiles(w, tiles)
                    if (path != null) {
                        out.add(WordPath(w, path, tier == 1))
                    }
                }
            }
        }
        return out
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

    private fun mapWordToTiles(word: String, tiles: List<WheelTile>): List<WheelTile>? {
        val used = BooleanArray(tiles.size)
        val res = ArrayList<WheelTile>(word.length)
        for (ch in word) {
            var foundIdx = -1
            for (i in tiles.indices) {
                if (!used[i] && tiles[i].letter == ch) {
                    foundIdx = i
                    break
                }
            }
            if (foundIdx == -1) return null
            used[foundIdx] = true
            res.add(tiles[foundIdx])
        }
        return res
    }
}
