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
import suwayomi.tachidesk.graphql.types.DuplicateSensitivityPreset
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
    /** Entries of one source that differ only by a part number or tag are one series (setting 1108). */
    val mergeSameSourceParts: Boolean = true,
) {
    companion object {
        /** Minimum and strong score of a preset; null for CUSTOM, which uses the two threshold settings. */
        fun presetThresholds(preset: DuplicateSensitivityPreset): Pair<Int, Int>? =
            when (preset) {
                DuplicateSensitivityPreset.STRICT -> 80 to 92
                DuplicateSensitivityPreset.BALANCED -> 74 to 88
                DuplicateSensitivityPreset.AGGRESSIVE -> 66 to 82
                DuplicateSensitivityPreset.CUSTOM -> null
            }

        /** Minimum and strong score for the saved preset and thresholds; the strong score is never below the minimum. */
        fun resolveThresholds(
            preset: DuplicateSensitivityPreset,
            customMin: Int,
            customStrong: Int,
        ): Pair<Int, Int> {
            val (min, strong) = presetThresholds(preset) ?: (customMin to customStrong)
            return min to maxOf(strong, min)
        }

        fun fromConfig(): DuplicateWeights {
            val (min, strong) =
                resolveThresholds(
                    serverConfig.duplicatesSensitivityPreset.value,
                    serverConfig.duplicatesMinThreshold.value,
                    serverConfig.duplicatesStrongThreshold.value,
                )
            return DuplicateWeights(
                title = serverConfig.duplicatesWeightTitle.value,
                coreTitle = serverConfig.duplicatesWeightCoreTitle.value,
                token = serverConfig.duplicatesWeightToken.value,
                alias = serverConfig.duplicatesWeightAlias.value,
                url = serverConfig.duplicatesWeightUrl.value,
                chapter = serverConfig.duplicatesWeightChapter.value,
                thumbnail = serverConfig.duplicatesWeightThumbnail.value,
                tracker = serverConfig.duplicatesWeightTracker.value,
                strongThreshold = strong,
                minThreshold = min,
                useThumbnailHash = serverConfig.duplicatesUseThumbnailHash.value,
                useTrackerMatching = serverConfig.duplicatesUseTrackerMatching.value,
                blockSequels = serverConfig.duplicatesBlockSequels.value,
                mergeSameSourceParts = serverConfig.duplicatesMergeSameSourceParts.value,
            )
        }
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
    /** Whether the manga has a cover, and when it was last fetched (for the review screens; not used for matching). */
    val hasThumbnail: Boolean = false,
    val thumbnailLastFetched: Long = 0L,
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
 * Title helpers shared by the signature table, reindex and the season-family review. The pairwise scoring itself is done
 * by the ported [suwayomi.tachidesk.fork.duplicates.matcher.DuplicateMatcher] through [ForkMatcher].
 */
object ForkDuplicateScorer {
    /** 3: the evidence-based matcher replaced scorer v2. */
    const val ALGORITHM_VERSION = 3

    private val unknownCreators = setOf("unknown", "n a", "na", "various", "anonymous", "none", "tba")

    fun normalizedTitle(title: String): String = ForkMergePlanner.normalize(title)

    /** Title without brackets and season markers ("Foo (Official) Season 2" -> "foo"). */
    fun coreTitle(title: String): String = ForkSeriesTitle.parse(title).base

    /** The season/part number written in the title as text, or null. */
    fun sequelMarker(title: String): String? = ForkSeriesTitle.parse(title).ordinal?.toString()

    fun tokens(title: String): Set<String> = normalizedTitle(title).split(' ').filter { it.length > 1 }.toSet()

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
            val matcher = ForkMatcher.create(subjects, w)
            val keys =
                if (mangaId != null) {
                    forkRequire(byId.containsKey(mangaId), "NOT_IN_LIBRARY") { "Manga $mangaId is not a visible library entry" }
                    subjects.filter { it.mangaId != mangaId }.map { ForkMatcher.pairKey(it.mangaId, mangaId) }.toSet()
                } else {
                    matcher.candidatePairs()
                }
            keys
                .asSequence()
                .map { ForkMatcher.decode(it) }
                .filterNot { it in ignored }
                .map { (a, b) -> ForkMatcher.toScore(a, b, matcher.score(a, b), w) }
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
                url = row[MangaTable.realUrl] ?: row[MangaTable.url],
                chapterNumbers = numbers[id].orEmpty().filter { it >= 0f }.toSet(),
                trackerKeys = trackers[id].orEmpty().toSet(),
                sourceId = row[MangaTable.sourceReference],
                description = row[MangaTable.description],
                chapterCount = numbers[id].orEmpty().size,
                hasThumbnail = !row[MangaTable.thumbnail_url].isNullOrBlank(),
                thumbnailLastFetched = row[MangaTable.thumbnailUrlLastFetched],
            )
        }
    }

    companion object {
        val default by lazy { ForkDuplicateService() }
        private const val NO_HASH = Long.MIN_VALUE + 1
        private val coverHashes = ConcurrentHashMap<Int, Long>()
    }
}
