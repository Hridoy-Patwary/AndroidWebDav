package com.example.webdav

import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

internal data class SearchMatch(
    val node: DavNodeHandle,
    val segments: List<String>,
    val matchPercent: Int,
)

/**
 * Computes a 0..100 fuzzy similarity percentage between a user [query] and a [fileName].
 * - Exact match (full name or stem without extension): 100%
 * - Substring / token / prefix matches score 60..98% depending on coverage
 * - Typos and partial sequences use normalized Levenshtein distance
 */
internal fun computeFuzzyMatchPercent(query: String, fileName: String): Int {
    val q = normalizeSearchText(query)
    if (q.isEmpty()) return 0
    val full = normalizeSearchText(fileName)
    val stem = normalizeSearchText(fileName.substringBeforeLast('.', fileName))
    if (full.isEmpty()) return 0

    // Exact match
    if (q == full || q == stem) return 100

    // Exact case-insensitive substring (ignoring punctuation/separators)
    val qCompact = q.replace(" ", "")
    val fullCompact = full.replace(" ", "")
    val stemCompact = stem.replace(" ", "")
    if (qCompact == stemCompact || qCompact == fullCompact) return 100

    if (stem.startsWith(q) || full.startsWith(q)) {
        val ratio = q.length.toDouble() / stem.length.coerceAtLeast(1)
        return (84.0 + ratio * 15.0).roundToInt().coerceIn(85, 99)
    }

    if (stem.contains(q) || full.contains(q) || stemCompact.contains(qCompact)) {
        val ratio = qCompact.length.toDouble() / stemCompact.length.coerceAtLeast(1)
        return (72.0 + ratio * 24.0).roundToInt().coerceIn(72, 98)
    }

    // Token-based scoring (multi-word OR + coverage ranking:
    // "honey bun" returns "honey_bun.mp4" highest, and also includes "honey_pie.mp4" & "fresh_bun.mp4")
    val qTokens = q.split(' ').filter { it.isNotEmpty() }.distinct()
    val nameTokens = stem.split(' ').filter { it.isNotEmpty() }
    if (qTokens.isNotEmpty() && nameTokens.isNotEmpty()) {
        var matchedSum = 0.0
        var strongMatches = 0
        var bestSingle = 0.0
        for (qt in qTokens) {
            var bestTokenScore = 0.0
            for (nt in nameTokens) {
                val s = when {
                    qt == nt -> 1.0
                    nt.startsWith(qt) -> 0.85 + 0.14 * (qt.length.toDouble() / nt.length.coerceAtLeast(1))
                    nt.contains(qt) -> 0.74 + 0.18 * (qt.length.toDouble() / nt.length.coerceAtLeast(1))
                    else -> tokenSimilarity(qt, nt)
                }
                if (s > bestTokenScore) bestTokenScore = s
            }
            if (bestTokenScore >= 0.74) strongMatches++
            if (bestTokenScore > bestSingle) bestSingle = bestTokenScore
            matchedSum += bestTokenScore
        }
        val tokenAvg = matchedSum / qTokens.size
        if (strongMatches == qTokens.size && qTokens.size > 1) {
            return (82.0 + tokenAvg * 15.0).roundToInt().coerceIn(82, 98)
        }
        if (tokenAvg >= 0.55) {
            return (tokenAvg * 96.0).roundToInt().coerceIn(0, 96)
        }
        // Multi-word OR match: if at least one word (length >= 2) matches clearly, include it!
        if (qTokens.size > 1 && strongMatches >= 1) {
            val coverage = strongMatches.toDouble() / qTokens.size.toDouble()
            return (42.0 + coverage * 36.0 + bestSingle * 8.0).roundToInt().coerceIn(42, 84)
        }
    }

    // Overall normalized Levenshtein similarity against stem and full name
    val stemSim = tokenSimilarity(qCompact, stemCompact)
    val fullSim = tokenSimilarity(qCompact, fullCompact)
    val bestSim = max(stemSim, fullSim)
    return (bestSim * 100.0).roundToInt().coerceIn(0, 99)
}

internal fun searchStorageByName(
    storage: DavStorage,
    query: String,
    baseSegments: List<String> = emptyList(),
    minMatchPercent: Int = 35,
    maxResults: Int = 100,
): List<SearchMatch> {
    val cleanQuery = query.trim()
    if (cleanQuery.isEmpty()) return emptyList()
    val matches = mutableListOf<SearchMatch>()
    var visited = 0
    val maxVisited = 4_000

    fun walk(node: DavNodeHandle?, segs: List<String>, depth: Int) {
        if (node == null || !node.info.isDirectory || depth > 12 || visited >= maxVisited) return
        val children = runCatching { node.listChildren() }.getOrDefault(emptyList())
        for (child in children) {
            if (visited >= maxVisited) return
            visited++
            val childSegs = segs + child.info.name
            val pct = computeFuzzyMatchPercent(cleanQuery, child.info.name)
            if (pct >= minMatchPercent) {
                matches.add(SearchMatch(node = child, segments = childSegs, matchPercent = pct))
            }
            if (child.info.isDirectory) {
                walk(child, childSegs, depth + 1)
            }
        }
    }

    walk(storage.resolve(baseSegments), baseSegments, depth = 0)
    return matches
        .sortedWith(compareByDescending<SearchMatch> { it.matchPercent }.thenBy { it.node.info.name.lowercase(Locale.US) })
        .take(maxResults.coerceIn(1, 200))
}

private fun normalizeSearchText(raw: String): String {
    return raw.lowercase(Locale.US)
        .replace(Regex("[_\\-.\\[\\](){}/\\\\]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}

private fun tokenSimilarity(a: String, b: String): Double {
    if (a.isEmpty() || b.isEmpty()) return 0.0
    if (a == b) return 1.0
    val maxLen = max(a.length, b.length)
    val dist = levenshteinDistance(a, b)
    return (1.0 - dist.toDouble() / maxLen.toDouble()).coerceIn(0.0, 1.0)
}

private fun levenshteinDistance(a: String, b: String): Int {
    val n = a.length
    val m = b.length
    if (n == 0) return m
    if (m == 0) return n
    var prev = IntArray(m + 1) { it }
    var curr = IntArray(m + 1)
    for (i in 1..n) {
        curr[0] = i
        val ca = a[i - 1]
        for (j in 1..m) {
            val cost = if (ca == b[j - 1]) 0 else 1
            curr[j] = minOf(
                curr[j - 1] + 1,
                prev[j] + 1,
                prev[j - 1] + cost,
            )
        }
        val tmp = prev
        prev = curr
        curr = tmp
    }
    return prev[m]
}
