/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.merge

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import suwayomi.tachidesk.fork.ForkGate
import suwayomi.tachidesk.fork.ForkRequestException
import suwayomi.tachidesk.fork.ForkTestFixtures
import suwayomi.tachidesk.graphql.types.MergeProgressStage
import suwayomi.tachidesk.graphql.types.MergeProgressType
import suwayomi.tachidesk.test.ApplicationTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Downloads of a merge and the progress of its creation (old MATERIALIZE / ONLINE_ONLY modes, downloadMergedManga, mergeProgress). */
class ForkMergeDownloadsTest : ApplicationTest() {
    private val queued = mutableListOf<List<Int>>()
    private var enqueueFails = false
    private val service =
        ForkMergeService(
            gate = ForkGate.allOn,
            policy = { ForkTestFixtures.allOnMergePolicy },
            enqueueDownloads = {
                if (enqueueFails) error("queue is full")
                queued += it
            },
        )

    @BeforeEach
    fun setUp() {
        ForkTestFixtures.reset()
        ForkMergeHooks.gate = ForkGate.allOn
        queued.clear()
        enqueueFails = false
    }

    @AfterEach
    fun tearDown() {
        ForkMergeHooks.gate = ForkGate.production
        ForkTestFixtures.reset()
    }

    private class Pair2(
        val a: Int,
        val b: Int,
        val chaptersOfA: List<Int>,
    )

    private fun twoSources(): Pair2 {
        val a = ForkTestFixtures.manga("Series A")
        val b = ForkTestFixtures.manga("Series B")
        val chaptersOfA = (1..3).map { ForkTestFixtures.chapter(a, it.toFloat(), it) }
        (1..3).forEach { ForkTestFixtures.chapter(b, it.toFloat(), it) }
        return Pair2(a, b, chaptersOfA)
    }

    @Test
    fun `a materialize merge queues the real chapters behind it once`() {
        val s = twoSources()
        val created =
            service.create(CreateMergeRequest(listOf(s.a, s.b), MergeMode.MIRROR, options = MergeOptions(offlineMode = "MATERIALIZE")))

        assertEquals(1, queued.size)
        assertEquals(s.chaptersOfA.toSet(), queued.single().toSet(), "mirrored chapters are queued once, from the preferred source")
        assertEquals(queued.single().size, queued.single().distinct().size)
        assertTrue(created.warnings.none { it.contains("queued") })
    }

    @Test
    fun `the old mode name is understood too`() {
        val s = twoSources()
        service.create(CreateMergeRequest(listOf(s.a, s.b), MergeMode.MIRROR, options = MergeOptions(offlineMode = "MATERIALIZE_MERGED_DOWNLOADS")))
        assertEquals(1, queued.size)
    }

    @Test
    fun `use existing downloads and online only queue nothing at creation`() {
        val s = twoSources()
        service.create(CreateMergeRequest(listOf(s.a, s.b), MergeMode.MIRROR))
        assertTrue(queued.isEmpty())

        val c = ForkTestFixtures.manga("Series C")
        val d = ForkTestFixtures.manga("Series D")
        ForkTestFixtures.chapter(c, 1f, 1)
        ForkTestFixtures.chapter(d, 1f, 1)
        service.create(CreateMergeRequest(listOf(c, d), MergeMode.MIRROR, options = MergeOptions(offlineMode = "ONLINE_ONLY")))
        assertTrue(queued.isEmpty())
    }

    @Test
    fun `a failing queue never undoes the merge, it becomes a warning`() {
        val s = twoSources()
        enqueueFails = true
        val created =
            service.create(CreateMergeRequest(listOf(s.a, s.b), MergeMode.MIRROR, options = MergeOptions(offlineMode = "MATERIALIZE")))

        assertEquals(3, ForkTestFixtures.chaptersOf(created.mergedMangaId).size)
        assertTrue(created.warnings.any { it.contains("could not be queued") && it.contains("queue is full") })
    }

    @Test
    fun `download all queues the real chapters even for an online only merge`() {
        val s = twoSources()
        val created =
            service.create(CreateMergeRequest(listOf(s.a, s.b), MergeMode.MIRROR, options = MergeOptions(offlineMode = "ONLINE_ONLY")))

        assertEquals(3, service.downloadAll(created.mergedMangaId))
        assertEquals(s.chaptersOfA.toSet(), queued.single().toSet())
    }

    @Test
    fun `download all refuses a manga that is not a merge`() {
        val s = twoSources()
        val error = assertFailsWith<ForkRequestException> { service.downloadAll(s.a) }
        assertEquals("NOT_MERGED", error.code)
    }

    @Test
    fun `an online only merge is not downloaded by the stock queue, a normal one is redirected to its sources`() {
        val s = twoSources()
        val online =
            service.create(CreateMergeRequest(listOf(s.a, s.b), MergeMode.MIRROR, options = MergeOptions(offlineMode = "ONLINE_ONLY")))
        val onlineRows = ForkTestFixtures.chaptersOf(online.mergedMangaId)
        assertEquals(emptyList(), ForkMergeHooks.redirectDownloads(onlineRows))

        val c = ForkTestFixtures.manga("Series C")
        val d = ForkTestFixtures.manga("Series D")
        val chaptersOfC = (1..2).map { ForkTestFixtures.chapter(c, it.toFloat(), it) }
        (1..2).forEach { ForkTestFixtures.chapter(d, it.toFloat(), it) }
        val normal = service.create(CreateMergeRequest(listOf(c, d), MergeMode.MIRROR))
        val redirected = ForkMergeHooks.redirectDownloads(ForkTestFixtures.chaptersOf(normal.mergedMangaId))
        assertNotNull(redirected)
        assertEquals(chaptersOfC.toSet(), redirected.toSet())
    }

    private fun recordProgress(block: () -> Unit): List<MergeProgressType> {
        val seen = java.util.Collections.synchronizedList(mutableListOf<MergeProgressType>())
        val scope = CoroutineScope(Dispatchers.Unconfined)
        scope.launch { ForkMergeProgress.events.collect { seen += it } }
        try {
            block()
        } finally {
            scope.cancel()
        }
        return seen.toList()
    }

    @Test
    fun `creating a merge reports its stages and ends with done and the merged manga`() {
        val s = twoSources()
        lateinit var created: MergeResult
        val events = recordProgress { created = service.create(CreateMergeRequest(listOf(s.a, s.b), MergeMode.MIRROR)) }

        val stages = events.map { it.stage }
        assertEquals(
            listOf(
                MergeProgressStage.VALIDATING,
                MergeProgressStage.COLLECTING_CHAPTERS,
                MergeProgressStage.DEDUPLICATING,
                MergeProgressStage.SORTING,
                MergeProgressStage.INSERTING,
                MergeProgressStage.DONE,
            ),
            stages,
        )
        assertEquals(created.mergedMangaId, events.last().mergedMangaId)
        assertEquals("Merge complete", events.last().message)
    }

    @Test
    fun `a merge that fails reports error`() {
        val a = ForkTestFixtures.manga("Only")
        val events =
            recordProgress {
                assertFailsWith<ForkRequestException> { service.create(CreateMergeRequest(listOf(a), MergeMode.MIRROR)) }
            }
        assertEquals(MergeProgressStage.ERROR, events.last().stage)
        assertTrue(events.none { it.stage == MergeProgressStage.DONE })
    }
}
