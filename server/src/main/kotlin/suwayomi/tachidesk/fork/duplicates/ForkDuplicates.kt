/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.duplicates

import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert
import suwayomi.tachidesk.fork.ForkClock
import suwayomi.tachidesk.fork.ForkFeatureAvailability.Feature
import suwayomi.tachidesk.fork.ForkGate
import suwayomi.tachidesk.fork.database.ForkDuplicateIgnoredPairTable
import suwayomi.tachidesk.fork.database.ForkDuplicateSignatureTable
import suwayomi.tachidesk.fork.forkRequire
import suwayomi.tachidesk.fork.lifecycle.ForkVisibility
import suwayomi.tachidesk.fork.merge.ForkMergePlanner
import suwayomi.tachidesk.fork.merge.ForkMergedSource
import suwayomi.tachidesk.fork.require
import suwayomi.tachidesk.manga.impl.ThumbnailDownloadHelper
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import suwayomi.tachidesk.server.database.dbTransaction
import suwayomi.tachidesk.server.serverConfig
import java.util.concurrent.ConcurrentHashMap

/** Weights and thresholds from settings 1061-1068 and 1100-1107 only (D18: one source of truth). */
data class DuplicateWeights(
    val title: Double = 0.25,
    val coreTitle: Double = 0.20,
    val token: Double = 0.15,
    val alias: Double = 0.10,
    val url: Double = 0.10,
    val chapter: Double = 0.10,
    val thumbnail: Double = 0.05,
    val tracker: Double = 0.05,
    val strongThreshold: Int = 88,
    val minThreshold: Int = 74,
    val useThumbnailHash: Boolean = false,
    val useTrackerMatching: Boolean = true,
    val blockSequels: Boolean = true,
) {
    companion object {
        fun fromConfig() =
            DuplicateWeights(
                title = serverConfig.duplicatesWeightTitle.value,
                coreTitle = serverConfig.duplicatesWeightCoreTitle.value,
                token = serverConfig.duplicatesWeightToken.value,
                alias = serverConfig.duplicatesWeightAlias.value,
                url = serverConfig.duplicatesWeightUrl.value,
                chapter = serverConfig.duplicatesWeightChapter.value,
                thumbnail = serverConfig.duplicatesWeightThumbnail.value,
                tracker = serverConfig.duplicatesWeightTracker.value,
                strongThreshold = serverConfig.duplicatesStrongThreshold.value,
                minThreshold = serverConfig.duplicatesMinThreshold.value,
                useThumbnailHash = serverConfig.duplicatesUseThumbnailHash.value,
                useTrackerMatching = serverConfig.duplicatesUseTrackerMatching.value,
                blockSequels = serverConfig.duplicatesBlockSequels.value,
            )
    }
}

/** Everything the scorer needs about one manga (no database access in the scorer). */
data class DuplicateSubject(
    val mangaId: Int,
    val title: String,
    val author: String?,
    val artist: String?,
    val url: String,
    val chapterNumbers: Set<Float>,
    val trackerKeys: Set<String>,
    /** Source id; two entries of the same source are never put in one group. 0 means unknown. */
    val sourceId: Long = 0L,
    val description: String? = null,
    /** 64-bit perceptual hash of the stored cover, or null when it is unknown or could not be decoded. */
    val coverHash: Long? = null,
    val chapterCount: Int = chapterNumbers.size,
) {
    /** The title split into base / season / alternative titles, parsed once per subject. */
    val series: SeriesTitle by lazy { ForkSeriesTitle.parse(title, ForkSeriesTitle.descriptionAliases(description)) }
}

/** One piece of evidence. [weight] is the setting multiplier that applied, [similarity] the strength 0..1. */
data class SignalScore(
    val signal: String,
    val weight: Double,
    val similarity: Double,
)

/** How two entries relate. SERIES = same franchise, different season; CONFLICT = hard evidence against. */
enum class PairRelation {
    DUPLICATE,
    SERIES,
    CONFLICT,
}

data class DuplicateScore(
    val a: Int,
    val b: Int,
    /** 0-100. */
    val score: Int,
    val breakdown: List<SignalScore>,
    val sequelBlocked: Boolean,
    val strong: Boolean,
    val relation: PairRelation = PairRelation.DUPLICATE,
)

/**
 * Pure duplicate scorer (F10, algorithm 2). The title decides the starting score; independent evidence
 * (creators, chapters, cover, tracker, url) adds to it or caps it. Missing evidence never counts against a pair.
 * See docs/design-f10b-auto-merge.md for the rules.
 */
object ForkDuplicateScorer {
    const val ALGORITHM_VERSION = 2

    private enum class TitleKind {
        EXACT,
        ALIAS,
        CONTAINMENT,
        TRUNCATED,
        FUZZY,
        NONE,
    }

    /** Folder and source titles are often cut at about 100 characters; a long title that starts the other one is a cut copy. */
    private const val TRUNCATED_MIN_LENGTH = 40

    private fun isTruncatedCopy(
        compactA: String,
        compactB: String,
    ): Boolean {
        val (short, long) = if (compactA.length <= compactB.length) compactA to compactB else compactB to compactA
        return short.length >= TRUNCATED_MIN_LENGTH && long.startsWith(short)
    }

    /**
     * Two titles are linked by a shared name only through a base title ("Tower of God" / "Kami no Tou" when one entry
     * is called "Tower of God (Kami no Tou)") or through a longer alternative title. A single bracket word that both
     * titles happen to carry is not an identity.
     */
    private fun aliasLink(
        a: SeriesTitle,
        b: SeriesTitle,
    ): Boolean {
        val namesA = a.allNames.associateBy { it.replace(" ", "") }
        val namesB = b.allNames.associateBy { it.replace(" ", "") }
        return namesA.keys.intersect(namesB.keys).any { key ->
            val viaBase = a.base.replace(" ", "") == key || b.base.replace(" ", "") == key
            val multiWord = namesA.getValue(key).contains(' ') && key.length >= 8
            key.length >= 4 && (viaBase || multiWord)
        }
    }

    private data class TitleEvidence(
        val kind: TitleKind,
        val value: Double,
    )

    private val unknownCreators = setOf("unknown", "n a", "na", "various", "anonymous", "none", "tba")
    private val defaults = DuplicateWeights()

    fun normalizedTitle(title: String): String = ForkMergePlanner.normalize(title)

    /** Title without brackets and season markers ("Foo (Official) Season 2" -> "foo"). */
    fun coreTitle(title: String): String = ForkSeriesTitle.parse(title).base

    /** The season/part number written in the title as text, or null. */
    fun sequelMarker(title: String): String? = ForkSeriesTitle.parse(title).ordinal?.toString()

    fun tokens(title: String): Set<String> = normalizedTitle(title).split(' ').filter { it.length > 1 }.toSet()

    fun score(
        a: DuplicateSubject,
        b: DuplicateSubject,
        weights: DuplicateWeights,
    ): DuplicateScore {
        val (low, high) = if (a.mangaId <= b.mangaId) a to b else b to a
        val ta = low.series
        val tb = high.series
        val signals = mutableListOf<SignalScore>()
        val title = titleEvidence(ta, tb)
        signals += SignalScore("title", 1.0, title.value)
        var points = title.value * 100

        val creators = creatorEvidence(low, high)
        val creatorScale = scale(weights.alias, defaults.alias)
        if (creators != null) {
            signals += SignalScore("creators", creatorScale, creators)
            points += if (creators > 0.0) 8.0 * creatorScale else -3.0 * creatorScale
        }
        val urlMatch = urlEvidence(low.url, high.url)
        if (urlMatch) {
            signals += SignalScore("url", scale(weights.url, defaults.url), 1.0)
            points += 6.0 * scale(weights.url, defaults.url)
        }
        val overlap = chapterOverlap(low, high)
        val chapterScale = scale(weights.chapter, defaults.chapter)
        if (overlap != null) {
            signals += SignalScore("chapter", chapterScale, overlap)
            points += chapterPoints(overlap, low, high) * chapterScale
        }
        val coverClose = coverEvidence(low, high, weights)
        if (coverClose != null) {
            signals += SignalScore("cover", scale(weights.thumbnail, defaults.thumbnail), coverClose)
            points += 10.0 * coverClose * scale(weights.thumbnail, defaults.thumbnail)
        }

        val corroborated = (creators ?: 0.0) > 0.0 || (overlap ?: 0.0) >= 0.5 || (coverClose ?: 0.0) >= 0.7
        // One title inside the other ("Foo" / "Foo Side Story") is never enough on its own: a cap, whatever else agrees.
        if (title.kind == TitleKind.CONTAINMENT) points = minOf(points, 72.0)
        val unproven = title.kind == TitleKind.FUZZY || title.kind == TitleKind.TRUNCATED
        if (unproven && !corroborated) points = minOf(points, 70.0)
        val shortTitle = ta.base.replace(" ", "").length < 5
        if (title.kind == TitleKind.EXACT && !corroborated && shortTitle) points = minOf(points, 80.0)

        var conflict = ta.novel != tb.novel
        if (weights.useTrackerMatching) {
            val tracker = trackerEvidence(low, high)
            if (tracker == TrackerResult.MATCH) {
                signals += SignalScore("tracker", scale(weights.tracker, defaults.tracker), 1.0)
                points = maxOf(points, if (title.kind == TitleKind.NONE) 78.0 else 92.0)
            } else if (tracker == TrackerResult.CONFLICT) {
                signals += SignalScore("tracker", scale(weights.tracker, defaults.tracker), 0.0)
                conflict = true
            }
        }
        val idA = ta.folderId
        val idB = tb.folderId
        val sameId = idA != null && idA == idB
        if (idA != null && idB != null) {
            if (sameId) {
                signals += SignalScore("id", 1.0, 1.0)
                points = maxOf(points, if (title.kind == TitleKind.NONE) 90.0 else 96.0)
            } else {
                // Two different ids on near-identical titles are two manga: never strong, and only reviewable when the titles are the same.
                signals += SignalScore("id", 1.0, 0.0)
                points = minOf(points, if (title.kind == TitleKind.EXACT) 84.0 else 70.0)
            }
        }
        if (conflict) points = minOf(points, 30.0)

        val seasonDiffers = ta.effectiveOrdinal != tb.effectiveOrdinal
        // The same id is the same manga, whatever the title says about seasons.
        val blocked = weights.blockSequels && seasonDiffers && !sameId
        val sameFamily = title.kind == TitleKind.EXACT || title.kind == TitleKind.ALIAS
        val relation =
            if (conflict) {
                PairRelation.CONFLICT
            } else if (blocked && sameFamily) {
                PairRelation.SERIES
            } else {
                PairRelation.DUPLICATE
            }
        val score = Math.round(points).toInt().coerceIn(0, 100)
        val strong = score >= weights.strongThreshold && !blocked && !conflict
        return DuplicateScore(low.mangaId, high.mangaId, score, signals, blocked, strong, relation)
    }

    private fun scale(
        weight: Double,
        default: Double,
    ): Double = if (default <= 0.0) 0.0 else (weight / default).coerceIn(0.0, 3.0)

    private fun titleEvidence(
        a: SeriesTitle,
        b: SeriesTitle,
    ): TitleEvidence {
        if (a.base.isEmpty() || b.base.isEmpty()) return TitleEvidence(TitleKind.NONE, 0.0)
        val compactA = a.base.replace(" ", "")
        val compactB = b.base.replace(" ", "")
        if (compactA == compactB) return TitleEvidence(TitleKind.EXACT, 1.0)
        if (aliasLink(a, b)) return TitleEvidence(TitleKind.ALIAS, 0.93)
        // Same words with the bracket text read as plain words ("Foo (Bar)" / "FOO BAR") are the same title.
        if (a.aliases.isNotEmpty() != b.aliases.isNotEmpty() && a.wordBag == b.wordBag) return TitleEvidence(TitleKind.EXACT, 0.97)
        // Any token with a digit in it ("43by", "2nd", "100") must match exactly; one digit apart is not a typo.
        val numbersA = a.tokens.filter { t -> t.any { it.isDigit() } }.toSet()
        val numbersB = b.tokens.filter { t -> t.any { it.isDigit() } }.toSet()
        if (numbersA != numbersB) return TitleEvidence(TitleKind.NONE, similarity(a.base, b.base) * 0.4)
        if (isTruncatedCopy(compactA, compactB)) return TitleEvidence(TitleKind.TRUNCATED, 0.90)
        val setA = a.tokens.toSet()
        val setB = b.tokens.toSet()
        val (small, large) = if (setA.size <= setB.size) setA to setB else setB to setA
        val containedWords = small.size >= 2 || small.joinToString("").length >= 8
        if (small != large && large.containsAll(small) && containedWords) {
            return TitleEvidence(TitleKind.CONTAINMENT, 0.60 + 0.12 * small.size / large.size)
        }
        val fuzzy = maxOf(similarity(a.base, b.base), similarity(compactA, compactB))
        if (fuzzy >= 0.8 && minOf(compactA.length, compactB.length) >= 6) return TitleEvidence(TitleKind.FUZZY, fuzzy * 0.97)
        return TitleEvidence(TitleKind.NONE, fuzzy * 0.6)
    }

    internal fun creatorKeys(subject: DuplicateSubject): Set<String> =
        listOfNotNull(subject.author, subject.artist)
            .flatMap { it.split(',', ';', '&', '/', '+') }
            .map { name -> sortedWords(name) }
            .filter { it.length >= 2 && it !in unknownCreators }
            .toSet()

    private fun sortedWords(name: String): String {
        val words = ForkMergePlanner.normalize(name).split(' ')
        return words.filter { it.isNotEmpty() }.sorted().joinToString(" ")
    }

    /** 1.0 when the two share a creator, 0.0 when both list creators and share none, null when either side is unknown. */
    private fun creatorEvidence(
        a: DuplicateSubject,
        b: DuplicateSubject,
    ): Double? {
        val left = creatorKeys(a)
        val right = creatorKeys(b)
        if (left.isEmpty() || right.isEmpty()) return null
        return if (left.intersect(right).isNotEmpty()) 1.0 else 0.0
    }

    private fun urlEvidence(
        a: String,
        b: String,
    ): Boolean {
        val left = slug(a)
        return left.length >= 8 && left.any { it.isLetter() } && left == slug(b)
    }

    private fun slug(url: String): String =
        ForkMergePlanner.normalize(url.substringAfterLast('/').ifBlank { url.trimEnd('/').substringAfterLast('/') })

    /** Share of the smaller chapter list that the other one also has; null unless both have at least 3 numbered chapters. */
    private fun chapterOverlap(
        a: DuplicateSubject,
        b: DuplicateSubject,
    ): Double? {
        if (a.chapterNumbers.size < 3 || b.chapterNumbers.size < 3) return null
        val common = a.chapterNumbers.intersect(b.chapterNumbers)
        return common.size.toDouble() / minOf(a.chapterNumbers.size, b.chapterNumbers.size)
    }

    private fun chapterPoints(
        overlap: Double,
        a: DuplicateSubject,
        b: DuplicateSubject,
    ): Double {
        if (overlap >= 0.8) return 8.0
        if (overlap >= 0.5) return 4.0
        // Two long lists that share (almost) no chapter number are weak evidence against, never a veto.
        return if (overlap < 0.1 && a.chapterNumbers.size >= 20 && b.chapterNumbers.size >= 20) -4.0 else 0.0
    }

    /** 1.0 for an (almost) identical cover; null when either hash is missing or the covers differ (a cover never counts against). */
    private fun coverEvidence(
        a: DuplicateSubject,
        b: DuplicateSubject,
        weights: DuplicateWeights,
    ): Double? {
        val left = a.coverHash
        val right = b.coverHash
        if (!weights.useThumbnailHash || left == null || right == null) return null
        val distance = CoverHash.distance(left, right)
        return if (distance <= 6) 1.0 - distance / 12.0 else null
    }

    private enum class TrackerResult {
        MATCH,
        CONFLICT,
        UNKNOWN,
    }

    private fun trackerEvidence(
        a: DuplicateSubject,
        b: DuplicateSubject,
    ): TrackerResult {
        if (a.trackerKeys.intersect(b.trackerKeys).isNotEmpty()) return TrackerResult.MATCH
        val left = a.trackerKeys.groupBy({ it.substringBefore(':') }, { it.substringAfter(':') })
        val right = b.trackerKeys.groupBy({ it.substringBefore(':') }, { it.substringAfter(':') })
        val sameTrackerDifferentRemote = left.keys.intersect(right.keys).isNotEmpty()
        return if (sameTrackerDifferentRemote) TrackerResult.CONFLICT else TrackerResult.UNKNOWN
    }

    fun <T> jaccard(
        a: Set<T>,
        b: Set<T>,
    ): Double {
        if (a.isEmpty() && b.isEmpty()) return 0.0
        return a.intersect(b).size.toDouble() / a.union(b).size
    }

    /** 1 - normalized Levenshtein distance. */
    fun similarity(
        a: String,
        b: String,
    ): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val previous = IntArray(b.length + 1) { it }
        val current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            current[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(current[j - 1] + 1, previous[j] + 1, previous[j - 1] + cost)
            }
            current.copyInto(previous)
        }
        return 1.0 - previous[b.length].toDouble() / maxOf(a.length, b.length)
    }

    /**
     * Candidate pairs by blocking. Two subjects are compared when they share an exact name (title or alternative
     * title), a tracker entry, a 5-letter title prefix or a longer word. A block larger than [blockCap] is a common
     * word and is skipped, so a huge library never becomes a quadratic comparison; exact names are always compared.
     */
    fun candidatePairs(
        subjects: List<DuplicateSubject>,
        blockCap: Int = 200,
    ): Set<Pair<Int, Int>> {
        val blocks = HashMap<String, MutableList<Int>>()
        val exact = HashSet<String>()
        subjects.forEach { s ->
            val parsed = s.series
            parsed.allNames.map { it.replace(" ", "") }.filter { it.length >= 3 }.forEach { name ->
                blocks.getOrPut("n:" + parsed.novel + name) { mutableListOf() }.add(s.mangaId)
                exact += "n:" + parsed.novel + name
            }
            val compact = parsed.base.replace(" ", "")
            if (compact.length >= 5) blocks.getOrPut("p:" + compact.take(5)) { mutableListOf() }.add(s.mangaId)
            (parsed.tokens + parsed.aliases.flatMap { it.split(' ') }).filter { it.length >= 4 }.toSet().forEach {
                blocks.getOrPut("t:$it") { mutableListOf() }.add(s.mangaId)
            }
            s.trackerKeys.forEach { blocks.getOrPut("k:$it") { mutableListOf() }.add(s.mangaId) }
            parsed.folderId?.let {
                blocks.getOrPut("i:$it") { mutableListOf() }.add(s.mangaId)
                exact += "i:$it"
            }
        }
        val pairs = HashSet<Pair<Int, Int>>()
        blocks.forEach { (key, members) ->
            val ids = members.distinct()
            if (ids.size > blockCap && key !in exact) return@forEach
            for (i in ids.indices) {
                for (j in i + 1 until ids.size) {
                    pairs += minOf(ids[i], ids[j]) to maxOf(ids[i], ids[j])
                }
            }
        }
        return pairs
    }
}

/** DB side of F10: subjects, signatures, ignored pairs, candidates. */
class ForkDuplicateService(
    private val gate: ForkGate = ForkGate.production,
    private val weights: () -> DuplicateWeights = DuplicateWeights::fromConfig,
) {
    fun candidates(
        mangaId: Int? = null,
        limit: Int = 100,
    ): List<DuplicateScore> {
        gate.require(Feature.DUPLICATES)
        return dbTransaction {
            val subjects = librarySubjects()
            val byId = subjects.associateBy { it.mangaId }
            val ignored = ignoredPairs()
            val w = weights()
            val pairs =
                if (mangaId != null) {
                    forkRequire(byId.containsKey(mangaId), "NOT_IN_LIBRARY") { "Manga $mangaId is not a visible library entry" }
                    subjects.filter { it.mangaId != mangaId }.map { minOf(it.mangaId, mangaId) to maxOf(it.mangaId, mangaId) }.toSet()
                } else {
                    ForkDuplicateScorer.candidatePairs(subjects)
                }
            pairs
                .asSequence()
                .filterNot { it in ignored }
                .map { (a, b) -> ForkDuplicateScorer.score(byId.getValue(a), byId.getValue(b), w) }
                .filter { it.score >= w.minThreshold }
                .sortedByDescending { it.score }
                .take(limit.coerceIn(1, 1000))
                .toList()
        }
    }

    /**
     * The whole-library auto-merge plan: duplicate groups and season families. Needs only the duplicates switch; setting 1068
     * keeps governing the background [suggestions] list. Borderline groups are left out unless asked for.
     */
    fun autoMergePlan(
        limit: Int = 200,
        includeBorderline: Boolean = true,
        mangaIds: List<Int>? = null,
    ): AutoMergePlan {
        gate.require(Feature.DUPLICATES)
        val w = weights()
        val (all, ignored) = dbTransaction { librarySubjects() to ignoredPairs() }
        val wanted = mangaIds?.toSet()
        val subjects = if (wanted == null) all else all.filter { it.mangaId in wanted }
        val plan = ForkAutoMergePlanner.plan(subjects, ignored, w, if (w.useThumbnailHash) ::storedCoverHash else null)
        val cap = limit.coerceIn(1, 1000)
        val groups = plan.groups.filter { includeBorderline || it.bucket != AutoMergeBucket.BORDERLINE }.take(cap)
        return plan.copy(groups = groups, families = plan.families.take(cap))
    }

    /** Hash of the cover that is already stored for a library manga; never fetches from the network. */
    private fun storedCoverHash(mangaId: Int): Long? {
        val hash =
            coverHashes.getOrPut(mangaId) {
                val bytes = runCatching { runBlocking { ThumbnailDownloadHelper.getImage(mangaId).first.use { it.readBytes() } } }
                bytes.getOrNull()?.let(CoverHash::ofBytes) ?: NO_HASH
            }
        return if (hash == NO_HASH) null else hash
    }

    /** Auto-merge suggestions: strong, not sequel-blocked (setting 1068 must be on). */
    fun suggestions(limit: Int = 50): List<DuplicateScore> {
        gate.require(Feature.DUPLICATES)
        forkRequire(serverConfig.duplicatesAutoSuggestMerges.value, "FEATURE_DISABLED") { "Merge suggestions are disabled (setting 1068)" }
        return candidates(null, limit * 4).filter { it.strong }.take(limit)
    }

    fun ignorePair(
        a: Int,
        b: Int,
        ignore: Boolean,
    ) {
        gate.require(Feature.DUPLICATES)
        val (low, high) = if (a <= b) a to b else b to a
        dbTransaction {
            ForkDuplicateIgnoredPairTable.deleteWhere {
                (ForkDuplicateIgnoredPairTable.mangaIdLow eq low) and (ForkDuplicateIgnoredPairTable.mangaIdHigh eq high)
            }
            if (ignore) {
                ForkDuplicateIgnoredPairTable.insert {
                    it[ForkDuplicateIgnoredPairTable.mangaIdLow] = low
                    it[ForkDuplicateIgnoredPairTable.mangaIdHigh] = high
                    it[ForkDuplicateIgnoredPairTable.createdAt] = ForkClock.now()
                }
            }
        }
    }

    /** Recomputes stored signatures (algorithm version recorded; stale versions are rewritten). */
    fun refreshSignatures(): Int {
        gate.require(Feature.DUPLICATES)
        return dbTransaction {
            val subjects = librarySubjects()
            val now = ForkClock.now()
            subjects.forEach { s ->
                ForkDuplicateSignatureTable.upsert {
                    it[ForkDuplicateSignatureTable.mangaId] = s.mangaId
                    it[ForkDuplicateSignatureTable.algorithmVersion] = ForkDuplicateScorer.ALGORITHM_VERSION
                    it[ForkDuplicateSignatureTable.normalizedTitle] = ForkDuplicateScorer.normalizedTitle(s.title).take(512)
                    it[ForkDuplicateSignatureTable.coreTitle] = ForkDuplicateScorer.coreTitle(s.title).take(512)
                    it[ForkDuplicateSignatureTable.tokens] = ForkDuplicateScorer.tokens(s.title).sorted().joinToString(" ")
                    it[ForkDuplicateSignatureTable.sequelMarker] = ForkDuplicateScorer.sequelMarker(s.title)?.take(64)
                    it[ForkDuplicateSignatureTable.computedAt] = now
                }
            }
            subjects.size
        }
    }

    private fun ignoredPairs(): Set<Pair<Int, Int>> =
        ForkDuplicateIgnoredPairTable
            .selectAll()
            .map { it[ForkDuplicateIgnoredPairTable.mangaIdLow] to it[ForkDuplicateIgnoredPairTable.mangaIdHigh] }
            .toSet()

    /** Visible library manga (merged sources and trash excluded), never merged manga themselves. */
    private fun librarySubjects(): List<DuplicateSubject> {
        val query = MangaTable.selectAll().where { (MangaTable.inLibrary eq true) }
        ForkVisibility.applyTo(query)
        val rows = query.toList().filter { it[MangaTable.sourceReference] != ForkMergedSource.ID }
        val ids = rows.map { it[MangaTable.id].value }
        if (ids.isEmpty()) return emptyList()
        val numbers =
            ChapterTable
                .select(ChapterTable.manga, ChapterTable.chapter_number)
                .where { ChapterTable.manga inList ids }
                .groupBy({ it[ChapterTable.manga].value }, { it[ChapterTable.chapter_number] })
        val trackers =
            TrackRecordTable
                .selectAll()
                .where { TrackRecordTable.mangaId inList ids }
                .groupBy({ it[TrackRecordTable.mangaId].value }, { "${it[TrackRecordTable.trackerId]}:${it[TrackRecordTable.remoteId]}" })
        return rows.map { row ->
            val id = row[MangaTable.id].value
            DuplicateSubject(
                mangaId = id,
                title = row[MangaTable.title],
                author = row[MangaTable.author],
                artist = row[MangaTable.artist],
                url = row[MangaTable.url],
                chapterNumbers = numbers[id].orEmpty().filter { it >= 0f }.toSet(),
                trackerKeys = trackers[id].orEmpty().toSet(),
                sourceId = row[MangaTable.sourceReference],
                description = row[MangaTable.description],
                chapterCount = numbers[id].orEmpty().size,
            )
        }
    }

    companion object {
        val default by lazy { ForkDuplicateService() }
        private const val NO_HASH = Long.MIN_VALUE + 1
        private val coverHashes = ConcurrentHashMap<Int, Long>()
    }
}
