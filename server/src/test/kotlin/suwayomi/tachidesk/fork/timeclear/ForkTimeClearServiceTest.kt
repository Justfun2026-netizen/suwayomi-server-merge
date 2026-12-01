package suwayomi.tachidesk.fork.timeclear

import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import suwayomi.tachidesk.fork.ForkClock
import suwayomi.tachidesk.fork.ForkFeatureDisabledException
import suwayomi.tachidesk.fork.ForkGate
import suwayomi.tachidesk.fork.ForkRequestException
import suwayomi.tachidesk.fork.ForkTestFixtures
import suwayomi.tachidesk.fork.database.ForkTimeClearPauseTable
import suwayomi.tachidesk.fork.database.ForkTimeClearRangeTable
import suwayomi.tachidesk.fork.journal.ForkJournal
import suwayomi.tachidesk.fork.journal.ForkOperation
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.test.ApplicationTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** F15 clear / pause / resume / startup clear / no-restore guard. Written for CI; not run in the authoring sandbox. */
class ForkTimeClearServiceTest : ApplicationTest() {
    private val now = 1_000_000L
    private val service = ForkTimeClearService(gate = ForkGate.allOn)
    private var savedClock: () -> Long = ForkClock.nowSeconds

    @BeforeEach
    fun setUp() {
        savedClock = ForkClock.nowSeconds
        ForkClock.nowSeconds = { now }
        reset()
    }

    @AfterEach
    fun tearDown() {
        ForkClock.nowSeconds = savedClock
        reset()
    }

    private fun reset() {
        ForkTestFixtures.reset()
        transaction {
            ForkTimeClearRangeTable.deleteAll()
            ForkTimeClearPauseTable.deleteAll()
        }
    }

    private fun chapterAt(
        mangaId: Int,
        order: Int,
        readAt: Long = 0,
        fetchedAt: Long = 0,
        read: Boolean = true,
        page: Int = 7,
    ): Int {
        val id = ForkTestFixtures.chapter(mangaId, order.toFloat(), order, read = read, lastPageRead = page, lastReadAt = readAt)
        transaction {
            ChapterTable.update({ ChapterTable.id eq id }) {
                it[ChapterTable.fetchedAt] = fetchedAt
                it[ChapterTable.isBookmarked] = true
            }
        }
        return id
    }

    private fun readAt(id: Int) = ForkTestFixtures.chapterRow(id)[ChapterTable.lastReadAt]

    private fun fetchedAt(id: Int) = ForkTestFixtures.chapterRow(id)[ChapterTable.fetchedAt]

    @Test
    fun `history clear is inclusive, only touches lastReadAt and keeps progress`() {
        val m = ForkTestFixtures.manga("TC A")
        val before = chapterAt(m, 1, readAt = 99)
        val low = chapterAt(m, 2, readAt = 100)
        val high = chapterAt(m, 3, readAt = 200)
        val after = chapterAt(m, 4, readAt = 201)

        val result = service.clear(TimeClearKind.HISTORY, 100, 200, dryRun = false)

        assertEquals(2, result.count)
        assertEquals(listOf(99L, 0L, 0L, 201L), listOf(before, low, high, after).map { readAt(it) })
        listOf(low, high).forEach { id ->
            val row = ForkTestFixtures.chapterRow(id)
            assertTrue(row[ChapterTable.isRead])
            assertTrue(row[ChapterTable.isBookmarked])
            assertEquals(7, row[ChapterTable.lastPageRead])
        }
    }

    @Test
    fun `dry run is the default and writes nothing`() {
        val m = ForkTestFixtures.manga("TC B")
        val c = chapterAt(m, 1, readAt = 150)

        val preview = service.clear(TimeClearKind.HISTORY, 100, 200)

        assertTrue(preview.dryRun)
        assertEquals(1, preview.count)
        assertEquals(150L, readAt(c))
        assertEquals(0, transaction { ForkTimeClearRangeTable.selectAll().count() }.toInt())
        assertNull(preview.journalId)
    }

    @Test
    fun `invalid ranges are rejected and the future is never cleared or recorded`() {
        assertFailsWith<ForkRequestException> { service.clear(TimeClearKind.HISTORY, 200, 100, dryRun = false) }
        assertFailsWith<ForkRequestException> { service.clear(TimeClearKind.HISTORY, -1, 100, dryRun = false) }

        val m = ForkTestFixtures.manga("TC C")
        val future = chapterAt(m, 1, readAt = now + 500)
        val result = service.clear(TimeClearKind.HISTORY, 1, now + 1000, dryRun = false)
        assertEquals(now, result.to)
        assertEquals(now + 500, readAt(future))
        assertEquals(now, transaction { ForkTimeClearRangeTable.selectAll().single()[ForkTimeClearRangeTable.toAt] })
    }

    @Test
    fun `updates clear zeroes fetchedAt only and counts library chapters`() {
        val inLibrary = ForkTestFixtures.manga("TC D", inLibrary = true)
        val outside = ForkTestFixtures.manga("TC E", inLibrary = false)
        val a = chapterAt(inLibrary, 1, fetchedAt = 500, readAt = 321)
        val b = chapterAt(outside, 1, fetchedAt = 500)

        assertEquals(1, service.clear(TimeClearKind.UPDATES, 400, 600).count)
        service.clear(TimeClearKind.UPDATES, 400, 600, dryRun = false)

        assertEquals(0L, fetchedAt(a))
        assertEquals(0L, fetchedAt(b))
        assertEquals(321L, readAt(a), "clearing Updates never touches History")
        assertTrue(ForkTestFixtures.chapterRow(a)[ChapterTable.isRead])
    }

    @Test
    fun `clearing is journaled as not undoable`() {
        val m = ForkTestFixtures.manga("TC F")
        chapterAt(m, 1, readAt = 150)
        val journalId = service.clear(TimeClearKind.HISTORY, 100, 200, dryRun = false).journalId
        val entry = ForkJournal.get(assertNotNull(journalId))
        assertEquals(ForkOperation.TIME_CLEAR, entry?.operation)
        assertFalse(entry!!.reversible)
    }

    @Test
    fun `pause then resume clears exactly the paused period and ends the pause`() {
        val m = ForkTestFixtures.manga("TC G")
        val old = chapterAt(m, 1, readAt = 900_000)
        val during = chapterAt(m, 2, readAt = 950_000)
        val status = service.pause(TimeClearKind.HISTORY)
        assertEquals(now, status.pausedSince)

        ForkClock.nowSeconds = { now + 100 }
        val reread = chapterAt(m, 3, readAt = now + 50)
        val dry = service.resume(TimeClearKind.HISTORY, dryRun = true)
        assertEquals(1, dry.count)
        assertEquals(now, service.status(TimeClearKind.HISTORY).pausedSince, "a dry run keeps the pause")

        service.resume(TimeClearKind.HISTORY, dryRun = false)

        assertEquals(900_000L, readAt(old))
        assertEquals(950_000L, readAt(during))
        assertEquals(0L, readAt(reread))
        assertNull(service.status(TimeClearKind.HISTORY).pausedSince)
        assertFailsWith<ForkRequestException> { service.resume(TimeClearKind.HISTORY, dryRun = false) }
    }

    @Test
    fun `pausing one list leaves the other recording`() {
        service.pause(TimeClearKind.HISTORY)
        assertNull(service.status(TimeClearKind.UPDATES).pausedSince)
    }

    @Test
    fun `startup clears the paused period once and a second start does nothing`() {
        val m = ForkTestFixtures.manga("TC H")
        service.pause(TimeClearKind.UPDATES)
        ForkClock.nowSeconds = { now + 60 }
        val fetched = chapterAt(m, 1, fetchedAt = now + 30)

        val first = service.autoClearOnStartup()
        assertEquals(listOf(1), first.map { it.count })
        assertEquals(0L, fetchedAt(fetched))
        assertNull(service.status(TimeClearKind.UPDATES).pausedSince)
        assertEquals(ForkOperation.TIME_CLEAR_AUTO, ForkJournal.recent(1).single().operation)
        assertEquals(1, service.status(TimeClearKind.UPDATES).lastAutoClearCount)

        assertTrue(service.autoClearOnStartup().isEmpty())
    }

    @Test
    fun `startup with a pause start in the future deletes nothing and ends the pause`() {
        val m = ForkTestFixtures.manga("TC I")
        service.pause(TimeClearKind.HISTORY)
        val c = chapterAt(m, 1, readAt = now + 10)
        ForkClock.nowSeconds = { now - 5000 }

        assertTrue(service.autoClearOnStartup().isEmpty())
        assertEquals(now + 10, readAt(c))
        assertNull(service.status(TimeClearKind.HISTORY).pausedSince)
    }

    @Test
    fun `startup does nothing when the feature is off`() {
        service.pause(TimeClearKind.HISTORY)
        val off = ForkTimeClearService(gate = ForkGate.allOff)
        assertTrue(off.autoClearOnStartup().isEmpty())
        assertEquals(now, service.status(TimeClearKind.HISTORY).pausedSince)
    }

    @Test
    fun `every operation is gated`() {
        val off = ForkTimeClearService(gate = ForkGate.allOff)
        assertFailsWith<ForkFeatureDisabledException> { off.clear(TimeClearKind.HISTORY, 1, 2) }
        assertFailsWith<ForkFeatureDisabledException> { off.pause(TimeClearKind.HISTORY) }
        assertFailsWith<ForkFeatureDisabledException> { off.resume(TimeClearKind.HISTORY) }
        assertFailsWith<ForkFeatureDisabledException> { off.status(TimeClearKind.HISTORY) }
        assertEquals(TimeClearGuard.NONE, off.guard())
    }

    @Test
    fun `guard drops timestamps in cleared ranges for good and merges touching ranges`() {
        service.clear(TimeClearKind.HISTORY, 100, 200, dryRun = false)
        service.clear(TimeClearKind.HISTORY, 201, 300, dryRun = false)
        service.clear(TimeClearKind.UPDATES, 500, 600, dryRun = false)

        val guard = service.guard()
        assertEquals(0L, guard.history(100))
        assertEquals(0L, guard.history(250))
        assertEquals(0L, guard.history(300))
        assertEquals(99L, guard.history(99))
        assertEquals(301L, guard.history(301))
        assertEquals(250L, guard.updates(250), "History ranges do not affect Updates")
        assertEquals(0L, guard.updates(550))
        assertEquals(0L, guard.history(0))
        val storedHistoryRanges =
            transaction {
                ForkTimeClearRangeTable
                    .selectAll()
                    .where { ForkTimeClearRangeTable.kind eq "HISTORY" }
                    .count()
            }
        assertEquals(1, storedHistoryRanges.toInt())
    }

    @Test
    fun `a paused period that is cleared is also remembered by the guard`() {
        service.pause(TimeClearKind.UPDATES)
        ForkClock.nowSeconds = { now + 100 }
        service.resume(TimeClearKind.UPDATES, dryRun = false)
        assertEquals(0L, service.guard().updates(now + 40))
        assertEquals(now - 1, service.guard().updates(now - 1))
    }
}
