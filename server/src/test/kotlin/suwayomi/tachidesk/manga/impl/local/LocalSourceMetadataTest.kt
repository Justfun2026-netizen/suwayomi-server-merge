package suwayomi.tachidesk.manga.impl.local

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.source.local.LocalSource
import eu.kanade.tachiyomi.source.local.image.LocalCoverManager
import eu.kanade.tachiyomi.source.local.io.LocalSourceFileSystem
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.runBlocking
import suwayomi.tachidesk.test.ApplicationTest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The local source reading a real library folder, end to end (details, chapters, covers). */
class LocalSourceMetadataTest : ApplicationTest() {
    private fun library(): File = Files.createTempDirectory("local-source-test").toFile().also { it.deleteOnExit() }

    private fun File.write(
        path: String,
        text: String = "x",
    ): File =
        File(this, path).also {
            it.parentFile.mkdirs()
            it.writeText(text)
        }

    private fun sourceOn(root: File): LocalSource {
        val fileSystem = LocalSourceFileSystem { listOf(root) }
        return LocalSource(fileSystem, LocalCoverManager(fileSystem))
    }

    private fun details(
        source: LocalSource,
        url: String,
    ): SManga =
        runBlocking {
            val manga = SManga.create().apply { this.url = url }
            manga.title = url
            source.getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga
        }

    private fun comicInfo(series: String) = """<?xml version="1.0"?><ComicInfo><Series>$series</Series></ComicInfo>"""

    @Test
    fun comicInfoOfAChapterFolderBecomesTheSeriesDetails() {
        val root = library()
        root.write("Series/Chapter 1/ComicInfo.xml", comicInfo("From Chapter"))
        root.write("Series/Chapter 1/001.jpg")

        assertEquals("From Chapter", details(sourceOn(root), "Series").title)
        assertTrue(File(root, "Series/ComicInfo.xml").isFile)
    }

    // The bug: an old ".noxml" marker ("looked, nothing found") hid a ComicInfo.xml that appeared later
    @Test
    fun staleNoXmlMarkerDoesNotHideAChapterFolderComicInfo() {
        val root = library()
        root.write("Series/.noxml", "")
        root.write("Series/Chapter 1/ComicInfo.xml", comicInfo("Found Later"))
        root.write("Series/Chapter 1/001.jpg")

        assertEquals("Found Later", details(sourceOn(root), "Series").title)
        assertFalse(File(root, "Series/.noxml").exists())
        assertTrue(File(root, "Series/ComicInfo.xml").isFile)
    }

    @Test
    fun noxmlIsCreatedOnlyWhenNothingWasFoundAndKeptOtherwise() {
        val root = library()
        root.write("Plain/Chapter 1/001.jpg")
        details(sourceOn(root), "Plain")
        assertTrue(File(root, "Plain/.noxml").exists())
        assertFalse(File(root, "Plain/ComicInfo.xml").exists())

        // asked again with the marker in place: still nothing, marker stays
        details(sourceOn(root), "Plain")
        assertTrue(File(root, "Plain/.noxml").exists())
    }

    @Test
    fun contentJsonOfAFlatFolderGivesDetailsAndOneChapter() {
        val root = library()
        root.write(
            "Sword/contentV2.json",
            """{"url":"manga/sword/3","title":"Sword Chapter 3","site":"A","uploadDate":1796224739000}""",
        )
        root.write("Sword/00001.webp")
        root.write("Sword/thumb.jpg")
        val source = sourceOn(root)

        assertEquals("Sword", details(source, "Sword").title)
        val chapters =
            runBlocking {
                val manga = SManga.create().apply { url = "Sword" }
                manga.title = "Sword"
                source.getMangaUpdate(manga, emptyList(), fetchDetails = false, fetchChapters = true).chapters
            }
        assertEquals(1, chapters.size)
    }

    private fun File.writeJpeg(path: String): File =
        File(this, path).also {
            it.parentFile.mkdirs()
            it.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0x10, 0x4A, 0x46, 0x49, 0x46, 0))
        }

    @Test
    fun thumbIsUsedAsCoverAndCoverWinsWhenBothExist() {
        val root = library()
        val covers = LocalCoverManager(LocalSourceFileSystem { listOf(root) })
        root.write("A/Chapter 1/001.jpg")
        assertEquals(null, covers.find("A"))

        root.writeJpeg("A/thumb.jpg")
        assertEquals("thumb.jpg", covers.find("A")?.name)

        root.writeJpeg("A/cover.jpg")
        assertEquals("cover.jpg", covers.find("A")?.name)
    }
}
