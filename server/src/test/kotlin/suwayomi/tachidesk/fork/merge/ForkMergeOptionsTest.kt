/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.merge

import suwayomi.tachidesk.graphql.types.MergeDedupeStrategy
import suwayomi.tachidesk.graphql.types.MergeUnnumberedChapterMatching
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The merge options of the old merge dialog on the linked model: strategies, orders, filters, gaps and conflicts. */
class ForkMergeOptionsTest {
    private var nextId = 1

    private fun ch(
        source: Int,
        number: Float,
        order: Int = 0,
        name: String = "Chapter $number",
        upload: Long = 0,
        fetched: Long = 0,
        downloaded: Boolean = false,
        read: Boolean = false,
        bookmarked: Boolean = false,
    ) = PlanChapter(
        id = nextId++,
        sourceMangaId = source,
        url = "/$source/${nextId}",
        name = name,
        number = number,
        scanlator = null,
        uploadDate = upload,
        pageCount = 10,
        sourceOrder = order,
        fetchedAt = fetched,
        isDownloaded = downloaded,
        isRead = read,
        isBookmarked = bookmarked,
    )

    private fun source(
        id: Int,
        rank: Int,
        chapters: List<PlanChapter>,
        offset: Float = 0f,
    ) = PlanSource(id, rank, offset, true, chapters)

    private fun plan(
        mode: MergeMode,
        sources: List<PlanSource>,
        options: MergeOptions = MergeOptions(),
        strategy: MergeDedupeStrategy = MergeDedupeStrategy.PREFERRED_SOURCE,
    ) = ForkMergePlanner.plan(
        PlanInput(mode, sources, options),
        strategy,
        MergeUnnumberedChapterMatching.TITLE_SCANLATOR,
        fallbacksEnabled = true,
    )

    @Test
    fun `KEEP_ALL keeps equal numbers from every source`() {
        val a = source(1, 0, listOf(ch(1, 1f), ch(1, 2f)))
        val b = source(2, 1, listOf(ch(2, 1f), ch(2, 2f)))
        val result = plan(MergeMode.MIRROR, listOf(a, b), strategy = MergeDedupeStrategy.KEEP_ALL)
        assertEquals(4, result.entries.size)
        assertEquals(listOf(1f, 1f, 2f, 2f), result.entries.map { it.number })
        assertTrue(result.entries.all { it.fallbacks.isEmpty() })
    }

    @Test
    fun `KEEP_FIRST_MANGA keeps every chapter of the first source and fills only missing numbers from later ones`() {
        val a = source(1, 0, listOf(ch(1, 1f), ch(1, 1f), ch(1, 2f)))
        val b = source(2, 1, listOf(ch(2, 1f), ch(2, 2f), ch(2, 3f)))
        val result = plan(MergeMode.MIRROR, listOf(a, b), strategy = MergeDedupeStrategy.KEEP_FIRST_MANGA)
        assertEquals(listOf(1f, 1f, 2f, 3f), result.entries.map { it.number })
        assertEquals(listOf(1, 1, 1, 2), result.entries.map { it.primary.sourceMangaId })
    }

    @Test
    fun `only missing from later sources drops numbers an earlier source has`() {
        val a = source(1, 0, listOf(ch(1, 1f), ch(1, 2f)))
        val b = source(2, 1, listOf(ch(2, 2f), ch(2, 3f)))
        val c = source(3, 2, listOf(ch(3, 3f), ch(3, 4f)))
        val result = plan(MergeMode.MIRROR, listOf(a, b, c), MergeOptions(onlyMissingFromLaterSources = true))
        assertEquals(listOf(1f, 2f, 3f, 4f), result.entries.map { it.number })
        assertEquals(listOf(1, 1, 2, 3), result.entries.map { it.primary.sourceMangaId })
        assertTrue(result.entries.all { it.fallbacks.isEmpty() }, "the later copies are not kept as fallbacks")
    }

    @Test
    fun `only missing from later sources compares numbers with the offset in a sequence`() {
        val a = source(1, 0, listOf(ch(1, 1f), ch(1, 2f)))
        val b = source(2, 1, listOf(ch(2, 1f), ch(2, 2f), ch(2, 3f)), offset = 1f)
        val result = plan(MergeMode.SEQUENCE, listOf(a, b), MergeOptions(onlyMissingFromLaterSources = true))
        // source 2 numbers become 2, 3, 4; the 2 already exists in source 1
        assertEquals(listOf(1f, 2f, 3f, 4f), result.entries.map { it.number })
        assertEquals(listOf(1, 1, 2, 2), result.entries.map { it.primary.sourceMangaId })
    }

    @Test
    fun `upload date and fetch time orders sort by that value`() {
        val a = source(1, 0, listOf(ch(1, 1f, upload = 30, fetched = 5), ch(1, 2f, upload = 10, fetched = 6)))
        val b = source(2, 1, listOf(ch(2, 3f, upload = 20, fetched = 4)))
        val byUpload = plan(MergeMode.MIRROR, listOf(a, b), MergeOptions(chapterOrder = "UPLOAD_DATE"))
        assertEquals(listOf(2f, 3f, 1f), byUpload.entries.map { it.number })
        val byFetch = plan(MergeMode.MIRROR, listOf(a, b), MergeOptions(chapterOrder = "FETCHED_AT"))
        assertEquals(listOf(3f, 1f, 2f), byFetch.entries.map { it.number })
    }

    @Test
    fun `source blocks keep each source together in its rank order`() {
        val a = source(1, 0, listOf(ch(1, 1f), ch(1, 3f)))
        val b = source(2, 1, listOf(ch(2, 2f), ch(2, 4f)))
        val blocks = plan(MergeMode.MIRROR, listOf(a, b), MergeOptions(chapterOrder = "SOURCE_BLOCKS"), MergeDedupeStrategy.KEEP_ALL)
        assertEquals(listOf(1, 1, 2, 2), blocks.entries.map { it.primary.sourceMangaId })
        assertEquals(listOf(1f, 3f, 2f, 4f), blocks.entries.map { it.number })
    }

    @Test
    fun `natural name order puts chapter 2 before chapter 10`() {
        val a = source(1, 0, listOf(ch(1, 10f, name = "Chapter 10"), ch(1, 2f, name = "chapter 2"), ch(1, 1f, name = "Chapter 1")))
        val result = plan(MergeMode.MIRROR, listOf(a, source(2, 1, emptyList())), MergeOptions(chapterOrder = "NAME_NATURAL"))
        assertEquals(listOf("Chapter 1", "chapter 2", "Chapter 10"), result.entries.map { it.primary.name })
    }

    @Test
    fun `natural compare handles leading zeros and equal prefixes`() {
        assertTrue(ForkMergePlanner.naturalCompare("Ch 02", "Ch 10") < 0)
        assertTrue(ForkMergePlanner.naturalCompare("Ch 9", "Ch 09") == 0)
        assertTrue(ForkMergePlanner.naturalCompare("Ch", "Ch 1") < 0)
        assertTrue(ForkMergePlanner.naturalCompare("b", "A") > 0)
    }

    @Test
    fun `manual order follows the listed entry keys and the rest follows by number`() {
        val a = source(1, 0, listOf(ch(1, 1f), ch(1, 2f), ch(1, 3f), ch(1, 4f)))
        val result =
            plan(
                MergeMode.MIRROR,
                listOf(a, source(2, 1, emptyList())),
                MergeOptions(chapterOrder = "MANUAL", manualOrder = listOf("n:3", "n:1")),
            )
        assertEquals(listOf(3f, 1f, 2f, 4f), result.entries.map { it.number })
    }

    @Test
    fun `an unknown order name falls back to the mode default`() {
        val a = source(1, 0, listOf(ch(1, 2f), ch(1, 1f)))
        val result = plan(MergeMode.MIRROR, listOf(a, source(2, 1, emptyList())), MergeOptions(chapterOrder = "NOPE"))
        assertEquals(listOf(1f, 2f), result.entries.map { it.number })
    }

    @Test
    fun `conflicts name the kept chapter and its duplicates and gaps are numbers more than one apart`() {
        val a = source(1, 0, listOf(ch(1, 1f), ch(1, 2f), ch(1, 5f)))
        val b = source(2, 1, listOf(ch(2, 2f), ch(2, 5f)))
        val result = plan(MergeMode.MIRROR, listOf(a, b))
        assertEquals(listOf(2f, 5f), result.conflicts.map { it.number })
        val first = result.conflicts.first()
        assertEquals(a.chapters[1].id, first.keptChapterId)
        assertEquals(listOf(b.chapters[0].id), first.duplicateChapterIds)
        assertEquals(listOf(PlanGap(2f, 5f)), result.gaps)
    }

    @Test
    fun `KEEP_ALL and manual choice report no conflicts`() {
        val a = source(1, 0, listOf(ch(1, 1f)))
        val b = source(2, 1, listOf(ch(2, 1f)))
        assertEquals(0, plan(MergeMode.MIRROR, listOf(a, b), strategy = MergeDedupeStrategy.KEEP_ALL).conflicts.size)
        assertEquals(0, plan(MergeMode.MIRROR, listOf(a, b), strategy = MergeDedupeStrategy.MANUAL_PER_CHAPTER).conflicts.size)
    }

    @Test
    fun `a sequence reports numbers that repeat after the offsets as conflicts without a kept chapter`() {
        val a = source(1, 0, listOf(ch(1, 1f), ch(1, 2f)))
        val b = source(2, 1, listOf(ch(2, 1f), ch(2, 2f)), offset = 1f)
        val result = plan(MergeMode.SEQUENCE, listOf(a, b))
        assertEquals(listOf(2f), result.conflicts.map { it.number })
        assertEquals(null, result.conflicts.single().keptChapterId)
        assertEquals(4, result.entries.size, "a sequence never drops chapters")
    }

    @Test
    fun `the creation filter lists the entries that do not pass and refuses to empty a source`() {
        val a = source(1, 0, listOf(ch(1, 1f, read = true), ch(1, 2f, read = false)))
        val b = source(2, 1, listOf(ch(2, 3f, read = false)))
        val result = plan(MergeMode.MIRROR, listOf(a, b))
        val onlyUnread = MergeChapterFilter(read = false)
        assertEquals(setOf("n:1"), ForkMergePlanner.filteredOutKeys(result, onlyUnread))
        assertEquals(emptyList(), ForkMergePlanner.sourcesEmptiedBy(listOf(a, b), onlyUnread))
        assertEquals(listOf(1, 2), ForkMergePlanner.sourcesEmptiedBy(listOf(a, b), MergeChapterFilter(downloaded = true)))
        assertEquals(emptySet(), ForkMergePlanner.filteredOutKeys(result, MergeChapterFilter()))
        assertEquals(emptySet(), ForkMergePlanner.filteredOutKeys(result, null))
    }

    @Test
    fun `automatic offsets continue after the highest number of the sources before`() {
        val offsets = ForkMergePlanner.automaticOffsets(listOf(1 to listOf(1f, 2f, 30f), 2 to listOf(-1f, 12f), 3 to emptyList()))
        assertEquals(mapOf(1 to 0f, 2 to 30f, 3 to 42f), offsets)
    }

    @Test
    fun `new options default to the old behaviour so stored options keep working`() {
        val options = MergeOptions()
        assertEquals(null, options.chapterOrder)
        assertEquals(false, options.onlyMissingFromLaterSources)
        assertTrue(options.manualOrder.isEmpty())
    }
}
