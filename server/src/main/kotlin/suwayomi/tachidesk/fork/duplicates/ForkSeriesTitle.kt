/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.duplicates

import java.text.Normalizer
import java.util.Locale

/**
 * A manga title split into the parts that matter for matching.
 *
 * "Tower of God (Kami no Tou) 3" becomes base `tower of god`, ordinal 3 and alias `kami no tou`.
 * Nothing in here touches the database; it is pure so it can be tested without a server.
 */
data class SeriesTitle(
    val raw: String,
    /** Normalized title without brackets, season/part markers, edition noise and format words. */
    val base: String,
    /** Season / part / volume number written in the title, or null when the title states none. */
    val ordinal: Int?,
    /** Normalized alternative titles found in brackets (and, when asked for, in the description). */
    val aliases: Set<String>,
    /** True for light novel / novel markers; a novel never matches a comic. */
    val novel: Boolean,
    /** True when the season number is just a trailing number ("Foo 2"), not a marker word ("Season 2", "S2"). */
    val bareOrdinal: Boolean = false,
    /** Numeric id written at the end of the name ("... - [12345]"); the same id means the same manga. */
    val folderId: String? = null,
) {
    /** A title without a marker is the first season. */
    val effectiveOrdinal: Int get() = ordinal ?: 1

    val tokens: List<String> get() = if (base.isEmpty()) emptyList() else base.split(' ')

    /** Sorted words of the base title and its alternative titles; equal for "Foo (Bar)" and "FOO BAR". */
    val wordBag: List<String> get() = (tokens + aliases.flatMap { it.split(' ') }).sorted()

    /** Every normalized name this title can be found under. */
    val allNames: Set<String> get() = if (base.isEmpty()) aliases else aliases + base
}

object ForkSeriesTitle {
    private val bracketPattern = Regex("[(\\[{\\uFF08\\u3010\\u300C][^)\\]}\\uFF09\\u3011\\u300D]*[)\\]}\\uFF09\\u3011\\u300D]")
    private val folderIdPattern = Regex("\\[(\\d{3,})_?\\]\\s*$")
    private val apostrophes = Regex("['\\u2019\\u2018`\\u00B4]")
    private val compactMarker = Regex("^(s|season|part|pt|vol|volume|book|arc|cour|series)(\\d{1,2})$")
    private val ordinalSuffix = Regex("^(\\d{1,2})(st|nd|rd|th)$")
    private val aliasLabels =
        listOf("alternative", "alternate", "alt name", "alt title", "also known as", "aka", "a.k.a", "other name", "other title", "synonym")

    private val markers = setOf("season", "part", "vol", "volume", "book", "arc", "cour", "series", "s", "pt")
    private val romans = mapOf("ii" to 2, "iii" to 3, "iv" to 4, "vi" to 6, "vii" to 7, "viii" to 8, "ix" to 9)
    private val words =
        mapOf(
            "first" to 1,
            "second" to 2,
            "third" to 3,
            "fourth" to 4,
            "fifth" to 5,
            "sixth" to 6,
            "seventh" to 7,
            "eighth" to 8,
            "ninth" to 9,
            "tenth" to 10,
        )
    private val novelWords = setOf("novel", "novels", "ln", "lightnovel")
    private val editionNoise =
        (
            "official color colour colored coloured digital uncensored webtoon webtoons manga manhwa manhua comic comics " +
                "english raw raws en fan colorized remaster remastered"
        ).split(' ').toSet()

    fun parse(
        raw: String,
        descriptionAliases: Collection<String> = emptyList(),
    ): SeriesTitle {
        var novel = false
        val aliases = LinkedHashSet<String>()
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFKC).replace(apostrophes, "")
        val idMatch = folderIdPattern.find(normalized)
        val folderId = idMatch?.let { it.groupValues[1].trimStart('0').ifEmpty { "0" } }
        val prepared = if (folderId == null) normalized else normalized.replace(folderIdPattern, "")
        // A bracket group is dropped when it is only noise, kept in place when it is a marker ("(Season 2)"),
        // and otherwise remembered as an alternative title ("(Kami no Tou)").
        val outside =
            bracketPattern.replace(prepared) { match ->
                val inner = match.value.substring(1, match.value.length - 1)
                val innerWords = split(inner)
                val noise = innerWords.all { it in editionNoise || it in novelWords || isYear(it) }
                if (noise && innerWords.any { it in novelWords }) novel = true
                if (noise) {
                    " "
                } else if (markerOnly(innerWords)) {
                    " $inner "
                } else {
                    aliases += innerWords.joinToString(" ")
                    " "
                }
            }
        var parts = split(outside)
        if (parts.isEmpty() && aliases.isNotEmpty()) {
            parts = aliases.first().split(' ')
            aliases.remove(aliases.first())
        }
        if (parts.any { it in novelWords }) {
            novel = true
            parts = parts.filterNot { it in novelWords || it == "light" }
        }
        val trimmed = parts.toMutableList()
        while (trimmed.size > 1 && trimmed.last() in editionNoise) trimmed.removeAt(trimmed.size - 1)

        val kept = ArrayList<String>()
        var ordinal: Int? = null
        var bare = false
        var i = 0
        while (i < trimmed.size) {
            val consumed = markerAt(trimmed, i, kept)
            if (consumed == null) {
                kept += trimmed[i]
                i++
            } else {
                ordinal = consumed.first
                bare = consumed.second == 1 && !compactMarker.matches(trimmed[i])
                i += consumed.second
            }
        }
        descriptionAliases.map { split(it).joinToString(" ") }.filter { it.length >= 3 }.forEach { aliases += it }
        val base = kept.joinToString(" ")
        aliases.remove(base)
        return SeriesTitle(raw, base, ordinal, aliases, novel, bare, folderId)
    }

    /** Alternative titles listed in a description ("Alternative names: ...", "Also known as: ..."). */
    fun descriptionAliases(description: String?): List<String> {
        if (description.isNullOrBlank()) return emptyList()
        val found = LinkedHashSet<String>()
        description.lineSequence().take(40).forEach { line ->
            val head = line.take(40).lowercase(Locale.ROOT)
            if (line.length < 400 && line.contains(':') && aliasLabels.any { head.contains(it) }) {
                val rest = line.substringAfter(':')
                val manyKinds = rest.contains(';') || rest.contains('|') || rest.contains(" / ")
                val pieces = if (manyKinds) rest.split(';', '|', '/') else rest.split(',')
                pieces.map { it.trim().trim('*', '_', '"') }.filter { it.length in 3..120 }.forEach { found += it }
            }
        }
        return found.take(12)
    }

    private fun split(text: String): List<String> =
        Normalizer
            .normalize(text, Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotEmpty() }

    private fun isYear(word: String) = word.length == 4 && word.toIntOrNull()?.let { it in 1900..2100 } == true

    /** "(Season 2)", "[2]" and "(Part II)" mean a marker, not an alternative title. */
    private fun markerOnly(innerWords: List<String>): Boolean {
        val probe = ArrayList<String>()
        var i = 0
        while (i < innerWords.size) {
            val consumed = markerAt(innerWords, i, probe)
            if (consumed == null) return false
            i += consumed.second
        }
        return true
    }

    private fun number(word: String): Int? = word.toIntOrNull()?.takeIf { it in 1..99 } ?: romans[word] ?: words[word]

    /** Returns (ordinal, words consumed) when a season/part marker starts at [index], else null. */
    private fun markerAt(
        parts: List<String>,
        index: Int,
        kept: List<String>,
    ): Pair<Int, Int>? {
        val word = parts[index]
        val next = parts.getOrNull(index + 1)
        val compact = compactMarker.matchEntire(word)
        val suffix = ordinalSuffix.matchEntire(word)
        val nextNumber = if (next == null) null else number(next)
        val ownNumber = number(word) ?: suffix?.groupValues?.get(1)?.toInt()
        if (compact != null) return compact.groupValues[2].toInt() to 1
        if (word in markers && nextNumber != null) return nextNumber to 2
        val ordinalWord = suffix != null || words.containsKey(word)
        if (ordinalWord && next != null && next in markers && ownNumber != null) return ownNumber to 2
        val last = index == parts.size - 1
        if (last && kept.isNotEmpty() && isBareOrdinal(word, kept.last())) return number(word)?.let { it to 1 }
        return null
    }

    /** A trailing bare number counts as a season only for 2..19 or a roman numeral, and never after another number. */
    private fun isBareOrdinal(
        word: String,
        previous: String,
    ): Boolean {
        if (previous.toIntOrNull() != null) return false
        val value = word.toIntOrNull()
        return if (value != null) value in 2..19 else romans.containsKey(word)
    }
}
