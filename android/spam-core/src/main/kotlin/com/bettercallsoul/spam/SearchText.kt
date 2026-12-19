package com.bettercallsoul.spam

/**
 * Matching for the search screen. Letters compare without case or Turkish marks, so "sahin" finds
 * "Şahin"; digits compare however the number is written, so "0532" finds "+90 532 410 27 85".
 */
object SearchText {
    private const val COUNTRY = "90"
    private const val SHORTEST_TRIMMED = 3
    private const val SHORTEST_IN_NUMBER = 3
    private const val LINE_DIGITS = 10
    private val SPACES = Regex("\\s+")

    /** How well a text answers a search, the best first. */
    enum class Match { Whole, Words, WordStarts, Inside }

    /** What was typed, word by word; a phone number stays one, however it is spaced. */
    fun words(query: String): List<String> {
        val text = query.trim()
        if (text.isEmpty()) return emptyList()
        if (isNumber(text)) return listOf(text)
        val all = text.split(SPACES)
        return all.filter { word -> word.any(Char::isLetterOrDigit) }.ifEmpty { all }
    }

    /** Only digits and the marks written between them. */
    fun isNumber(text: String): Boolean = text.any(Char::isDigit) && text.all { it.isDigit() || it in " +-()" }

    /**
     * How [text] answers [query], or null when it doesn't: the whole of it, each word typed as a word
     * of its own, as the start of one, or somewhere inside. The order of the words doesn't matter.
     */
    fun match(text: String, query: String): Match? {
        val wanted = words(query).map(::fold)
        if (wanted.isEmpty()) return null
        val folded = fold(text.trim())
        if (folded == fold(query.trim()) || sameLine(text, query)) return Match.Whole
        val own = folded.split { !it.isLetterOrDigit() }
        return when {
            wanted.all { it in own } -> Match.Words
            wanted.all { word -> own.any { it.startsWith(word) } } -> Match.WordStarts
            find(text, query) != null || wanted.all { find(text, it) != null } -> Match.Inside
            else -> null
        }
    }

    /**
     * Whether [fields], taken together, have every word of [query]: a name may have one and its label
     * another. A digit or two beside other words says nothing about a phone number, so those are
     * looked for in the names only.
     */
    fun matches(fields: List<String>, query: String): Boolean {
        val wanted = words(query)
        if (wanted.isEmpty()) return false
        if (fields.any { find(it, query) != null }) return true
        if (wanted.size == 1) return fields.any { find(it, wanted[0]) != null }
        return wanted.all { word ->
            val short = isNumber(word) && word.count(Char::isDigit) < SHORTEST_IN_NUMBER
            fields.any { !(short && isNumber(it)) && find(it, word) != null }
        }
    }

    /** The parts of [text] to highlight for [query]: all of it together, else each word where it stands. */
    fun ranges(text: String, query: String): List<IntRange> =
        find(text, query)?.let(::listOf) ?: words(query).mapNotNull { findWord(text, it) }.distinct()

    /** Where a word begins with [word], else the first place it stands in. */
    private fun findWord(text: String, word: String): IntRange? {
        val folded = fold(text)
        val wanted = fold(word)
        var at = folded.indexOf(wanted)
        while (at >= 0) {
            if (at == 0 || !folded[at - 1].isLetterOrDigit()) return at until at + wanted.length
            at = folded.indexOf(wanted, at + 1)
        }
        return find(text, word)
    }

    private fun sameLine(text: String, query: String): Boolean {
        if (!isNumber(text) || !isNumber(query)) return false
        val one = text.filter(Char::isDigit)
        val other = query.filter(Char::isDigit)
        return one == other || (other.length >= LINE_DIGITS && one.takeLast(LINE_DIGITS) == other.takeLast(LINE_DIGITS))
    }

    private fun String.split(isGap: (Char) -> Boolean): List<String> =
        map { if (isGap(it)) ' ' else it }.joinToString("").split(' ').filter(String::isNotEmpty)

    /** The same digits as they may be written elsewhere: 0532... against +90 532..., or the reverse. */
    fun digitForms(query: String): List<String> {
        val typed = query.filter(Char::isDigit)
        return listOf(typed, typed.removePrefix("0"), typed.removePrefix(COUNTRY))
            .filter { it == typed || it.length >= SHORTEST_TRIMMED }
            .distinct()
    }

    /** One character for one, so a position in the folded text is the same position in the original. */
    fun fold(text: String): String = buildString(text.length) { text.forEach { append(foldChar(it)) } }

    private fun foldChar(char: Char): Char = when (char) {
        'İ', 'I', 'ı' -> 'i'
        'Ş', 'ş' -> 's'
        'Ç', 'ç' -> 'c'
        'Ğ', 'ğ' -> 'g'
        'Ü', 'ü' -> 'u'
        'Ö', 'ö' -> 'o'
        else -> char.lowercaseChar()
    }

    /** The part of [text] that [query] matches, to highlight it, or null when it doesn't match. */
    fun find(text: String, query: String): IntRange? {
        val wanted = fold(query.trim())
        if (wanted.isEmpty()) return null
        val at = fold(text).indexOf(wanted)
        return if (at >= 0) at until at + wanted.length else findDigits(text, query.trim())
    }

    private fun findDigits(text: String, query: String): IntRange? {
        if (!isNumber(query)) return null
        val positions = text.indices.filter { text[it].isDigit() }
        val digits = positions.joinToString("") { text[it].toString() }
        for (form in digitForms(query)) {
            val at = digits.indexOf(form)
            if (at >= 0) return positions[at]..positions[at + form.length - 1]
        }
        return null
    }
}
