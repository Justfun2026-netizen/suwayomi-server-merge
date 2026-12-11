/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.merge

import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import suwayomi.tachidesk.fork.ForkGate
import suwayomi.tachidesk.fork.ForkTestFixtures
import suwayomi.tachidesk.fork.database.ForkChapterLinkTable
import suwayomi.tachidesk.fork.database.ForkChapterPartTable
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.test.ApplicationTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The old merge health check and repair (six issue codes) on the linked-chapter model. */
class ForkMergeHealthTest : ApplicationTest() {
    private val service = ForkMergeService(gate = ForkGate.allOn, policy = { ForkTestFixtures.allOnMergePolicy })
    private val health = ForkMergeHealth(gate = ForkGate.allOn, merge = service)

    @BeforeEach
    fun setUp() = ForkTestFixtures.reset()

    @AfterEach
    fun tearDown() = ForkTestFixtures.reset()

    private class Merged(
        val a: Int,
        val b: Int,
        val chaptersOfA: List<Int>,
        val chaptersOfB: List<Int>,
        val mergedMangaId: Int,
    )

    private fun mirror(): Merged {
        val a = ForkTestFixtures.manga("Series A")
        val b = ForkTestFixtures.manga("Series B")
        val chaptersOfA = (1..3).map { ForkTestFixtures.chapter(a, it.toFloat(), it) }
        val chaptersOfB = (1..3).map { ForkTestFixtures.chapter(b, it.toFloat(), it) }
        val created = service.create(CreateMergeRequest(listOf(a, b), MergeMode.MIRROR))
        return Merged(a, b, chaptersOfA, chaptersOfB, created.mergedMangaId)
    }

    private fun codes(result: MergeHealthResult) = result.issues.map { it.code }

    @Test
    fun `a fresh merge is healthy`() {
        val merged = mirror()
        val result = health.check(merged.mergedMangaId, repair = false)
        assertTrue(result.ok)
        assertEquals(emptyList(), result.issues)
    }

    @Test
    fun `a manga that is not a merge is reported`() {
        val merged = mirror()
        val result = health.check(merged.a, repair = false)
        assertFalse(result.ok)
        assertEquals(listOf("NOT_MERGED_MANGA"), codes(result))
        assertFalse(result.issues.single().repairable)
    }

    @Test
    fun `a deleted source chapter is found and repair links the other source`() {
        val merged = mirror()
        transaction { ChapterTable.deleteWhere { ChapterTable.id eq merged.chaptersOfA[0] } }

        val found = health.check(merged.mergedMangaId, repair = false)
        assertFalse(found.ok)
        assertEquals(listOf("MISSING_SOURCE_CHAPTER"), codes(found))
        assertTrue(found.issues.single().repairable)
        assertEquals(merged.a, found.issues.single().sourceMangaId)

        val repaired = health.check(merged.mergedMangaId, repair = true)
        assertTrue(repaired.ok)
        assertEquals(emptyList(), repaired.issues)
        assertTrue(repaired.repaired > 0)
    }

    @Test
    fun `a chapter the merge already flagged as removed from its source is only a warning`() {
        val merged = mirror()
        transaction {
            ForkChapterLinkTable.update({ ForkChapterLinkTable.sourceChapterId eq merged.chaptersOfA[0] }) {
                it[ForkChapterLinkTable.status] = LinkStatus.SOURCE_MISSING.name
            }
            ChapterTable.deleteWhere { ChapterTable.id eq merged.chaptersOfA[0] }
        }

        val found = health.check(merged.mergedMangaId, repair = false)
        assertTrue(found.ok)
        assertEquals(listOf("MISSING_SOURCE_CHAPTER"), codes(found))
        assertEquals("WARN", found.issues.single().severity)
        assertFalse(found.issues.single().repairable)
    }

    @Test
    fun `a stale page count is info and repair corrects it`() {
        val merged = mirror()
        val virtualId =
            ForkTestFixtures
                .chaptersOf(merged.mergedMangaId)
                .first { it[ChapterTable.chapter_number] == 1f }[ChapterTable.id]
                .value
        transaction {
            ChapterTable.update({ ChapterTable.id eq merged.chaptersOfA[0] }) { it[ChapterTable.pageCount] = 12 }
            ChapterTable.update({ ChapterTable.id eq virtualId }) { it[ChapterTable.pageCount] = 10 }
        }

        val found = health.check(merged.mergedMangaId, repair = false)
        assertTrue(found.ok, "info does not make a merge unhealthy")
        assertEquals(listOf("STALE_PAGE_COUNT"), codes(found))
        assertEquals("INFO", found.issues.single().severity)

        val repaired = health.check(merged.mergedMangaId, repair = true)
        assertEquals(emptyList(), repaired.issues)
        assertEquals(12, ForkTestFixtures.chapterRow(virtualId)[ChapterTable.pageCount])
    }

    @Test
    fun `broken parts and invalid ranges are errors that are not repairable`() {
        val merged = mirror()
        val virtualId = ForkTestFixtures.chaptersOf(merged.mergedMangaId).first()[ChapterTable.id].value
        transaction {
            ForkChapterPartTable.insert {
                it[ForkChapterPartTable.mergedChapterId] = virtualId
                it[ForkChapterPartTable.partIndex] = 0
                it[ForkChapterPartTable.sourceChapterId] = null
                it[ForkChapterPartTable.sourceMangaId] = merged.a
                it[ForkChapterPartTable.pageStart] = 5
                it[ForkChapterPartTable.pageEnd] = 2
                it[ForkChapterPartTable.sourcePageCountSnapshot] = 8
                it[ForkChapterPartTable.status] = LinkStatus.OK.name
            }
        }

        val result = health.check(merged.mergedMangaId, repair = false)
        assertFalse(result.ok)
        assertEquals(setOf("BROKEN_VIRTUAL_PART", "INVALID_VIRTUAL_RANGE"), codes(result).toSet())
        assertTrue(result.issues.none { it.repairable })
    }
}
