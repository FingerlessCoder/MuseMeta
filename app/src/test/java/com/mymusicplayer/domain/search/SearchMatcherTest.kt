package com.mymusicplayer.domain.search

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SearchMatcherTest {

    // --- normalize / tokenize -------------------------------------------------

    @Test
    fun `normalize lowercases strips diacritics and collapses whitespace`() {
        assertEquals("bjork", SearchMatcher.normalize("  Björk  "))
        assertEquals("cafe creme", SearchMatcher.normalize("Café   Crème"))
    }

    @Test
    fun `tokenize splits on whitespace and drops empty tokens`() {
        assertEquals(listOf("the", "beatles"), SearchMatcher.tokenize("  The   Beatles "))
        assertEquals(emptyList<String>(), SearchMatcher.tokenize("   "))
    }

    // --- case-insensitivity ---------------------------------------------------

    @Test
    fun `matches is case-insensitive`() {
        assertTrue(SearchMatcher.matches("The Beatles", SearchMatcher.tokenize("BEATLES")))
        assertTrue(SearchMatcher.matches("The Beatles", SearchMatcher.tokenize("beatles")))
    }

    @Test
    fun `rank is case-insensitive`() {
        val items = listOf("The Beatles", "Queen")
        assertEquals(
            listOf("The Beatles"),
            SearchMatcher.rank(items, "bEaTlEs") { it }
        )
    }

    // --- diacritics -----------------------------------------------------------

    @Test
    fun `matches is diacritic-insensitive`() {
        assertTrue(SearchMatcher.matches("Björk", SearchMatcher.tokenize("Bjork")))
        assertTrue(SearchMatcher.matches("Bjork", SearchMatcher.tokenize("Björk")))
    }

    @Test
    fun `rank finds accentless query against accented haystack`() {
        val items = listOf("Björk", "Sigur Rós")
        assertEquals(listOf("Björk"), SearchMatcher.rank(items, "bjork") { it })
    }

    // --- order independence / token-AND --------------------------------------

    @Test
    fun `matches is order-independent across tokens`() {
        assertTrue(SearchMatcher.matches("Help - The Beatles", SearchMatcher.tokenize("beatles help")))
        assertTrue(SearchMatcher.matches("Help - The Beatles", SearchMatcher.tokenize("help beatles")))
    }

    @Test
    fun `matches requires every token (AND)`() {
        assertFalse(SearchMatcher.matches("Help - The Beatles", SearchMatcher.tokenize("help queen")))
    }

    // --- loose subsequence fallback ------------------------------------------

    @Test
    fun `matchesLoose falls back to subsequence for tokens of length 3 or more`() {
        assertTrue(SearchMatcher.matchesLoose("Beatles", SearchMatcher.tokenize("bts")))
        // too short for the subsequence fallback and not a substring
        assertFalse(SearchMatcher.matchesLoose("Beatles", SearchMatcher.tokenize("bs")))
    }

    @Test
    fun `rank falls back to loose subsequence only when strict pass is empty`() {
        assertEquals(
            listOf("Beatles"),
            SearchMatcher.rank(listOf("Beatles", "Queen"), "bts") { it }
        )
    }

    @Test
    fun `rank prefers strict matches over loose ones`() {
        // "Beatles" contains "beat" contiguously (strict). "Bounce eat" only has the
        // characters of "beat" in order (loose), so it must be dropped from the result.
        val items = listOf("Bounce eat", "Beatles")
        assertEquals(listOf("Beatles"), SearchMatcher.rank(items, "beat") { it })
    }

    // --- empty / blank query --------------------------------------------------

    @Test
    fun `rank returns items unchanged for blank query`() {
        val items = listOf("A", "B", "C")
        assertTrue(items === SearchMatcher.rank(items, "   ") { it })
    }

    @Test
    fun `matches with empty tokens is always true`() {
        assertTrue(SearchMatcher.matches("anything", emptyList()))
    }

    // --- ranking --------------------------------------------------------------

    @Test
    fun `rank puts exact title first`() {
        val items = listOf("Help Yourself", "The Beatles - Help", "Help")
        assertEquals("Help", SearchMatcher.rank(items, "help") { it }.first())
    }

    @Test
    fun `score rewards exact match over mere containment`() {
        val tokens = SearchMatcher.tokenize("help")
        val exact = SearchMatcher.score("Help", "help", tokens)
        val contained = SearchMatcher.score("The Beatles - Help", "help", tokens)
        assertTrue(exact > contained)
    }
}
