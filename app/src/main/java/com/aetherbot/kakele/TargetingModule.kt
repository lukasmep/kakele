package com.aetherbot.kakele

import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.hypot

/**
 * v142 (Fase 2 - Modularização): Módulo dedicado de Targeting & Blacklist.
 * Gerencia lista de criaturas ignoradas (fuzzy matching com Levenshtein) e blacklist de spots inacessíveis.
 */
class TargetingModule {

    private data class IgnoredSpot(
        val x: Float,
        val y: Float,
        val untilMs: Long
    )

    @Volatile
    private var ignoredCreatureNames: List<String> = emptyList()
    private val ignoredSpots = mutableListOf<IgnoredSpot>()

    fun setIgnoredCreatureNamesRaw(rawCsv: String) {
        ignoredCreatureNames = rawCsv.split(",", ";", "\n")
            .map { normalizeCreatureName(it) }
            .filter { it.length >= 2 }
            .distinct()
    }

    fun hasIgnoredCreatures(): Boolean = ignoredCreatureNames.isNotEmpty()

    fun normalizeCreatureName(s: String): String {
        val noAccent = Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(Regex("""\p{InCombiningDiacriticalMarks}+"""), "")
        return noAccent.lowercase()
            .replace('0', 'o')
            .replace('1', 'l')
            .replace(Regex("""[^a-z\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    fun levenshteinDist(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val cur = IntArray(b.length + 1)
        for (i in a.indices) {
            cur[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                cur[j + 1] = minOf(cur[j] + 1, prev[j + 1] + 1, prev[j] + cost)
            }
            for (j in cur.indices) prev[j] = cur[j]
        }
        return prev[b.length]
    }

    fun isCreatureNameIgnored(rawOcr: String): Boolean {
        val list = ignoredCreatureNames
        if (list.isEmpty() || rawOcr.isBlank()) return false
        val norm = normalizeCreatureName(rawOcr)
        if (norm.length < 2) return false
        val words = norm.split(" ").filter { it.length >= 3 }
        for (ign in list) {
            if (norm.contains(ign)) return true
            if (ign.length >= 4 && norm.contains(ign.substring(0, ign.length - 1))) return true
            if (ign.length >= 4 && norm.contains(ign.substring(1))) return true
            val maxErr = if (ign.length >= 5) 2 else 1
            for (w in words) {
                if (abs(w.length - ign.length) <= 1 && levenshteinDist(w, ign) <= maxErr) {
                    return true
                }
            }
        }
        return false
    }

    fun blacklistSpot(x: Float, y: Float, untilMs: Long) {
        ignoredSpots.add(IgnoredSpot(x, y, untilMs))
    }

    fun isSpotBlacklisted(x: Float, y: Float, tileSize: Float): Boolean {
        val radius = tileSize * 1.75f
        return ignoredSpots.any { hypot((it.x - x).toDouble(), (it.y - y).toDouble()) < radius }
    }

    fun pruneExpiredSpots(nowMs: Long) {
        ignoredSpots.removeAll { it.untilMs <= nowMs }
    }

    fun clearSpots() {
        ignoredSpots.clear()
    }
}
