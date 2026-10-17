package com.mymusicplayer.domain.search

import java.text.Normalizer
import java.util.Locale

/**
 * Pure-Kotlin fuzzy text matcher used by library search.
 *
 * Matching is:
 *  - case-insensitive ([Locale.ROOT]),
 *  - diacritic-insensitive (e.g. "Bjork" matches "Björk"),
 *  - order-independent across whitespace-separated query tokens,
 *  - with a loose subsequence fallback so "bts" still finds "Beatles".
 *
 * Deliberately free of Android imports so it can be unit-tested on the JVM.
 */
object SearchMatcher {

    private val DIACRITICS = Regex("\\p{Mn}+")
    private val WHITESPACE = Regex("\\s+")

    /**
     * Lowercases with [Locale.ROOT], strips diacritics, collapses whitespace runs to a single
     * space and trims.
     */
    fun normalize(input: String): String {
        val lowered = input.lowercase(Locale.ROOT)
        val decomposed = Normalizer.normalize(lowered, Normalizer.Form.NFD)
        val stripped = DIACRITICS.replace(decomposed, "")
        return WHITESPACE.replace(stripped, " ").trim()
    }

    /** Normalizes [query], splits on spaces and drops empty tokens. */
    fun tokenize(query: String): List<String> =
        normalize(query).split(' ').filter { it.isNotEmpty() }

    /**
     * True iff EVERY token is a contiguous substring of [normalize]d [haystack].
     * Empty [tokens] -> true.
     */
    fun matches(haystack: String, tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return true
        val normalizedHaystack = normalize(haystack)
        return tokens.all { normalizedHaystack.contains(it) }
    }

    /**
     * Like [matches], but a token that is not a contiguous substring may still match as a
     * SUBSEQUENCE (its characters appear in order) of the normalized haystack, and only when
     * the token is at least 3 characters long.
     */
    fun matchesLoose(haystack: String, tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return true
        val normalizedHaystack = normalize(haystack)
        return tokens.all { token ->
            normalizedHaystack.contains(token) ||
                (token.length >= 3 && isSubsequence(token, normalizedHaystack))
        }
    }

    /** Relevance score; higher is a better match. */
    fun score(haystack: String, query: String, tokens: List<String>): Int {
        val normalizedHaystack = normalize(haystack)
        val normalizedQuery = normalize(query)
        var total = 0
        if (normalizedQuery.isNotEmpty()) {
            if (normalizedHaystack == normalizedQuery) total += 1000
            if (normalizedHaystack.startsWith(normalizedQuery)) total += 500
            if (normalizedHaystack.contains(normalizedQuery)) total += 300
        }
        if (tokens.isNotEmpty()) {
            val words = normalizedHaystack.split(' ').filter { it.isNotEmpty() }
            for (token in tokens) {
                when {
                    words.any { it.startsWith(token) } -> total += 50
                    normalizedHaystack.contains(token) -> total += 10
                }
            }
        }
        return total - minOf(haystack.length, 200)
    }

    /**
     * Returns [items] ranked best-first (stable sort by [score] descending).
     *
     * @param query raw user query; tokenized once via [tokenize].
     * @param haystackOf extracts the searchable text for an item.
     *
     * Empty-token query (blank/whitespace) returns [items] unchanged.
     * Pass 1 keeps strict [matches] hits; only when that is empty does pass 2 fall back to
     * [matchesLoose] subsequence hits.
     */
    fun <T> rank(items: List<T>, query: String, haystackOf: (T) -> String): List<T> {
        val tokens = tokenize(query)
        if (tokens.isEmpty()) return items

        val strict = items.filter { matches(haystackOf(it), tokens) }
        val pool = strict.ifEmpty { items.filter { matchesLoose(haystackOf(it), tokens) } }
        if (pool.isEmpty()) return emptyList()
        return pool.sortedByDescending { score(haystackOf(it), query, tokens) }
    }

    private fun isSubsequence(token: String, haystack: String): Boolean {
        var index = 0
        for (ch in haystack) {
            if (index < token.length && ch == token[index]) index++
            if (index == token.length) return true
        }
        return index == token.length
    }
}
