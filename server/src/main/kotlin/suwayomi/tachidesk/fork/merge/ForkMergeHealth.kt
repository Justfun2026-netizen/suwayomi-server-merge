/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.merge

import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.fork.ForkFeatureAvailability.Feature
import suwayomi.tachidesk.fork.ForkGate
import suwayomi.tachidesk.fork.database.ForkChapterLinkTable
import suwayomi.tachidesk.fork.database.ForkChapterPartTable
import suwayomi.tachidesk.fork.journal.ForkJournal
import suwayomi.tachidesk.fork.journal.ForkOperation
import suwayomi.tachidesk.fork.require
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.server.database.dbTransaction

/** The six codes of the old `mergeHealth`, kept so the merge manager shows the same wording. */
enum class MergeHealthCode {
    NOT_MERGED_MANGA,
    MISSING_SOURCE_MANGA,
    MISSING_SOURCE_CHAPTER,
    STALE_PAGE_COUNT,
    BROKEN_VIRTUAL_PART,
    INVALID_VIRTUAL_RANGE,
}

@Serializable
data class MergeHealthIssue(
    /** ERROR, WARN or INFO. */
    val severity: String,
    val code: String,
    val message: String,
    val mangaId: Int,
    val chapterId: Int?,
    val sourceMangaId: Int?,
    val sourceChapterId: Int?,
    val repairable: Boolean,
)

data class MergeHealthResult(
    val mergedMangaId: Int,
    val ok: Boolean,
    val issues: List<MergeHealthIssue>,
    /** Chapters re-linked and page counts corrected by a repair run (0 for a plain check). */
    val repaired: Int = 0,
)

/**
 * Health check and repair of one merge (old `mergeHealth` / `repairMergedManga`), on the linked-chapter model:
 * links replace the old `merge_source_*` columns, parts replace the old virtual chapter parts. `repair` runs
 * first (as before) and the result lists what is still wrong afterwards.
 */
class ForkMergeHealth(
    private val gate: ForkGate = ForkGate.production,
    private val merge: ForkMergeService = ForkMergeService.default,
) {
    fun check(
        mergedMangaId: Int,
        repair: Boolean,
    ): MergeHealthResult {
        gate.require(Feature.MERGE)
        val group = ForkMergeRepository.groupByMergedManga(mergedMangaId)
        if (group == null) {
            return MergeHealthResult(
                mergedMangaId,
                false,
                listOf(
                    MergeHealthIssue(
                        "ERROR",
                        MergeHealthCode.NOT_MERGED_MANGA.name,
                        "Target manga is not a merged manga",
                        mergedMangaId,
                        null,
                        null,
                        null,
                        false,
                    ),
                ),
            )
        }

        var repaired = 0
        if (repair) {
            val before = dbTransaction { findIssues(mergedMangaId) }
            val reconciled = merge.reconcile(group.id)
            syncPageCounts(mergedMangaId)
            val after = dbTransaction { findIssues(mergedMangaId) }
            // what a repair did: problems that are gone, plus chapters the re-plan added or removed
            repaired = (before.size - after.size).coerceAtLeast(0) + reconciled.added + reconciled.removed
            if (repaired > 0) {
                ForkJournal.record(
                    ForkOperation.DOCTOR_REPAIR,
                    """{"mergeHealthRepair":true,"repaired":$repaired}""",
                    groupId = group.id,
                    mangaId = mergedMangaId,
                    reversible = false,
                )
            }
        }

        val issues = dbTransaction { findIssues(mergedMangaId) }
        return MergeHealthResult(mergedMangaId, issues.none { it.severity == "ERROR" }, issues, repaired)
    }

    /**
     * A chapter the source no longer has. When the merge already flagged it (SOURCE_MISSING, setting `mergeDetectRemovedChapters`)
     * it is kept on purpose so reading progress is not lost, so it is only a warning; otherwise it is an error that a repair can fix.
     */
    private fun missingSourceChapter(
        link: ResultRow,
        mergedMangaId: Int,
        mangaExists: Boolean,
    ): MergeHealthIssue {
        val keptOnPurpose = link[ForkChapterLinkTable.status] == LinkStatus.SOURCE_MISSING.name
        return MergeHealthIssue(
            if (keptOnPurpose) "WARN" else "ERROR",
            MergeHealthCode.MISSING_SOURCE_CHAPTER.name,
            if (keptOnPurpose) {
                "Chapter was removed from its source and is kept so reading progress is not lost"
            } else {
                "Merged chapter cannot find its original source chapter"
            },
            mergedMangaId,
            link[ForkChapterLinkTable.mergedChapterId],
            link[ForkChapterLinkTable.sourceMangaId],
            link[ForkChapterLinkTable.sourceChapterId],
            mangaExists && !keptOnPurpose,
        )
    }

    private fun findIssues(mergedMangaId: Int): List<MergeHealthIssue> {
        val issues = mutableListOf<MergeHealthIssue>()
        val virtualRows = ChapterTable.selectAll().where { ChapterTable.manga eq mergedMangaId }.toList()
        val virtualIds = virtualRows.map { it[ChapterTable.id].value }
        if (virtualIds.isEmpty()) return issues
        val virtualById = virtualRows.associateBy { it[ChapterTable.id].value }

        val links = ForkChapterLinkTable.selectAll().where { ForkChapterLinkTable.mergedChapterId inList virtualIds }.toList()
        val sourceChapterIds = links.mapNotNull { it[ForkChapterLinkTable.sourceChapterId] }
        val sourceChapters =
            if (sourceChapterIds.isEmpty()) {
                emptyMap()
            } else {
                ChapterTable.selectAll().where { ChapterTable.id inList sourceChapterIds }.associateBy { it[ChapterTable.id].value }
            }
        val existingMangaIds =
            MangaTable
                .selectAll()
                .where { MangaTable.id inList links.map { it[ForkChapterLinkTable.sourceMangaId] }.distinct() }
                .map { it[MangaTable.id].value }
                .toSet()

        links.forEach { link ->
            val chapterId = link[ForkChapterLinkTable.mergedChapterId]
            val sourceMangaId = link[ForkChapterLinkTable.sourceMangaId]
            val sourceChapterId = link[ForkChapterLinkTable.sourceChapterId]
            val mangaExists = sourceMangaId in existingMangaIds

            if (!mangaExists) {
                issues +=
                    MergeHealthIssue(
                        "WARN",
                        MergeHealthCode.MISSING_SOURCE_MANGA.name,
                        "Merged chapter is missing its source manga link",
                        mergedMangaId,
                        chapterId,
                        null,
                        sourceChapterId,
                        false,
                    )
            }

            val sourceChapter = sourceChapterId?.let { sourceChapters[it] }
            if (sourceChapter == null) {
                // chapters made of parts report their broken part below
                if (link[ForkChapterLinkTable.linkKind] == LinkKind.CHAPTER.name) {
                    issues += missingSourceChapter(link, mergedMangaId, mangaExists)
                }
            } else if (link[ForkChapterLinkTable.linkKind] == LinkKind.CHAPTER.name) {
                val sourcePages = sourceChapter[ChapterTable.pageCount]
                val virtualPages = virtualById.getValue(chapterId)[ChapterTable.pageCount]
                if (sourcePages > 0 && virtualPages > 0 && virtualPages != sourcePages) {
                    issues +=
                        MergeHealthIssue(
                            "INFO",
                            MergeHealthCode.STALE_PAGE_COUNT.name,
                            "Merged chapter page count differs from the source chapter",
                            mergedMangaId,
                            chapterId,
                            sourceMangaId,
                            sourceChapterId,
                            true,
                        )
                }
            }
        }

        val partSourceIds =
            ForkChapterPartTable
                .selectAll()
                .where { ForkChapterPartTable.mergedChapterId inList virtualIds }
                .toList()
        val partChapters = existingChapterIds(partSourceIds.mapNotNull { it[ForkChapterPartTable.sourceChapterId] })
        partSourceIds.forEach { part ->
            val sourceChapterId = part[ForkChapterPartTable.sourceChapterId]
            val chapterId = part[ForkChapterPartTable.mergedChapterId]
            if (sourceChapterId == null || sourceChapterId !in partChapters) {
                issues +=
                    MergeHealthIssue(
                        "ERROR",
                        MergeHealthCode.BROKEN_VIRTUAL_PART.name,
                        "Virtual chapter part is missing its source chapter",
                        mergedMangaId,
                        chapterId,
                        part[ForkChapterPartTable.sourceMangaId],
                        sourceChapterId,
                        false,
                    )
            }
            if (part[ForkChapterPartTable.pageEnd] < part[ForkChapterPartTable.pageStart]) {
                issues +=
                    MergeHealthIssue(
                        "ERROR",
                        MergeHealthCode.INVALID_VIRTUAL_RANGE.name,
                        "Virtual chapter part #${part[ForkChapterPartTable.id].value} has an invalid page range",
                        mergedMangaId,
                        chapterId,
                        part[ForkChapterPartTable.sourceMangaId],
                        sourceChapterId,
                        false,
                    )
            }
        }
        return issues
    }

    private fun existingChapterIds(ids: List<Int>): Set<Int> {
        if (ids.isEmpty()) return emptySet()
        val rows = ChapterTable.selectAll().where { ChapterTable.id inList ids.distinct() }
        return rows.map { it[ChapterTable.id].value }.toSet()
    }

    /** Whole-chapter links: the merged chapter's known page count follows its source chapter (old repair). */
    private fun syncPageCounts(mergedMangaId: Int): Int =
        dbTransaction {
            var changed = 0
            findIssues(mergedMangaId)
                .filter { it.code == MergeHealthCode.STALE_PAGE_COUNT.name }
                .forEach { issue ->
                    val sourcePages =
                        ChapterTable
                            .selectAll()
                            .where { ChapterTable.id eq issue.sourceChapterId!! }
                            .first()[ChapterTable.pageCount]
                    ChapterTable.update({ ChapterTable.id eq issue.chapterId!! }) { it[ChapterTable.pageCount] = sourcePages }
                    changed++
                }
            changed
        }

    companion object {
        val default by lazy { ForkMergeHealth() }
    }
}
