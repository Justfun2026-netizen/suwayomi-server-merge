package suwayomi.tachidesk.fork.maintenance

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import suwayomi.tachidesk.fork.ForkGate
import suwayomi.tachidesk.fork.ForkTestFixtures
import suwayomi.tachidesk.manga.impl.util.getMangaDownloadDir
import suwayomi.tachidesk.test.ApplicationTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Reindex scan: how an unknown file in a manga folder is matched to a chapter (EXACT, FUZZY, AMBIGUOUS, NONE). */
class ForkReindexScanTest : ApplicationTest() {
    private val reindex = ForkReindexService(gate = ForkGate.allOn, queueBusy = { false })

    @BeforeEach
    fun setUp() = ForkTestFixtures.reset()

    @AfterEach
    fun tearDown() = ForkTestFixtures.reset()

    /** Puts one file into the manga's download folder, scans, removes the folder again and returns what the scan reported. */
    private fun scanWithFile(
        manga: Int,
        fileName: String,
    ): ReindexOrphan =
        runBlocking {
            val dir = File(getMangaDownloadDir(manga))
            dir.mkdirs()
            File(dir, fileName).writeBytes(byteArrayOf(1, 2, 3))
            try {
                reindex.scan(listOf(manga)).orphans.single()
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `a file that looks like no chapter is reported as NONE`() {
        val manga = ForkTestFixtures.manga("Reindex none")
        ForkTestFixtures.chapter(manga, 1f, 1, name = "Chapter 1")
        val orphan = scanWithFile(manga, "completely-unrelated-bonus.cbz")
        assertEquals(ReindexMatch.NONE, orphan.match)
        assertTrue(orphan.chapterIds.isEmpty())
    }

    @Test
    fun `a file whose name fits two chapters is AMBIGUOUS and lists both`() {
        val manga = ForkTestFixtures.manga("Reindex ambiguous")
        val first = ForkTestFixtures.chapter(manga, 1f, 1, name = "Chapter 1")
        val second = ForkTestFixtures.chapter(manga, 1f, 2, name = "Chapter 1")
        val orphan = scanWithFile(manga, "scan Chapter 1.cbz")
        assertEquals(ReindexMatch.AMBIGUOUS, orphan.match)
        assertEquals(setOf(first, second), orphan.chapterIds.toSet())
    }

    @Test
    fun `a slightly different name with one close chapter is FUZZY`() {
        val manga = ForkTestFixtures.manga("Reindex fuzzy")
        val chapter = ForkTestFixtures.chapter(manga, 100f, 1, name = "Chapter 100")
        val orphan = scanWithFile(manga, "Chaptr 100.cbz")
        assertEquals(ReindexMatch.FUZZY, orphan.match)
        assertEquals(listOf(chapter), orphan.chapterIds)
    }
}
