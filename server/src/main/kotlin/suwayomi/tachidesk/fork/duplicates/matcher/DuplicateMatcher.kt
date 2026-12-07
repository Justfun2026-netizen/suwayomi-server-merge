/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.duplicates.matcher

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/*
 * Evidence-based duplicate matcher (pure Kotlin, no database / GraphQL dependencies so it can be unit-tested and evaluated offline).
 *
 * Design (see the long comment on [DuplicateMatcher.score]):
 *  - every manga is reduced to a [MatchProfile]; the matcher never looks at the DB
 *  - a pair is scored by adding log-likelihood-ratio contributions from *independent evidence families*
 *    (title, author/artist, cover image, chapters, tracker ids, ...), starting from a low prior, then squashing with a logistic
 *    function; so 100 means "almost certainly the same series" instead of "weighted average of similar looking strings"
 *  - hard conflicts (different season/part number, novel vs. comic, different tracker ids for the same tracker) act as cannot-link
 *  - groups come from constrained average-linkage clustering, never from connected components, so one wrong edge cannot chain
 *    unrelated series together
 */

/** Everything the matcher needs to know about one library manga. All fields are optional except identity. */
class MatchProfile(
    val id: Int,
    val sourceId: Long,
    val title: String,
    val author: String? = null,
    val artist: String? = null,
    val description: String? = null,
    val url: String? = null,
    val chapterCount: Int = 0,
    val firstChapter: Float? = null,
    val lastChapter: Float? = null,
    /** 64-bit perceptual hash of the cover (see [CoverHash]); null when unknown. */
    val coverHash: Long? = null,
    /** "trackerId:remoteId" strings. */
    val trackerKeys: Set<String> = emptySet(),
)

/** Tunable behaviour. Multipliers scale the log-likelihood contribution of the corresponding evidence family. */
data class MatcherConfig(
    val possibleThreshold: Int = 74,
    val strongThreshold: Int = 88,
    val titleWeight: Double = 1.0,
    val aliasWeight: Double = 1.0,
    val authorWeight: Double = 1.0,
    val coverWeight: Double = 1.0,
    val chapterWeight: Double = 1.0,
    val trackerWeight: Double = 1.0,
    val urlWeight: Double = 1.0,
    val descriptionWeight: Double = 1.0,
    val useAliases: Boolean = true,
    val useContainment: Boolean = true,
    /**
     * Sources whose catalog may legitimately hold the same series more than once (the Local source is a folder tree the user
     * arranged). For every other source two entries are assumed to be different series unless the match is strong.
     */
    val unconstrainedSourceIds: Set<Long> = emptySet(),
    /**
     * Many sites publish one manga as several entries ("Title 1", "Title-2", "Title (Alt name) 3", one per release batch).
     * When true, entries of the same source are not penalised or blocked, and two entries whose titles are equal once the
     * trailing number / bracketed tags are removed are one series, not different seasons (across two sources only with
     * author / cover / tracker support). The price: a genuine numbered
     * sequel published by the same site ("Title 2") is merged with its predecessor too, so the setting can be turned off.
     */
    val mergeSameSourceParts: Boolean = true,
)

class Reason(
    val signal: String,
    val llr: Double,
    val detail: String,
)

class PairEvidence(
    val score: Int,
    val logOdds: Double,
    val reasons: List<Reason>,
    /** True when the pair must never end up in the same group (unless another stronger rule overrides it). */
    val cannotLink: Boolean,
    /** alias lines (from the manga descriptions) that carried the title match, if any */
    val matchedAliases: List<String> = emptyList(),
)

class ScoredPair(
    val a: Int,
    val b: Int,
    val evidence: PairEvidence,
)

class DuplicateGroup(
    val members: List<Int>,
    /** average pair score inside the group */
    val score: Int,
    /** lowest pair score inside the group */
    val minLink: Int,
    /** pairs inside the group that were not scored at or above the possible threshold directly */
    val weakPairs: List<Pair<Int, Int>>,
)

object CoverHash {
    /** dHash of an already decoded image given as luma (0..255) rows. Box-filtered to 9x8, 64 bit, compares horizontal neighbours. */
    fun dhashLuma(
        width: Int,
        height: Int,
        luma: (x: Int, y: Int) -> Int,
        crop: Double = 0.0,
    ): Long {
        val x0 = (width * crop).toInt()
        val y0 = (height * crop).toInt()
        val w = width - 2 * x0
        val h = height - 2 * y0
        if (w < 9 || h < 8) return 0L
        val cells = Array(8) { DoubleArray(9) }
        for (cy in 0 until 8) {
            val ya = y0 + cy * h / 8
            val yb = max(ya + 1, y0 + (cy + 1) * h / 8)
            for (cx in 0 until 9) {
                val xa = x0 + cx * w / 9
                val xb = max(xa + 1, x0 + (cx + 1) * w / 9)
                var sum = 0L
                var n = 0
                for (y in ya until yb) {
                    for (x in xa until xb) {
                        sum += luma(x, y)
                        n++
                    }
                }
                cells[cy][cx] = if (n == 0) 0.0 else sum.toDouble() / n
            }
        }
        var bits = 0L
        var i = 0
        for (cy in 0 until 8) {
            for (cx in 0 until 8) {
                if (cells[cy][cx] > cells[cy][cx + 1]) bits = bits or (1L shl i)
                i++
            }
        }
        return bits
    }

    /** Decodes JPEG/PNG/WebP(if a reader is installed) bytes. Returns null when the image cannot be decoded or carries no information. */
    fun dhash(bytes: ByteArray): Long? =
        try {
            val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(bytes)) ?: return null
            val w = img.width
            val h = img.height
            val luma =
                { x: Int, y: Int ->
                    val rgb = img.getRGB(x, y)
                    (((rgb shr 16) and 0xff) * 299 + ((rgb shr 8) and 0xff) * 587 + (rgb and 0xff) * 114) / 1000
                }
            val hash = dhashLuma(w, h, luma, crop = 0.05)
            val ones = java.lang.Long.bitCount(hash)
            if (ones < 10 || ones > 54) null else hash // flat / placeholder images carry no identity information
        } catch (_: Throwable) {
            null
        }

    fun distance(
        a: Long,
        b: Long,
    ): Int = java.lang.Long.bitCount(a xor b)
}

class DuplicateMatcher(
    profiles: List<MatchProfile>,
    private val config: MatcherConfig = MatcherConfig(),
) {
    // ------------------------------------------------------------------------------------------------------------------ title model

    private enum class Format { NOVEL }

    private class Tok(
        val raw: String,
        val f: String,
        val stop: Boolean,
        val generic: Boolean,
    )

    private class Title(
        val raw: String,
        val toks: List<Tok>,
        val concat: String,
        val ordinal: Int?,
        val format: Format?,
        val hasCjk: Boolean,
        val edition: Boolean = false,
    ) {
        val empty get() = concat.isEmpty()
    }

    private class Prep(
        val p: MatchProfile,
        val primary: Title,
        val alts: List<Title>,
        val creators: Set<String>,
        val creatorsCjk: Set<String>,
        val shingles: Set<Int>,
        val slug: String?,
        val uuid: String?,
        val stems: List<Title>,
        /** readings with a trailing "word + number" removed: weaker than [stems], the word may be part of the name */
        val labels: List<Title>,
        /** the creator was read from the folder name, not from metadata */
        val creatorInferred: Boolean,
        /** the folder name was cut short by the file system (numeric id glued on without " - "): the last word is not reliable */
        val truncated: Boolean,
        /** folded tokens of the title without part markers and numbers, for prefix comparison of cut-off names */
        val flat: List<String>,
        /** content words of the folder-name title (without creator prefix, numbers, part markers) */
        val body: Set<String>,
        var placeholderCover: Boolean = false,
    )

    private val preps: List<Prep>
    private val byId: Map<Int, Prep>
    private val tokenDf = HashMap<String, Int>()
    private val libSize: Int

    /**
     * Bracket tags that occur on many unrelated titles of this library ("(Digital)", "(Decensored)", "[Eng]", whatever the
     * scanner uses) are labels of the release, not part of the name: they are ignored like the built-in edition words.
     */
    private val commonTags: Set<String> = findCommonTags(profiles)

    /**
     * Words that stand right before a number in many entries of many different creators ("Dune 5", "Palm 0") are this library's
     * "vol" / "ch" words. Together with the usual ones (chapter, volume, no., #, episode; not "part": a "Part 3" is a work of its own) they mark where the series name ends and the chapter's own title begins.
     */
    private val partMarker: Regex = buildPartMarker(findLabelWords(profiles))

    private fun findLabelWords(profiles: List<MatchProfile>): Set<String> {
        val entries = HashMap<String, MutableSet<Int>>()
        val creators = HashMap<String, MutableSet<String>>()
        profiles.forEachIndexed { i, p ->
            val t = cleanTitle(Normalizer.normalize(p.title, Normalizer.Form.NFKC)).lowercase(Locale.ROOT)
            val who = p.author?.takeIf { it.isNotBlank() } ?: folderCreator(p.title) ?: "src${p.sourceId}"
            for (m in LABEL_BEFORE_NUMBER.findAll(t)) {
                val w = m.groupValues[1].trim('.', '\'')
                if (w.length < 2) continue
                entries.getOrPut(w) { HashSet() } += i
                creators.getOrPut(w) { HashSet() } += who
            }
        }
        return entries.filter { (w, e) -> e.size >= 5 && (creators[w]?.size ?: 0) >= 3 }.keys
    }

    private fun buildPartMarker(extra: Set<String>): Regex {
        val words = (listOf(PART_MARKER_WORDS) + extra.map { Regex.escape(it) }).joinToString("|")
        return Regex("(?<![\\p{L}\\p{N}])(?:$words)\\.?\\s*\\d", RegexOption.IGNORE_CASE)
    }

    private fun bracketKey(inner: String): String =
        Normalizer
            .normalize(inner, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter {
                it.isNotEmpty()
            }.joinToString(" ")

    private fun findCommonTags(profiles: List<MatchProfile>): Set<String> {
        val rests = HashMap<String, MutableSet<String>>()
        val counts = HashMap<String, Int>()
        for (p in profiles) {
            val t = cleanTitle(Normalizer.normalize(p.title, Normalizer.Form.NFKC)).lowercase(Locale.ROOT)
            val seen = HashSet<String>()
            for (m in bracketGroup.findAll(t)) {
                val key = bracketKey(m.value.substring(1, m.value.length - 1))
                if (key.isEmpty() || key.all { it.isDigit() || it == ' ' } || key.split(' ').size > 3 || !seen.add(key)) continue
                counts.merge(key, 1, Int::plus)
                rests.getOrPut(key) { HashSet() } +=
                    NUMBER_ANYWHERE
                        .replace(
                            t.replace(m.value, " "),
                            " ",
                        ).replace(Regex("[^\\p{L}\\s]"), "")
                        .replace(Regex("\\s+"), " ")
                        .trim()
            }
        }
        return counts.filter { (k, n) -> n >= 3 && (rests[k]?.size ?: 0) >= 3 }.keys
    }

    init {
        val built = profiles.map(::prepare)
        // token document frequency over distinct entries (primary + alias forms)
        for (p in built) {
            val seen = HashSet<String>()
            (listOf(p.primary) + p.alts).forEach { t -> t.toks.forEach { if (!it.stop) seen += it.f } }
            seen.forEach { tokenDf.merge(it, 1, Int::plus) }
        }
        libSize = built.size
        // description shingles that occur in many entries are boilerplate (scanlator ads, "no description", ...): drop them
        val shingleDf = HashMap<Int, Int>()
        built.forEach { p -> p.shingles.forEach { shingleDf.merge(it, 1, Int::plus) } }
        val maxDf = max(3, libSize / 20)
        preps =
            built.map { p ->
                Prep(
                    p.p,
                    p.primary,
                    p.alts,
                    p.creators,
                    p.creatorsCjk,
                    p.shingles
                        .filter {
                            (shingleDf[it] ?: 0) <= maxDf
                        }.toSet(),
                    p.slug,
                    p.uuid,
                    p.stems,
                    p.labels,
                    p.creatorInferred,
                    p.truncated,
                    p.flat,
                    p.body,
                )
            }
        byId = preps.associateBy { it.p.id }
        markPlaceholderCovers()
    }

    /** A cover hash shared by many entries with unrelated titles is a placeholder ("no cover") and is ignored. */
    private fun markPlaceholderCovers() {
        val withCover = preps.filter { it.p.coverHash != null }
        for (p in withCover) {
            val near = withCover.filter { it !== p && CoverHash.distance(it.p.coverHash!!, p.p.coverHash!!) <= 4 }
            if (near.size >= 5) {
                val distinctTitles = near.map { it.primary.concat }.toSet().size
                if (distinctTitles >= 4) p.placeholderCover = true
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------------ normalization

    private fun foldLatin(s: String): String {
        val nfd = Normalizer.normalize(s, Normalizer.Form.NFD)
        val sb = StringBuilder(nfd.length)
        var prevLatin = false
        for (ch in nfd) {
            if (Character.getType(ch) == Character.NON_SPACING_MARK.toInt() && prevLatin) continue
            prevLatin = ch in 'a'..'z'
            sb.append(ch)
        }
        return Normalizer.normalize(sb, Normalizer.Form.NFC)
    }

    private fun romajiFold(t: String): String =
        if (t.all { it in 'a'..'z' }) {
            t
                .replace(
                    "tsu",
                    "tu",
                ).replace("ou", "o")
                .replace("oo", "o")
                .replace("uu", "u")
                .replace("sh", "s")
                .replace("ch", "c")
                .replace("ji", "zi")
        } else {
            t
        }

    private fun isCjk(ch: Char): Boolean {
        val b = Character.UnicodeBlock.of(ch)
        return b == Character.UnicodeBlock.HIRAGANA ||
            b == Character.UnicodeBlock.KATAKANA ||
            b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            b == Character.UnicodeBlock.HANGUL_SYLLABLES ||
            b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            b == Character.UnicodeBlock.KATAKANA_PHONETIC_EXTENSIONS
    }

    /** Folder / gallery names carry a numeric id ("Title - [1234567]") and sometimes an empty creator ("- Title"); neither is part of the title. */
    private fun cleanTitle(raw: String): String =
        ID_TAG.replace(raw, "").trimEnd().let { t -> if (t.startsWith("-")) t.trimStart('-', ' ') else t }

    private fun parseTitle(rawInput: String): Title {
        var s = cleanTitle(Normalizer.normalize(rawInput, Normalizer.Form.NFKC)).lowercase(Locale.ROOT)
        // "Title-2", "Title (2)", "Title - copy": a folder/duplicate copy marker, not a season number
        COPY_SUFFIX.find(s)?.let { m ->
            if (m.range.first > 0 &&
                s.substring(0, m.range.first).isNotBlank()
            ) {
                s = s.substring(0, m.range.first)
            }
        }
        // "[Author] Title" / "[Circle] Title": a leading square-bracket tag names the author or group, not the work
        LEADING_TAG.find(s)?.let { m -> if (s.substring(m.range.last + 1).count(Char::isLetter) >= 2) s = s.substring(m.range.last + 1) }
        var format: Format? = null
        var edition = false
        // bracket groups that only carry edition/format noise are dropped, everything else keeps its content
        s =
            bracketGroup.replace(s) { m ->
                val inner = m.value.substring(1, m.value.length - 1)
                val words = inner.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
                if (words.isNotEmpty() && words.all { it in EDITION_NOISE || it in NOVEL_WORDS || YEAR.matches(it) }) {
                    if (words.any { it in NOVEL_WORDS }) format = Format.NOVEL
                    if (words.any { it in COLOR_WORDS }) edition = true
                    " "
                } else if (bracketKey(inner) in commonTags) {
                    " "
                } else {
                    " ${m.value.substring(1, m.value.length - 1)} "
                }
            }
        s = foldLatin(s.replace(Regex("['’‘`´]"), ""))
        val words = s.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.toMutableList()

        // novel / light novel markers
        if (words.any { it in NOVEL_WORDS }) {
            format = Format.NOVEL
            val drop = HashSet<Int>()
            for (k in words.indices) {
                if (words[k] in NOVEL_WORDS) drop += k
                if (words[k] == "light" && words.getOrNull(k + 1) in NOVEL_WORDS) drop += k
            }
            val remaining = words.filterIndexed { k, _ -> k !in drop }
            words.clear()
            words.addAll(remaining)
        }
        // trailing edition words ("... digital colored comics") only when they come last
        while (words.size > 1 && words.last() in EDITION_NOISE) {
            if (words.last() in COLOR_WORDS) edition = true
            words.removeAt(words.size - 1)
        }

        // ordinal (season / part / volume / trailing number)
        var ordinal: Int? = null
        var i = 0
        val kept = ArrayList<String>()
        while (i < words.size) {
            val w = words[i]
            val next = words.getOrNull(i + 1)
            val num = ordinalValue(next)
            val ordWord = ORDINAL_WORDS[w]
            when {
                w in ORDINAL_MARKERS && num != null -> {
                    ordinal = num
                    i += 2
                }

                // "2nd season", "second season"
                (ordWord != null || w.matches(Regex("\\d+(st|nd|rd|th)"))) && next in ORDINAL_MARKERS -> {
                    ordinal = ordWord ?: w.takeWhile { it.isDigit() }.toInt()
                    i += 2
                }

                i == words.size - 1 && kept.isNotEmpty() && (w.toIntOrNull()?.let { it in 2..19 } == true || w in ROMAN_ORDINALS) &&
                    kept.last().toIntOrNull() == null -> {
                    ordinal = ordinalValue(w)
                    i++
                }

                else -> {
                    kept += w
                    i++
                }
            }
        }
        val toks =
            kept.map { t ->
                Tok(t, romajiFold(t), t in STOPWORDS, t in GENERIC_TOKENS)
            }
        val concat = toks.filter { it.raw !in CONCAT_SKIP }.joinToString("") { it.f }
        return Title(rawInput, toks, concat, ordinal, format, rawInput.any(::isCjk), edition)
    }

    private fun ordinalValue(t: String?): Int? =
        when {
            t == null -> null
            t.toIntOrNull() != null -> t.toInt().takeIf { it in 1..99 }
            t in ROMAN_ORDINALS -> ROMAN_ORDINALS.indexOf(t) + 2
            ORDINAL_WORDS[t] != null -> ORDINAL_WORDS[t]
            else -> null
        }

    private fun extractAliases(description: String?): List<String> {
        if (description.isNullOrBlank()) return emptyList()
        val labels =
            "(?:alternative|alternate|alt)\\.? (?:names?|titles?)|also known as|aka|a\\.k\\.a\\.?|other (?:names?|titles?)|synonyms?|japanese|korean|chinese|romaji|romanized|native(?: title)?|original(?: title)?"
        val rx = Regex("(?im)^[\\s*_>•\\-]*(?:$labels)[*_]*\\s*[:：]\\s*[*_]*\\s*(.+)$")
        val out = LinkedHashSet<String>()
        for (m in rx.findAll(description)) {
            val rest = m.groupValues[1]
            val parts =
                if (rest.contains(';') || rest.contains('|') || rest.contains(" / ") || rest.contains('、')) {
                    rest.split(';', '|', '、', '/')
                } else {
                    rest.split(',')
                }
            parts.map { it.trim().trim('*', '_', '"', '“', '”') }.filter { it.length in 2..120 }.forEach { out += it }
            if (out.size >= 24) break
        }
        return out.take(16)
    }

    private fun folderCreator(title: String): String? {
        val t = cleanTitle(Normalizer.normalize(title, Normalizer.Form.NFKC)).replace(Regex("\\s+"), " ")
        val m = DASH.find(t) ?: return null
        val prefix = t.substring(0, m.range.first).trim()
        val words = prefix.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        if (words.isEmpty() || words.size > 6 || prefix.count(Char::isLetter) < 2) return null
        if (words.all { it in PART_WORDS || it in ORDINAL_MARKERS || it in EDITION_NOISE || it.all(Char::isDigit) }) return null
        if (t.substring(m.range.last + 1).count(Char::isLetter) < 2) return null
        return prefix
    }

    /**
     * The readings of a title with everything a site adds to split one manga into parts removed, so that the entries of one
     * series come out equal: bracketed tags and a trailing part marker ("Title 1", "Title-2", "Title ch 5", "Title no. 3",
     * "Title Zenpen", "Title - Copy"), every number inside the title ("Title 3 Subtitle 3", "Title 6-4", "Title 2by"), the
     * halves of a double title written with two spaces ("Romaji title  Other title"), and the text after an "Author - "
     * prefix. The first reading is always the whole title, so an entry without any of these only compares with others on equal
     * terms. Brackets are only dropped together with a part marker, so "Naruto (Shippuden)" stays what it is.
     */
    private fun partStems(
        title: String,
        labels: MutableList<String>,
        folderLike: Boolean,
    ): List<String> {
        val raw = cleanTitle(Normalizer.normalize(title, Normalizer.Form.NFKC))
        val out = LinkedHashSet<String>()
        val bodies = ArrayList<String>()
        bodies += raw
        DASH.find(raw)?.let { m ->
            // taken from the raw text so that the double spaces of a double title survive
            val tail = raw.substring(m.range.last + 1).trim()
            val words = tail.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
            if (tail.count(Char::isLetter) >= 2 &&
                words.any {
                    it !in PART_WORDS && it !in VARIANT_WORDS && it !in EDITION_NOISE && it !in ORDINAL_MARKERS &&
                        !it.all(Char::isDigit)
                }
            ) {
                bodies += tail
            }
        }
        for (body in bodies) {
            val one = body.replace(Regex("\\s+"), " ").trim()
            val halves = body.split(Regex("\\s{2,}")).map { it.trim() }.filter { it.isNotEmpty() }
            // the title as one reading, and (for a double title) every half that is long enough to identify the work
            val readings = ArrayList<String>()
            readings += one
            if (halves.size > 1) halves.filter { it.count(Char::isLetter) >= 8 && it.split(' ').size >= 2 }.forEach { readings += it }
            // the same words in another order ("A  B" vs "B A"), numbers aside
            val bag = stripNumbers(one).lowercase(Locale.ROOT).split(Regex("[^\\p{L}]+")).filter { it.isNotEmpty() }
            if (bag.size >= 6) labels += bag.sorted().joinToString(" ")
            for (r in readings) {
                val (stripped, removed) = stripParts(r)
                val base = if (removed && stripped.count(Char::isLetter) >= 2) stripped else r
                out += base
                val free = stripNumbers(base)
                if (free != base && free.count(Char::isLetter) >= 2) out += free
                // "Series ch 5 Title of this chapter" / "Series vol 3 Subtitle": the series name ends at the marker
                // (folder names only: on a website "Chapter 3: Arc name" is a work of its own, like "Part 3")
                if (folderLike) {
                    partMarker.find(r)?.let { m ->
                        val head = r.substring(0, m.range.first).trim().trimEnd('-', '–', '—', '_', ' ', ',', ':')
                        val core = DASH.find(head)?.let { d -> head.substring(d.range.last + 1).trim() } ?: head
                        if (core.count(Char::isLetter) >= 4) {
                            out += head
                            stripNumbers(head).takeIf { it != head && it.count(Char::isLetter) >= 4 }?.let { out += it }
                        }
                    }
                }
                // "Series 4 - Subtitle" / "Series - 3 - Subtitle": a bare number between dashes is the volume
                if (folderLike) {
                    NUMBER_DASH.find(r)?.let { m ->
                        val head = r.substring(0, m.range.first).trim().trimEnd('-', '–', '—', '_', ' ', ',', ':')
                        val core = DASH.find(head)?.let { d -> head.substring(d.range.last + 1).trim() } ?: head
                        if (core.count(Char::isLetter) >= 4) out += head
                    }
                }
                // "Title ~Volume subtitle~": the part before the first tilde names the series
                TILDE.find(r)?.let { m ->
                    val head = stripNumbers(r.substring(0, m.range.first).trim())
                    val core = DASH.find(head)?.let { d -> head.substring(d.range.last + 1).trim() } ?: head
                    if (core.count(Char::isLetter) >= 8 && core.split(' ').size >= 2) labels += head
                }
                // "Title Palm 0": a word standing right before the number can be the part label ("Vol", "Ch", or whatever the scanner used)
                LABEL_NUMBER.find(r)?.let { m ->
                    val head = r.substring(0, m.range.first).trim()
                    val core = DASH.find(head)?.let { d -> head.substring(d.range.last + 1).trim() } ?: head
                    if (core.count(Char::isLetter) >= 14 && core.split(' ').size >= 3) labels += head
                }
            }
        }
        return out.toList()
    }

    /** Removes bracket tags, copy markers, trailing part numbers and part words; the flag tells whether a part marker was there. */
    private fun stripParts(text: String): Pair<String, Boolean> {
        var t = BRACKETS.replace(text, " ").replace(Regex("\\s+"), " ").trim()
        var removed = LEADING_TAG.containsMatchIn(text)
        // "(Zenpen)" / "(Part 2)" style tags mark a part too
        for (m in BRACKETS.findAll(text)) {
            val words =
                m.value
                    .lowercase(Locale.ROOT)
                    .split(Regex("[^\\p{L}\\p{N}]+"))
                    .filter { it.isNotEmpty() }
            if (words.any { it in PART_WORDS } || bracketKey(m.value.substring(1, m.value.length - 1)) in commonTags) removed = true
        }
        repeat(3) {
            val low = t.lowercase(Locale.ROOT)
            val m = COPY_SUFFIX.find(low) ?: TRAILING_PART.find(t) ?: PART_WORD_SUFFIX.find(low)
            if (m != null && m.range.first > 0 && m.range.first <= t.length) {
                t = t.substring(0, m.range.first).trim().trimEnd('-', '–', '—', '_', ' ')
                removed = true
            }
        }
        return t to removed
    }

    /** Drops numbers wherever they stand: "Title 3 Sub 3", "Title 6-4", "Title 2by" (a number with a glued suffix of up to two letters). */
    private fun stripNumbers(text: String): String =
        NUMBER_ANYWHERE
            .replace(text, " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('-', '~', '.', ',', ' ')

    /**
     * "Tower of God (Kami no Tou)" is the title "Tower of God" with the alternate name "Kami no Tou"; both are offered as aliases.
     * Only round brackets count, and not when they start the title: "[Author] Title" names the creator, which says nothing about
     * the work (entries by one author would otherwise all "share an alias"). Years, edition tags, part words and sequel wording
     * in the brackets ("(2019)", "(Digital)", "(Zenpen)", "(Shippuden)") are not alternate names.
     */
    private fun titleParentheticalAliases(title: String): List<String> {
        val t = cleanTitle(Normalizer.normalize(title, Normalizer.Form.NFKC))
        val out = LinkedHashSet<String>()
        for (m in PAREN_GROUP.findAll(t)) {
            if (m.range.first == 0) continue
            val inner = m.groupValues[1].trim()
            if (bracketKey(inner) in commonTags) continue
            val words = inner.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
            if (words.isEmpty() || inner.length < 2) continue
            if (words.all { it in EDITION_NOISE || it in NOVEL_WORDS || it in PART_WORDS || it.all(Char::isDigit) }) continue
            if (words.any { it in VARIANT_WORDS || it in ORDINAL_MARKERS }) continue
            val rest = t.replaceRange(m.range, " ").replace(Regex("\\s+"), " ").trim()
            if (rest.count(Char::isLetter) >= 2) out += rest
            out += inner
        }
        return out.take(4)
    }

    private fun creatorKeys(
        author: String?,
        artist: String?,
    ): Pair<Set<String>, Set<String>> {
        val latin = HashSet<String>()
        val cjk = HashSet<String>()
        for (field in listOf(author, artist)) {
            if (field.isNullOrBlank()) continue
            for (name in field.split(',', ';', '&', '/', '、', '・', '+').flatMap { it.split(Regex("(?i)\\band\\b")) }) {
                val n = Normalizer.normalize(name, Normalizer.Form.NFKC).lowercase(Locale.ROOT).trim()
                if (n.length < 2 || n in UNKNOWN_CREATORS) continue
                if (n.any(::isCjk)) {
                    cjk += n.filter { it.isLetterOrDigit() }
                } else {
                    val f = foldLatin(n)
                    val toks = f.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }.map(::romajiFold)
                    if (toks.isEmpty() || toks.joinToString("") == "") continue
                    latin += toks.sorted().joinToString("")
                    latin += toks.joinToString("")
                }
            }
        }
        return latin to cjk
    }

    private fun shingles(description: String?): Set<Int> {
        if (description.isNullOrBlank()) return emptySet()
        val body = description.lines().filterNot { it.contains(':') && it.length < 200 && ALIAS_LINE.containsMatchIn(it) }.joinToString(" ")
        val words =
            Normalizer.normalize(body, Normalizer.Form.NFKC).lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+")).filter {
                it.isNotEmpty()
            }
        if (words.size < 20) return emptySet()
        val out = HashSet<Int>()
        for (i in 0..words.size - 5) out += words.subList(i, i + 5).joinToString(" ").hashCode()
        return out
    }

    private fun urlSlug(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val path = url.substringBefore('?').substringBefore('#')
        val segs = path.split('/').filter { it.isNotBlank() }.map { it.lowercase(Locale.ROOT) }
        val cand = segs.lastOrNull { it !in GENERIC_URL_SEGMENTS && it.any { c -> c in 'a'..'z' } && !UUID_RX.matches(it) } ?: return null
        var s = cand.replace(Regex("^\\d+-(en|ja|jp|ko|zh|es|fr|id|pt|ru|vi|th)-"), "").replace(Regex("^\\d+-"), "")
        s = s.replace(Regex("-[0-9a-f]{6,12}$"), "").replace(Regex("\\.(html?|php)$"), "")
        val toks = s.split('-', '_').filter { it.isNotEmpty() }
        return if (toks.size >= 2 && s.length >= 8) toks.joinToString("") else null
    }

    private class PrepBuild(
        val p: MatchProfile,
        val primary: Title,
        val alts: List<Title>,
        val creators: Set<String>,
        val creatorsCjk: Set<String>,
        val shingles: Set<Int>,
        val slug: String?,
        val uuid: String?,
        val stems: List<Title>,
        val labels: List<Title>,
        val creatorInferred: Boolean,
        val truncated: Boolean,
        val flat: List<String>,
        val body: Set<String>,
    )

    private fun prepare(p: MatchProfile): PrepBuild {
        val primary = parseTitle(p.title)
        val alts =
            (
                if (config.useAliases) {
                    extractAliases(
                        p.description,
                    ) + titleParentheticalAliases(p.title)
                } else {
                    emptyList()
                }
            ).map(::parseTitle)
                .filter {
                    !it.empty &&
                        it.concat != primary.concat
                }.distinctBy { it.concat }
        // a library folder is named "author - title": for sources that are folder trees the text before the first " - " is the creator
        var (lat, cjk) = creatorKeys(p.author, p.artist)
        var inferred = false
        if (lat.isEmpty() && cjk.isEmpty() && p.sourceId in config.unconstrainedSourceIds) {
            folderCreator(p.title)?.let {
                creatorKeys(it, null).let { (l, c) ->
                    lat = l
                    cjk = c
                }
                inferred = lat.isNotEmpty() || cjk.isNotEmpty()
            }
        }
        val nfkc = Normalizer.normalize(p.title, Normalizer.Form.NFKC)
        val truncated = ID_TAG.find(nfkc)?.let { m -> !m.value.contains('-') } ?: false
        val flatText = stripNumbers(stripParts(cleanTitle(nfkc).replace(Regex("\\s+"), " ").trim()).first)
        val flat = if (config.mergeSameSourceParts) parseTitle(flatText).toks.map { it.f } else emptyList()
        val bodyText = if (inferred) DASH.find(flatText)?.let { flatText.substring(it.range.last + 1) } ?: flatText else flatText
        val body =
            if (config.mergeSameSourceParts &&
                inferred
            ) {
                parseTitle(bodyText)
                    .toks
                    .filter { !it.stop }
                    .map { it.f }
                    .toSet()
            } else {
                emptySet()
            }
        val labelHeads = ArrayList<String>()
        val stems =
            if (config.mergeSameSourceParts) {
                partStems(
                    p.title,
                    labelHeads,
                    p.sourceId in config.unconstrainedSourceIds,
                ).map(::parseTitle)
                    .filter {
                        !it.empty
                    }.distinctBy { it.concat }
            } else {
                emptyList()
            }
        val stemKeys = stems.map { it.concat }.toSet()
        val labels = labelHeads.map(::parseTitle).filter { !it.empty && it.concat !in stemKeys }.distinctBy { it.concat }
        val uuid = p.url?.let { UUID_FIND.find(it.lowercase(Locale.ROOT))?.value }
        return PrepBuild(
            p,
            primary,
            alts,
            lat,
            cjk,
            shingles(p.description),
            urlSlug(p.url),
            uuid,
            stems,
            labels,
            inferred,
            truncated,
            flat,
            body,
        )
    }

    // ------------------------------------------------------------------------------------------------------------------ token similarity

    private fun tokenWeight(t: Tok): Double {
        if (t.stop) return 0.15
        if (t.generic) return 0.5
        val df = tokenDf[t.f] ?: 1
        val idf = ln((libSize + 1.0) / (df + 1.0)) / ln(libSize + 1.0 + 1e-9)
        val w = 0.6 + 0.9 * idf.coerceIn(0.0, 1.0)
        val damp = min(1.0, libSize / 200.0)
        return 1.0 + (w - 1.0) * damp
    }

    private fun tokenSim(
        a: Tok,
        b: Tok,
    ): Double {
        if (a.f == b.f) return 1.0
        if (a.raw.any(::isCjk) || b.raw.any(::isCjk)) return 0.0
        if (a.raw.any { it.isDigit() } || b.raw.any { it.isDigit() }) return 0.0
        val x = a.f
        val y = b.f
        val minLen = min(x.length, y.length)
        if (minLen < 5) return 0.0
        // plural / suffix variants ("hero" ~ "heroes")
        val (shorter, longer) = if (x.length <= y.length) x to y else y to x
        if (shorter.length >= 5 && longer.startsWith(shorter) && longer.length - shorter.length <= 2) return 0.9
        val d = damerauLevenshtein(x, y)
        return when {
            d == 1 && minLen >= 6 -> 0.9
            d == 2 && minLen >= 10 -> 0.8
            else -> 0.0
        }
    }

    private fun damerauLevenshtein(
        a: String,
        b: String,
    ): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                d[i][j] = min(min(d[i - 1][j] + 1, d[i][j - 1] + 1), d[i - 1][j - 1] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) d[i][j] = min(d[i][j], d[i - 2][j - 2] + cost)
            }
        }
        return d[a.length][b.length]
    }

    private class TitleMatch(
        val exact: Boolean,
        val dice: Double,
        val covA: Double,
        val covB: Double,
        val unmatchedA: List<Tok>,
        val unmatchedB: List<Tok>,
    ) {
        val contains: Boolean get() = !exact && max(covA, covB) >= 0.95 && min(covA, covB) < 0.95 && min(covA, covB) > 0.0
    }

    private fun matchTitles(
        a: Title,
        b: Title,
    ): TitleMatch {
        if (a.empty || b.empty) return TitleMatch(false, 0.0, 0.0, 0.0, a.toks, b.toks)
        if (a.concat == b.concat) return TitleMatch(true, 1.0, 1.0, 1.0, emptyList(), emptyList())
        // greedy one-to-one soft alignment, best weighted pairs first
        val cand = ArrayList<Triple<Double, Int, Int>>()
        for (i in a.toks.indices) {
            for (j in b.toks.indices) {
                val s = tokenSim(a.toks[i], b.toks[j])
                if (s > 0) cand += Triple(s * max(tokenWeight(a.toks[i]), tokenWeight(b.toks[j])), i, j)
            }
        }
        cand.sortByDescending { it.first }
        val usedA = BooleanArray(a.toks.size)
        val usedB = BooleanArray(b.toks.size)
        var matchedA = 0.0
        var matchedB = 0.0
        for ((_, i, j) in cand) {
            if (usedA[i] || usedB[j]) continue
            usedA[i] = true
            usedB[j] = true
            val s = tokenSim(a.toks[i], b.toks[j])
            matchedA += s * tokenWeight(a.toks[i])
            matchedB += s * tokenWeight(b.toks[j])
        }
        val totA = a.toks.sumOf(::tokenWeight)
        val totB = b.toks.sumOf(::tokenWeight)
        val covA = if (totA == 0.0) 0.0 else matchedA / totA
        val covB = if (totB == 0.0) 0.0 else matchedB / totB
        val dice = if (covA + covB == 0.0) 0.0 else 2 * covA * covB / (covA + covB)
        return TitleMatch(
            false,
            dice,
            covA,
            covB,
            a.toks.filterIndexed { i, _ -> !usedA[i] },
            b.toks.filterIndexed { i, _ -> !usedB[i] },
        )
    }

    private fun titleLength(t: Title): Int = t.concat.length + t.concat.count { isCjk(it) }

    // ------------------------------------------------------------------------------------------------------------------ pair scoring

    private class TitleEvidence(
        val llr: Double,
        val detail: String,
        val ordinalConflict: Boolean,
        val formatConflict: Boolean,
        val viaAlias: Boolean,
        /** the two titles are the same up to spelling / filler words / edition tags */
        val exactish: Boolean,
        /** the titles are equal only after removing a part number / tag ("Title 1" vs "Title-2") */
        val numberedParts: Boolean,
        /** the titles overlap but differ in content words (sequel, spin-off, sibling): the pair is a franchise-sibling risk */
        val related: Boolean,
        val aliases: List<String> = emptyList(),
    )

    private fun titleEvidence(
        a: Prep,
        b: Prep,
    ): TitleEvidence {
        var best: TitleEvidence? = null

        fun consider(
            ta: Title,
            tb: Title,
            kind: Int,
            aliasRaw: List<String> = emptyList(),
            partsOfOneSeries: Boolean = false,
            discount: Double = 0.0,
        ) {
            // kind 0 = primary/primary, 1 = primary/alias, 2 = alias/alias
            val m = matchTitles(ta, tb)
            val ordA = ta.ordinal
            val ordB = tb.ordinal
            val ordinalConflict = !partsOfOneSeries && (ordA ?: 1) != (ordB ?: 1) && (ordA != null || ordB != null)
            val formatConflict = ta.format != tb.format
            var llr: Double
            var detail: String
            var exactish = false
            var related = false
            when {
                m.exact -> {
                    val len = titleLength(ta)
                    val oneShortToken = ta.toks.count { !it.stop } <= 1 && len <= 6
                    llr = if (oneShortToken) 2.8 else 4.0
                    if (len <= 3) llr -= 1.5
                    detail = "identical title"
                    exactish = true
                }

                config.useContainment && m.contains -> {
                    val extras = (if (m.covA >= m.covB) m.unmatchedB else m.unmatchedA)
                    val extraWeight = extras.sumOf(::tokenWeight)
                    if (extraWeight <= 0.35) {
                        llr = 3.8
                        detail = "identical apart from filler words"
                        exactish = true
                    } else {
                        llr = 1.4
                        related = true
                        detail = "one title extends the other by '${extras.joinToString(" ") { it.raw }}'"
                        if (extras.any { it.raw in VARIANT_WORDS }) {
                            llr -= 1.8
                            detail += " (spin-off/sequel wording)"
                        }
                    }
                }

                else -> {
                    val d = m.dice
                    llr =
                        when {
                            d >= 0.97 -> 3.6
                            d >= 0.9 -> 2.6
                            d >= 0.8 -> 1.0
                            d >= 0.65 -> -0.6
                            d >= 0.5 -> -1.5
                            else -> -1.2
                        }
                    detail = "similar title (%.2f)".format(d)
                    exactish = d >= 0.97
                    related = d >= 0.5 && d < 0.97
                    if (d >= 0.5 && m.unmatchedA.any { !it.stop && !it.generic } && m.unmatchedB.any { !it.stop && !it.generic } &&
                        d < 0.9
                    ) {
                        llr -= 0.5
                        detail += " with differing key words"
                    }
                }
            }
            if (kind == 1) llr = if (llr > 0) llr * 0.9 else llr
            if (discount > 0 && llr > 0) llr -= discount
            if (kind == 2) llr = if (llr > 0) llr * 0.7 else llr
            if (kind != 0 && llr > 0) llr *= config.aliasWeight
            if (kind != 0 && llr <= 0) return // a non-matching alias never counts against a pair
            val ev =
                TitleEvidence(
                    llr * (
                        if (kind ==
                            0
                        ) {
                            config.titleWeight
                        } else {
                            1.0
                        }
                    ),
                    if (kind !=
                        0
                    ) {
                        "alias: $detail"
                    } else if (partsOfOneSeries) {
                        "$detail (numbered parts of one series)"
                    } else {
                        detail
                    },
                    ordinalConflict,
                    formatConflict,
                    kind != 0,
                    exactish,
                    partsOfOneSeries,
                    related,
                    aliasRaw,
                )
            val cur = best

            // a reading that needs a season conflict (-4 later) ranks below an equally good one without it
            fun rank(e: TitleEvidence) = e.llr - (if (e.ordinalConflict) 4.0 else 0.0)
            if (cur == null || rank(ev) > rank(cur)) best = ev
        }
        consider(a.primary, b.primary, 0)
        // same source: "Title 1" / "Title-2" / "Title (Alt) 3" are release parts of one manga, not different seasons
        if (config.mergeSameSourceParts) {
            for (sa in a.stems) {
                for (sb in b.stems) {
                    if (sa.concat == sb.concat &&
                        (sa.concat != a.primary.concat || sb.concat != b.primary.concat || a.primary.ordinal != b.primary.ordinal)
                    ) {
                        consider(sa, sb, 0, partsOfOneSeries = true)
                    }
                }
            }
        }
        // "Title Palm 0": the word before the number is probably a part label, but it could be part of the name: needs more support
        if (config.mergeSameSourceParts) {
            fun same(
                x: Title,
                y: Title,
            ) = x.concat == y.concat
            for (sa in a.labels) {
                for (sb in b.stems + b.labels) {
                    if (same(
                            sa,
                            sb,
                        )
                    ) {
                        consider(sa, sb, 0, partsOfOneSeries = true, discount = 1.5)
                    }
                }
            }
            for (sa in a.stems) for (sb in b.labels) if (same(sa, sb)) consider(sa, sb, 0, partsOfOneSeries = true, discount = 1.5)
        }
        // folder names of one creator: a long title that differs in a single word (another scanner's spelling or translation)
        if (config.mergeSameSourceParts && a.creatorInferred && b.creatorInferred && a.body.size >= 7 && b.body.size >= 7) {
            val inter = a.body.intersect(b.body).size
            val union = a.body.size + b.body.size - inter
            if (inter < union && inter.toDouble() / union >= 0.8 && a.body.size - inter <= 1 && b.body.size - inter <= 1) {
                val ev = TitleEvidence(2.0, "same long title with one differing word", false, false, false, false, false, true)
                val cur = best
                if (cur == null || cur.ordinalConflict || ev.llr > cur.llr) best = ev
            }
        }
        // a cut-off folder name ("... Canyon we Thunder[123]") is a prefix of the full name: everything but its last word must agree
        if (config.mergeSameSourceParts) {
            val cut =
                if (truncatedPrefixOf(a, b)) {
                    a
                } else if (truncatedPrefixOf(b, a)) {
                    b
                } else {
                    null
                }
            if (cut != null) parseTitle(cut.flat.dropLast(1).joinToString(" ")).let { t -> consider(t, t, 0, partsOfOneSeries = true) }
        }
        for (y in b.alts) consider(a.primary, y, 1, listOf(y.raw))
        for (x in a.alts) consider(x, b.primary, 1, listOf(x.raw))
        for (x in a.alts) for (y in b.alts) if (x.concat == y.concat) consider(x, y, 2, listOf(x.raw, y.raw))
        return best!!
    }

    private fun truncatedPrefixOf(
        x: Prep,
        y: Prep,
    ): Boolean {
        if (!x.truncated || x.flat.size < 6) return false
        val pre = x.flat.dropLast(1)
        return y.flat.size >= pre.size && y.flat.subList(0, pre.size) == pre
    }

    private fun authorEvidence(
        a: Prep,
        b: Prep,
    ): Reason? {
        val hasLat = a.creators.isNotEmpty() && b.creators.isNotEmpty()
        val hasCjk = a.creatorsCjk.isNotEmpty() && b.creatorsCjk.isNotEmpty()
        if (!hasLat && !hasCjk) return null
        if (hasLat) {
            val hit =
                a.creators.any { x -> b.creators.any { y -> x == y || (min(x.length, y.length) >= 8 && damerauLevenshtein(x, y) <= 1) } }
            return if (hit) Reason("author", 1.6 * config.authorWeight, "same author/artist") else differentCreators(a, b)
        }
        return if (a.creatorsCjk
                .intersect(
                    b.creatorsCjk,
                ).isNotEmpty()
        ) {
            Reason("author", 1.6 * config.authorWeight, "same author/artist")
        } else {
            differentCreators(a, b)
        }
    }

    /**
     * Creators read from folder names are circle / pen names that differ between releases of one work, so for those a different
     * name counts against a pair only lightly when the title is long enough to identify the work by itself.
     */
    private fun differentCreators(
        a: Prep,
        b: Prep,
    ): Reason {
        val folderNames = a.creatorInferred && b.creatorInferred
        val longTitle = min(a.flat.size, b.flat.size) >= 8
        return if (folderNames && longTitle) {
            Reason("author", -0.4 * config.authorWeight, "different folder prefix (circle / pen name?)")
        } else {
            Reason("author", -2.0 * config.authorWeight, "different author/artist")
        }
    }

    private fun coverEvidence(
        a: Prep,
        b: Prep,
    ): Reason? {
        val ha = a.p.coverHash ?: return null
        val hb = b.p.coverHash ?: return null
        if (a.placeholderCover || b.placeholderCover) return null
        val d = CoverHash.distance(ha, hb)
        val llr =
            when {
                d <= 5 -> 3.4
                d <= 8 -> 2.6
                d <= 10 -> 1.6
                d <= 13 -> 0.4
                d <= 18 -> -0.3
                else -> -0.6
            }
        return Reason("cover", llr * config.coverWeight, "cover distance $d/64")
    }

    private fun chapterEvidence(
        a: Prep,
        b: Prep,
    ): Reason? {
        val la = a.p.lastChapter
        val lb = b.p.lastChapter
        if (la == null || lb == null || a.p.chapterCount <= 0 || b.p.chapterCount <= 0) return null
        val hi = max(la, lb)
        val diff = abs(la - lb)
        val llr =
            when {
                hi < 12 -> if (diff <= 0.5f) 0.3 else 0.0
                diff <= 0.5f -> 1.3
                diff <= max(2f, hi * 0.02f) -> 0.9
                diff <= hi * 0.10f -> 0.3
                min(la, lb) < hi * 0.5f -> -0.4
                else -> 0.0
            }
        if (llr == 0.0) return null
        return Reason("chapters", llr * config.chapterWeight, "latest chapter ${a.p.lastChapter.toInt()} vs ${b.p.lastChapter.toInt()}")
    }

    private fun descriptionEvidence(
        a: Prep,
        b: Prep,
    ): Reason? {
        if (a.shingles.size < 12 || b.shingles.size < 12) return null
        val inter = a.shingles.count { it in b.shingles }
        val union = a.shingles.size + b.shingles.size - inter
        val j = inter.toDouble() / union
        val llr =
            when {
                j >= 0.7 -> 2.2
                j >= 0.4 -> 1.0
                else -> return null
            }
        return Reason("description", llr * config.descriptionWeight, "shared description text (%.2f)".format(j))
    }

    /**
     * Pair score: logistic(prior + sum of evidence log-likelihood ratios). The families are chosen to be as independent as possible;
     * the title signals (spelling variants, alias lines, containment) are folded into one family by taking the best title reading
     * instead of adding them up, which is what stops "five similar looking strings" from counting as five votes.
     */
    private fun sameConstrainedSource(
        a: Prep,
        b: Prep,
    ): Boolean = !config.mergeSameSourceParts && a.p.sourceId == b.p.sourceId && a.p.sourceId !in config.unconstrainedSourceIds

    private val evidenceCache = HashMap<Long, PairEvidence>()

    fun score(
        aId: Int,
        bId: Int,
    ): PairEvidence =
        evidenceCache.getOrPut(pairKey(min(aId, bId), max(aId, bId))) {
            score(byId.getValue(min(aId, bId)), byId.getValue(max(aId, bId)))
        }

    private fun score(
        a: Prep,
        b: Prep,
    ): PairEvidence {
        val reasons = ArrayList<Reason>()
        var cannot = false
        val title = titleEvidence(a, b)
        reasons += Reason("title", title.llr, title.detail)
        var hardConflict = false
        // "same name, different number/format" is only informative when the base titles actually match; if they do not,
        // the title evidence is already negative and e.g. "Chapter 3" vs "Daisanshou" must not be double counted
        if (title.ordinalConflict && title.llr > 0) {
            reasons += Reason("season", -4.0 * config.titleWeight, "different season/part number")
            hardConflict = true
        }
        if (title.formatConflict && title.llr > 0) {
            reasons += Reason("format", -3.5 * config.titleWeight, "novel vs comic")
            hardConflict = true
        }
        authorEvidence(a, b)?.let { reasons += it }
        val edition = (a.primary.edition || b.primary.edition) && title.exactish
        coverEvidence(a, b)?.let {
            if (edition && it.llr < 0) return@let
            // franchise siblings routinely reuse key art, so a matching cover says less about related-but-different titles
            reasons +=
                if (title.related && it.llr > 0) Reason(it.signal, it.llr * 0.6, it.detail + " (titles are related but not equal)") else it
        }
        chapterEvidence(a, b)?.let { if (!(edition && it.llr < 0)) reasons += it }
        if (title.related && !edition) {
            val la = a.p.lastChapter
            val lb = b.p.lastChapter
            if (la != null && lb != null && min(la, lb) >= 20f && min(la, lb) < 0.75f * max(la, lb)) {
                reasons +=
                    Reason(
                        "chapters",
                        -1.2 * config.chapterWeight,
                        "related titles with very different length (${la.toInt()} vs ${lb.toInt()})",
                    )
            }
        }
        descriptionEvidence(a, b)?.let { reasons += it }

        // tracker ids are identities: same remote id => same series; different remote id on the same tracker => different series
        val sharedTracker =
            a.p.trackerKeys
                .intersect(b.p.trackerKeys)
                .isNotEmpty()
        val trackerConflict =
            !sharedTracker &&
                a.p.trackerKeys.any { x ->
                    val t = x.substringBefore(':')
                    b.p.trackerKeys.any { y -> y.substringBefore(':') == t }
                }
        if (sharedTracker) {
            reasons += Reason("tracker", 8.0 * config.trackerWeight, "same tracker entry")
            hardConflict = false
        } else if (trackerConflict) {
            reasons += Reason("tracker", -4.5 * config.trackerWeight, "different tracker entries")
            hardConflict = true
        }

        if (a.uuid != null && a.uuid == b.uuid && a.p.sourceId != b.p.sourceId) {
            reasons += Reason("url", 3.0 * config.urlWeight, "same upstream id")
        } else if (a.slug != null && a.slug == b.slug && a.p.sourceId != b.p.sourceId) {
            reasons += Reason("url", 0.8 * config.urlWeight, "same URL slug")
        }
        if (title.numberedParts && a.p.sourceId != b.p.sourceId) {
            // two sites rarely split one manga the same way, so "Title 1" vs "Title-2" needs more than the title to be believed
            val supported = reasons.any { it.signal in PART_SUPPORT && it.llr >= 0.5 }
            if (!supported) reasons += Reason("parts", -2.5, "numbered part of another source without author, cover or tracker support")
        }
        if (sameConstrainedSource(a, b) && !sharedTracker) {
            reasons += Reason("source", -2.0, "both from the same source")
        }

        val total = PRIOR + reasons.sumOf { it.llr }
        cannot = hardConflict
        // a hard conflict (other season, novel vs comic, other tracker entry) is decisive: never show such a pair as a likely match
        val raw = (100.0 / (1.0 + exp(-total))).let { Math.round(it).toInt() }.coerceIn(0, 100)
        val score = if (cannot) min(raw, 60) else raw
        return PairEvidence(score, total, reasons, cannot, title.aliases.distinct())
    }

    // ------------------------------------------------------------------------------------------------------------------ candidate generation (blocking)

    /** Candidate pairs that share a rare title token (or token prefix), a cover LSH band, a tracker entry or a title concat key. */
    fun candidatePairs(): Set<Long> {
        val buckets = HashMap<String, MutableList<Int>>()

        fun put(
            key: String,
            id: Int,
        ) {
            buckets.getOrPut(key) { ArrayList() }.add(id)
        }
        val maxDf = max(40, libSize / 10)
        for (p in preps) {
            val forms = listOf(p.primary) + p.alts + p.stems + p.labels
            for (t in forms) {
                if (t.concat.isNotEmpty()) put("c:${t.concat}", p.p.id)
                for (tok in t.toks) {
                    if (tok.stop) continue
                    if ((tokenDf[tok.f] ?: 0) > maxDf) continue
                    put("t:${tok.f}", p.p.id)
                    if (tok.f.length >= 6) put("p:${tok.f.take(5)}", p.p.id)
                }
            }
            p.p.coverHash?.takeIf { !p.placeholderCover }?.let { h ->
                for (band in 0 until 8) put("h$band:${(h ushr (band * 8)) and 0xff}", p.p.id)
            }
            p.p.trackerKeys.forEach { put("k:$it", p.p.id) }
            p.slug?.let { put("s:$it", p.p.id) }
            p.uuid?.let { put("u:$it", p.p.id) }
        }
        val out = HashSet<Long>()
        for ((key, ids) in buckets) {
            if (ids.size < 2) continue
            if (ids.size > 400 && !key.startsWith("k:") && !key.startsWith("u:")) continue
            for (i in ids.indices) {
                for (j in i + 1 until ids.size) {
                    val x = min(ids[i], ids[j])
                    val y = max(ids[i], ids[j])
                    if (x != y) out += pairKey(x, y)
                }
            }
        }
        return out
    }

    private fun pairKey(
        a: Int,
        b: Int,
    ): Long = a.toLong() shl 32 or (b.toLong() and 0xffffffffL)

    // ------------------------------------------------------------------------------------------------------------------ clustering

    /** All candidate pairs (found by blocking) whose score is at least [minScore], best first. */
    fun scoredPairs(
        minScore: Int,
        candidates: Set<Long>? = null,
    ): List<ScoredPair> =
        (candidates ?: candidatePairs())
            .map { k -> ScoredPair((k ushr 32).toInt(), k.toInt(), score((k ushr 32).toInt(), k.toInt())) }
            .filter { it.evidence.score >= minScore }
            .sortedWith(compareByDescending<ScoredPair> { it.evidence.score }.thenBy { it.a }.thenBy { it.b })

    /**
     * Constrained average-linkage clustering over the candidate graph.
     *  - two clusters are merged only when the average pair score (a missing pair counts as 0) is >= [minAverage], every cross pair
     *    is >= [minLink] and no cross pair is a cannot-link
     *  - clusters never contain two entries of the same source unless that pair is a corroborated strong match
     * Merging the most similar pair first and re-evaluating after every merge is what prevents the chaining that connected
     * components suffer from: a single wrong edge can never glue two whole series together.
     */
    fun cluster(
        minAverage: Int = config.possibleThreshold,
        minLink: Int = 50,
        candidates: Set<Long>? = null,
    ): List<DuplicateGroup> {
        val edge = HashMap<Long, PairEvidence>()
        val adj = HashMap<Int, MutableList<Int>>()
        for (k in candidates ?: candidatePairs()) {
            val a = (k ushr 32).toInt()
            val b = k.toInt()
            val ev = score(a, b)
            if (ev.score >= 35 || ev.cannotLink) {
                edge[k] = ev
                if (ev.score >= minLink) {
                    adj.getOrPut(a) { ArrayList() }.add(b)
                    adj.getOrPut(b) { ArrayList() }.add(a)
                }
            }
        }
        val seen = HashSet<Int>()
        val groups = ArrayList<DuplicateGroup>()
        for (start in adj.keys.sorted()) {
            if (!seen.add(start)) continue
            val comp = ArrayList<Int>()
            val stack = ArrayDeque<Int>()
            stack.add(start)
            while (stack.isNotEmpty()) {
                val v = stack.removeLast()
                comp += v
                for (w in adj[v].orEmpty()) if (seen.add(w)) stack.add(w)
            }
            if (comp.size >= 2) groups += clusterComponent(comp.sorted(), edge, minAverage, minLink)
        }
        return groups.sortedWith(compareByDescending<DuplicateGroup> { it.score }.thenBy { it.members.first() })
    }

    private class Agg(
        val sum: Int,
        val n: Int,
        val minPair: Int,
    ) {
        val avg get() = sum.toDouble() / n
    }

    private class Heap(
        val avg: Double,
        val i: Int,
        val j: Int,
        val vi: Int,
        val vj: Int,
    )

    private fun clusterComponent(
        ids: List<Int>,
        edge: Map<Long, PairEvidence>,
        minAverage: Int,
        minLink: Int,
    ): List<DuplicateGroup> {
        fun ev(
            a: Int,
            b: Int,
        ): PairEvidence? = edge[pairKey(min(a, b), max(a, b))]

        fun blocked(
            a: Int,
            b: Int,
        ): Boolean {
            val e = ev(a, b)
            if (e != null && e.cannotLink) return true
            val sameSource = sameConstrainedSource(byId.getValue(a), byId.getValue(b))
            return sameSource && (e == null || e.score < config.strongThreshold)
        }
        val m = ids.size
        val members = Array(m) { mutableListOf(ids[it]) }
        val alive = BooleanArray(m) { true }
        val version = IntArray(m)
        // adjacency holds only cluster pairs that may still merge: every cross pair viable (>= minLink) and none blocked.
        // A cluster pair missing here can never merge later either, because merging only adds more cross pairs.
        val adjacency = Array(m) { HashMap<Int, Agg>() }
        val queue =
            java.util.PriorityQueue<Heap>(
                compareByDescending<Heap> { it.avg }.thenBy { it.i }.thenBy { it.j },
            )
        for (i in 0 until m) {
            for (j in i + 1 until m) {
                val e = ev(ids[i], ids[j]) ?: continue
                if (blocked(ids[i], ids[j]) || e.score < minLink) continue
                val agg = Agg(e.score, 1, e.score)
                adjacency[i][j] = agg
                adjacency[j][i] = agg
                queue.add(Heap(agg.avg, i, j, 0, 0))
            }
        }
        while (queue.isNotEmpty()) {
            val top = queue.poll()
            val i = top.i
            val j = top.j
            if (!alive[i] || !alive[j] || version[i] != top.vi || version[j] != top.vj) continue
            if (top.avg < minAverage) break
            // merge j into i; only neighbours reachable from both sides stay mergeable
            val merged = HashMap<Int, Agg>()
            for ((w, ai) in adjacency[i]) {
                if (w == j) continue
                val aj = adjacency[j][w] ?: continue
                merged[w] = Agg(ai.sum + aj.sum, ai.n + aj.n, min(ai.minPair, aj.minPair))
            }
            for (w in adjacency[i].keys.toList()) adjacency[w].remove(i)
            for (w in adjacency[j].keys.toList()) adjacency[w].remove(j)
            adjacency[i].clear()
            adjacency[j].clear()
            members[i].addAll(members[j])
            members[j].clear()
            alive[j] = false
            version[i]++
            for ((w, agg) in merged) {
                adjacency[i][w] = agg
                adjacency[w][i] = agg
                queue.add(Heap(agg.avg, min(i, w), max(i, w), version[min(i, w)], version[max(i, w)]))
            }
        }
        return (0 until m).filter { alive[it] && members[it].size >= 2 }.map { c ->
            val mem = members[c].sorted()
            var sum = 0
            var n = 0
            var mn = 100
            val weak = ArrayList<Pair<Int, Int>>()
            for (x in mem.indices) {
                for (y in x + 1 until mem.size) {
                    val s = ev(mem[x], mem[y])?.score ?: 0
                    sum += s
                    n++
                    mn = min(mn, s)
                    if (s < config.possibleThreshold) weak += mem[x] to mem[y]
                }
            }
            DuplicateGroup(mem, Math.round(sum.toDouble() / n).toInt(), mn, weak)
        }
    }

    /** The title shown for a group: the most common spelling (ignoring case/punctuation), ties go to the entry with most chapters. */
    fun suggestedTitle(memberIds: List<Int>): String {
        val ps = memberIds.mapNotNull { byId[it] }
        if (ps.isEmpty()) return ""
        val best =
            ps
                .groupBy { it.primary.concat.ifEmpty { it.p.title } }
                .values
                .maxWithOrNull(
                    compareBy<List<Prep>> { it.size }
                        .thenBy { g ->
                            g.maxOf { it.p.chapterCount }
                        }.thenBy { g ->
                            -g
                                .first()
                                .p.title.length
                        },
                )!!
        return best.maxByOrNull { it.p.chapterCount }!!.p.title
    }

    /**
     * Where an entry stands among the parts of its series, as numbers that compare element by element: "Title 12" -> [12],
     * "Title - 3 - Subtitle" -> [3], "Title ch 5 Name" -> [5], "Title 6-4" -> [6, 4], "Title Kouhen" -> [2]. An entry without any
     * number is the first part ("Title", "Title 2", "Title 3"), and sorts before an explicit "Title 1".
     */
    fun partOrder(title: String): List<Double> {
        val t = cleanTitle(Normalizer.normalize(title, Normalizer.Form.NFKC)).replace(Regex("\\s+"), " ").trim()
        val body = DASH.find(t)?.let { m -> t.substring(m.range.last + 1).trim().takeIf { it.count(Char::isLetter) >= 2 } } ?: t

        fun numbers(text: String): List<Double>? {
            val m = PART_NUMBER.find(text) ?: return null
            val out = ArrayList<Double>()
            for (g in listOf(1, 2)) {
                m.groups[g]
                    ?.value
                    ?.replace(',', '.')
                    ?.toDoubleOrNull()
                    ?.let { out += it }
            }
            return out.takeIf { it.isNotEmpty() && it[0] < 10000 }
        }
        partMarker.find(body)?.let { m -> numbers(body.substring(m.range.last))?.let { return it } }
        NUMBER_DASH.find(body)?.let { m -> numbers(m.value)?.let { return it } }
        (COPY_SUFFIX.find(body.lowercase(Locale.ROOT)) ?: TRAILING_PART.find(body))?.let { m -> numbers(m.value)?.let { return it } }
        val words = body.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+|(?<=[\\p{IsHan}])|(?=[\\p{IsHan}])"))
        words.firstNotNullOfOrNull { PART_RANK[it] }?.let { return listOf(it) }
        for (m in NUMBER_ANYWHERE.findAll(body)) {
            val n = numbers(m.value) ?: continue
            if (n.size == 1 && YEAR.matches(m.value)) continue
            return n
        }
        return listOf(1.0, -1.0)
    }

    companion object {
        const val PRIOR = -2.5

        private val PART_NUMBER = Regex("(\\d+(?:[.,]\\d+)?)(?:\\s*[-–]\\s*(\\d+(?:[.,]\\d+)?))?")
        private val PART_RANK =
            mapOf(
                "zenpen" to 1.0,
                "zenpenn" to 1.0,
                "jouhen" to 1.0,
                "前編" to 1.0,
                "前篇" to 1.0,
                "前半" to 1.0,
                "上編" to 1.0,
                "chuuhen" to 1.5,
                "chuhen" to 1.5,
                "中編" to 1.5,
                "kouhen" to 2.0,
                "koupen" to 2.0,
                "kohen" to 2.0,
                "kouhenn" to 2.0,
                "gehen" to 2.0,
                "後編" to 2.0,
                "後篇" to 2.0,
                "後半" to 2.0,
                "下編" to 2.0,
                "kanketsuhen" to 3.0,
                "完結編" to 3.0,
            )

        private val BRACKETS = Regex("\\([^)]*\\)|\\[[^\\]]*]")
        private val TRAILING_PART =
            Regex("(?i)[\\s_-]*(?:\\b(?:vol(?:ume)?|part|pt|ch(?:apter)?|season|book|no|episode|ep)\\.?\\s*|#)?\\d{1,3}(?:\\.\\d+)?\\s*$")
        private val PART_SUPPORT = setOf("author", "cover", "tracker", "chapters")
        private val YEAR = Regex("(?:19|20)\\d{2}")
        private val COPY_SUFFIX =
            Regex("(?:(?<=\\S)[-_]\\d{1,2}|\\s*\\(\\d{1,2}\\)|[\\s_-]+(?:copy|copia|kopie)(?:\\s*\\(?\\d{1,2}\\)?)?)\\s*$")
        private val PAREN_GROUP = Regex("\\(([^)]{2,})\\)")
        private val bracketGroup = Regex("\\([^)]*\\)|\\[[^\\]]*]|\\{[^}]*}|【[^】]*】|（[^）]*）|〈[^〉]*〉")

        private val STOPWORDS =
            setOf("the", "a", "an", "of", "no", "wa", "ga", "wo", "to", "ni", "de", "and", "x", "in", "on", "for", "with", "at", "is", "s")
        private val CONCAT_SKIP = setOf("the", "a", "an", "x")

        /** "Zenpen / Kouhen" (first / second half) and friends: they say which part of a work it is, never which work. */
        private val PART_WORDS =
            setOf(
                "zenpen",
                "zenpenn",
                "kouhen",
                "koupen",
                "kohen",
                "kouhenn",
                "chuuhen",
                "chuhen",
                "jouhen",
                "gehen",
                "kanketsuhen",
                "saishuuhen",
                "zenhan",
                "kouhan",
                "kohan",
                "zenpan",
                "前編",
                "後編",
                "中編",
                "上編",
                "下編",
                "前篇",
                "後篇",
                "前半",
                "後半",
                "前巻",
                "後巻",
                "上巻",
                "下巻",
                "完結編",
                "最終章",
            )
        private val PART_WORD_SUFFIX =
            Regex(
                "(?:[\\s_-]+|(?<=[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}]))(?:" + PART_WORDS.joinToString("|") { Regex.escape(it) } +
                    ")\\s*$",
            )
        private val ID_TAG = Regex("[\\s_-]*[\\[(【]\\s*\\d{4,}_?\\s*[\\])】]\\s*$")
        private val NUMBER_ANYWHERE =
            Regex("(?<![\\p{L}\\p{N}])\\d+(?:[.,]\\d+)*(?:[-–]\\d+(?:[.,]\\d+)*)*(?:\\p{L}{1,2})?(?![\\p{L}\\p{N}])")
        private const val PART_MARKER_WORDS = "ch(?:ap(?:ter)?)?|vol(?:ume)?|no|nr|num(?:ber)?|ep(?:isode)?|#|v(?=\\d)|第(?=\\d)"
        private val LABEL_BEFORE_NUMBER = Regex("(?<![\\p{L}\\p{N}])(\\p{L}[\\p{L}'.]{1,11})\\s*\\d")
        private val NUMBER_DASH = Regex("\\s+(?:[-–—]\\s+)?\\d{1,3}(?:[.,]\\d+)?\\s*[-–—]\\s+(?=\\S)")
        private val TILDE = Regex("\\s*[~～〜]")
        private val LABEL_NUMBER = Regex("\\s+\\p{L}[\\p{L}'.]{1,11}\\s*\\d+(?:[.,]\\d+)*(?:[-–]\\d+(?:[.,]\\d+)*)*\\p{L}{0,2}\\s*$")
        private val LEADING_TAG = Regex("^\\s*\\[[^\\]]{1,80}]\\s*")
        private val DASH = Regex("\\s+[-–—]\\s+")
        private val GENERIC_TOKENS =
            PART_WORDS +
                setOf(
                    "manga",
                    "manhwa",
                    "manhua",
                    "webtoon",
                    "comic",
                    "comics",
                    "story",
                    "life",
                    "world",
                    "love",
                    "boy",
                    "girl",
                    "school",
                    "academy",
                    "hero",
                    "king",
                    "queen",
                    "dragon",
                    "monster",
                    "demon",
                    "magic",
                    "legend",
                    "return",
                    "returns",
                    "new",
                )
        private val EDITION_NOISE =
            setOf(
                "digital",
                "colored",
                "coloured",
                "colour",
                "color",
                "official",
                "uncensored",
                "english",
                "en",
                "webtoon",
                "comic",
                "comics",
                "manga",
                "manhwa",
                "manhua",
                "full",
                "raw",
                "web",
                "version",
                "ver",
                "edition",
                "licensed",
                "eng",
                "fan",
                "translation",
                "scanlation",
                "complete",
                "completed",
                "ongoing",
                "hiatus",
                "scan",
                "scans",
                "translated",
                "color",
                "mature",
                "adult",
            )
        private val COLOR_WORDS = setOf("colored", "coloured", "colour", "color", "digital")
        private val NOVEL_WORDS = setOf("novel", "novels", "ln", "webnovel", "wn")
        private val ORDINAL_MARKERS = setOf("season", "part", "vol", "volume", "book", "chapter", "arc", "cour")
        private val ROMAN_ORDINALS = listOf("ii", "iii", "iv", "v", "vi", "vii", "viii", "ix") // index + 2
        private val ORDINAL_WORDS =
            mapOf(
                "second" to 2,
                "third" to 3,
                "fourth" to 4,
                "fifth" to 5,
                "2nd" to 2,
                "3rd" to 3,
                "4th" to 4,
                "5th" to 5,
            )
        private val VARIANT_WORDS =
            setOf(
                "super",
                "gt",
                "z",
                "kai",
                "gaiden",
                "re",
                "next",
                "generations",
                "generation",
                "side",
                "spin",
                "spinoff",
                "special",
                "extra",
                "prequel",
                "sequel",
                "origin",
                "origins",
                "another",
                "anthology",
                "koma",
                "artbook",
                "fanbook",
                "episode",
                "returns",
                "zero",
                "after",
                "final",
                "reboot",
                "rebirth",
                "alternative",
                "omnibus",
                "shippuden",
            )
        private val UNKNOWN_CREATORS = setOf("unknown", "various", "n/a", "na", "-", "none", "anonymous", "staff", "unknown author")
        private val ALIAS_LINE =
            Regex(
                "(?i)^[\\s*_>•\\-]*(alternative|alternate|alt\\.?|also known|aka|a\\.k\\.a|other (names?|titles?)|synonyms?|japanese|korean|chinese|romaji|romanized|native|original)",
            )
        private val GENERIC_URL_SEGMENTS =
            setOf(
                "list",
                "detail",
                "details",
                "info",
                "title",
                "titles",
                "manga",
                "comic",
                "comics",
                "series",
                "read",
                "chapters",
                "chapter",
                "view",
                "en",
                "series-detail",
                "webtoon",
                "manhwa",
                "book",
                "books",
                "m",
                "mobile",
            )
        private val UUID_RX = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val UUID_FIND = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
