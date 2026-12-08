/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.merge

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import suwayomi.tachidesk.fork.ForkGate
import suwayomi.tachidesk.fork.ForkRequestException
import suwayomi.tachidesk.fork.ForkTestFixtures
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.test.ApplicationTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The merge options of the old merge dialog through the service: automatic offsets, creation filter, orders. */
class ForkMergeOptionsServiceTest : ApplicationTest() {
    private val service = ForkMergeService(gate = ForkGate.allOn, policy = { ForkTestFixtures.allOnMergePolicy })

    @BeforeEach
    fun setUp() = ForkTestFixtures.reset()

    @AfterEach
    fun tearDown() = ForkTestFixtures.reset()

    private fun numbersInOrder(mergedMangaId: Int) =
        ForkTestFixtures
            .chaptersOf(mergedMangaId)
            .sortedBy { it[ChapterTable.sourceOrder] }
            .map { it[ChapterTable.chapter_number] }

    @Test
    fun `a sequence without offsets continues each source after the one before`() {
        val a = ForkTestFixtures.manga("Part A")
        val b = ForkTestFixtures.manga("Part B")
        (1..3).forEach { ForkTestFixtures.chapter(a, it.toFloat(), it) }
        (1..2).forEach { ForkTestFixtures.chapter(b, it.toFloat(), it) }

        val request = CreateMergeRequest(listOf(a, b), MergeMode.SEQUENCE)
        val preview = service.preview(request)
        assertEquals(mapOf(a to 0f, b to 3f), preview.offsets)
        assertEquals(listOf(1f, 2f, 3f, 4f, 5f), preview.plan.entries.map { it.number })

        val created = service.create(request)
        assertEquals(5, created.reconcile.total)
        assertEquals(preview.plan.entries.size, created.reconcile.total, "D28: the preview is the plan that is created")
    }

    @Test
    fun `explicit offsets are never replaced by automatic ones`() {
        val a = ForkTestFixtures.manga("Part A")
        val b = ForkTestFixtures.manga("Part B")
        ForkTestFixtures.chapter(a, 1f, 1)
        ForkTestFixtures.chapter(b, 1f, 1)
        val preview = service.preview(CreateMergeRequest(listOf(a, b), MergeMode.SEQUENCE, offsets = mapOf(a to 0f, b to 10f)))
        assertEquals(listOf(1f, 11f), preview.plan.entries.map { it.number })
    }

    @Test
    fun `the creation filter hides what does not match as excluded entries and the preview shows the same`() {
        val a = ForkTestFixtures.manga("Hero A")
        val b = ForkTestFixtures.manga("Hero B")
        ForkTestFixtures.chapter(a, 1f, 1, read = true)
        ForkTestFixtures.chapter(a, 2f, 2)
        ForkTestFixtures.chapter(b, 3f, 1)

        val request = CreateMergeRequest(listOf(a, b), MergeMode.MIRROR, chapterFilter = MergeChapterFilter(read = false))
        val preview = service.preview(request)
        assertEquals(listOf("n:1"), preview.plan.excludedEntryKeys)
        assertEquals(listOf(2f, 3f), preview.plan.entries.map { it.number })

        val created = service.create(request)
        assertEquals(2, created.reconcile.total)
        val group = ForkMergeRepository.groupByMergedManga(created.mergedMangaId)!!
        assertEquals(setOf("n:1"), group.options.excludedEntryKeys, "the hidden chapter can be shown again in the manager")
    }

    @Test
    fun `a filter that empties a source is refused as a partial merge`() {
        val a = ForkTestFixtures.manga("Hero A")
        val b = ForkTestFixtures.manga("Hero B")
        ForkTestFixtures.chapter(a, 1f, 1, downloaded = true)
        ForkTestFixtures.chapter(b, 2f, 1)

        val request = CreateMergeRequest(listOf(a, b), MergeMode.MIRROR, chapterFilter = MergeChapterFilter(downloaded = true))
        assertEquals("PARTIAL_MERGE", assertFailsWith<ForkRequestException> { service.preview(request) }.code)
        assertEquals("PARTIAL_MERGE", assertFailsWith<ForkRequestException> { service.create(request) }.code)
    }

    @Test
    fun `KEEP_ALL keeps equal numbers and only-missing keeps later duplicates out`() {
        val a = ForkTestFixtures.manga("Hero A")
        val b = ForkTestFixtures.manga("Hero B")
        ForkTestFixtures.chapter(a, 1f, 1)
        ForkTestFixtures.chapter(a, 2f, 2)
        ForkTestFixtures.chapter(b, 2f, 1)
        ForkTestFixtures.chapter(b, 3f, 2)

        val keepAll =
            service.preview(CreateMergeRequest(listOf(a, b), MergeMode.MIRROR, options = MergeOptions(dedupeStrategy = "KEEP_ALL")))
        assertEquals(listOf(1f, 2f, 2f, 3f), keepAll.plan.entries.map { it.number })

        val onlyMissing =
            service.preview(CreateMergeRequest(listOf(a, b), MergeMode.MIRROR, options = MergeOptions(onlyMissingFromLaterSources = true)))
        assertEquals(listOf(1f, 2f, 3f), onlyMissing.plan.entries.map { it.number })
        assertEquals(1, onlyMissing.plan.conflicts.size)
        assertTrue(onlyMissing.plan.gaps.isEmpty(), "no gap between 1, 2 and 3")
    }

    @Test
    fun `manual order is stored in the options and drives the chapter order`() {
        val a = ForkTestFixtures.manga("Hero A")
        val b = ForkTestFixtures.manga("Hero B")
        (1..4).forEach { ForkTestFixtures.chapter(a, it.toFloat(), it) }
        ForkTestFixtures.chapter(b, 5f, 1)
        val created = service.create(CreateMergeRequest(listOf(a, b), MergeMode.MIRROR))
        assertEquals(listOf(1f, 2f, 3f, 4f, 5f), numbersInOrder(created.mergedMangaId))

        val groupId = created.groupId
        service.updateOptions(groupId) { it.copy(chapterOrder = MergeChapterOrder.MANUAL.name, manualOrder = listOf("n:4", "n:2")) }
        assertEquals(listOf(4f, 2f, 1f, 3f, 5f), numbersInOrder(created.mergedMangaId))
    }

    @Test
    fun `a stored chapter order survives a refresh of the plan`() {
        val a = ForkTestFixtures.manga("Hero A")
        val b = ForkTestFixtures.manga("Hero B")
        ForkTestFixtures.chapter(a, 1f, 1, name = "Chapter 10")
        ForkTestFixtures.chapter(a, 2f, 2, name = "Chapter 2")
        ForkTestFixtures.chapter(b, 3f, 1, name = "Chapter 3")
        val options = MergeOptions(chapterOrder = "NAME_NATURAL")
        val created = service.create(CreateMergeRequest(listOf(a, b), MergeMode.MIRROR, options = options))
        assertEquals(listOf(2f, 3f, 1f), numbersInOrder(created.mergedMangaId))
        val again = service.reconcile(created.groupId)
        assertEquals(0, again.updated + again.added + again.removed)
        assertTrue(numbersInOrder(created.mergedMangaId) == listOf(2f, 3f, 1f))
    }
}
