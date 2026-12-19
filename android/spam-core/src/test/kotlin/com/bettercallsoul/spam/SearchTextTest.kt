package com.bettercallsoul.spam

import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SearchTextTest {
    @Test
    fun lettersIgnoreCaseAndTurkishMarks() {
        assertEquals(7..8, SearchText.find("İphone Solid", "so"))
        assertEquals(0..4, SearchText.find("Şahin", "sahin"))
        assertEquals(0..3, SearchText.find("ELİF Kaya", "elif"))
        assertEquals(0..2, SearchText.find("Işık", "isi"))
        assertEquals(4..7, SearchText.find("Can Öztürk", "oztu"))
    }

    @Test
    fun foldKeepsPositions() {
        val text = "İğne Şüphe Çöp"
        assertEquals(text.length, SearchText.fold(text).length)
    }

    @Test
    fun digitsMatchAcrossFormatting() {
        assertEquals(4..6, SearchText.find("+90 532 410 27 85", "532"))
        assertEquals(4..9, SearchText.find("+90 532 410", "53241"))
    }

    @Test
    fun aLeadingZeroOrCountryCodeStillMatches() {
        assertEquals(2..6, SearchText.find("+90 532 410 27 85", "0532"))
        assertEquals(1..3, SearchText.find("0532 410 27 85", "90532"))
    }

    @Test
    fun noMatch() {
        assertNull(SearchText.find("Elif Kaya", "zey"))
        assertNull(SearchText.find("0532 410 27 85", "99"))
        assertNull(SearchText.find("Elif", "   "))
        assertNull(SearchText.find("0532", "ali 5"))
    }

    @Test
    fun wordsInAnyOrder() {
        assertEquals(SearchText.Match.Whole, SearchText.match("Kamil Yeşil", "kamil yesil"))
        assertEquals(SearchText.Match.Words, SearchText.match("Kamil Yeşil", "Yeşil Kamil"))
        assertEquals(SearchText.Match.WordStarts, SearchText.match("Kamil Yeşil", "ye kam"))
        assertEquals(SearchText.Match.Inside, SearchText.match("Kamil Yeşil", "şil ami"))
        assertNull(SearchText.match("Kamil Yeşil", "Yeşil Ali"))
        assertNull(SearchText.match("Kamil Yeşil", "  "))
    }

    @Test
    fun theBestMatchComesFirst() {
        val names = listOf("Vuralim", "Alim Can", "Ali Can", "Ali")
        assertEquals(listOf("Ali", "Ali Can", "Alim Can", "Vuralim"), names.sortedBy { SearchText.match(it, "ali") })
    }

    @Test
    fun aNumberStaysOneWord() {
        assertEquals(listOf("0532 100"), SearchText.words(" 0532 100 "))
        assertEquals(SearchText.Match.Whole, SearchText.match("+90 532 100 00 01", "0532 100 0001"))
        assertFalse(SearchText.matches(listOf("+90 532 999 10 00"), "0532 100"))
    }

    @Test
    fun wordsSpreadOverTheFields() {
        assertTrue(SearchText.matches(listOf("Ali Can", "Tesisatçı"), "tesisat ali"))
        assertTrue(SearchText.matches(listOf("Ali", "+905321000001"), "ali 532"))
        assertFalse(SearchText.matches(listOf("Ali", "+905321000001"), "ali 5"))
        assertTrue(SearchText.matches(listOf("Ali 5", "+905321000001"), "5 ali"))
    }

    @Test
    fun highlightsEachWord() {
        assertEquals(listOf(6..10, 0..4), SearchText.ranges("Kamil Yeşil", "yesil kamil"))
        assertEquals(listOf(0..10), SearchText.ranges("Kamil Yeşil", "kamil yesil"))
    }
}
