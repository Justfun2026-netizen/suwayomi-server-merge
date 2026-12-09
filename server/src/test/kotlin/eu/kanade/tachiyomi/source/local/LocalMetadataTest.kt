package eu.kanade.tachiyomi.source.local

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.source.local.io.LocalFolderConverter
import eu.kanade.tachiyomi.source.local.io.LocalLayout
import eu.kanade.tachiyomi.source.local.io.LocalLibraryRefresher
import eu.kanade.tachiyomi.source.local.metadata.ContentJsonConverter
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalMetadataTest {
    // Shape of a real contentV2.json, trimmed (page list shortened)
    private val swordJson =
        """
        {"url":"manga/sword-of-the-undying/1","title":"Sword of the Undying Chapter 1",
         "coverImageUrl":"https://cloud-7.r2d2storage.com/2026/06/Sword-of-the-Undying.jpg","qtyPages":21,
         "uploadDate":1796224739000,"status":"DOWNLOADED","site":"HIPERDEX","completed":false,
         "attributes":{
           "TAG":[{"name":"fantasy","type":"TAG","url":"https://hiperdex.com/search?genre=Fantasy"},
                  {"name":"reincarnation","type":"TAG","url":"https://hiperdex.com/search?genre=Reincarnation"}],
           "CATEGORY":[{"name":"manhwa","type":"CATEGORY","url":"https://hiperdex.com/search?type=manhwa"}],
           "ARTIST":[{"name":"lee gwang-su","type":"ARTIST","url":"https://hiperdex.com/search?artist=Lee Gwang-Su"}]},
         "imageFiles":[{"order":0,"name":"thumb","isCover":true},{"order":1,"name":"00001","isCover":false}],
         "chapters":[],"unknownFutureField":{"a":1}}
        """.trimIndent()

    private fun tempDir(): File = Files.createTempDirectory("local-test").toFile().also { it.deleteOnExit() }

    private fun File.touch(path: String): File =
        File(this, path).also {
            it.parentFile.mkdirs()
            it.writeText("x")
        }

    @Test
    fun contentJsonIsConvertedToComicInfoFields() {
        val content = assertNotNull(ContentJsonConverter.parse(swordJson))
        assertEquals("Sword of the Undying Chapter 1", content.title)
        assertEquals("Sword of the Undying", content.series)
        assertEquals("Chapter 1", content.chapterLabel)
        assertEquals("1", content.chapterNumber)
        assertEquals(listOf("Lee Gwang-Su"), content.artists)
        assertEquals(listOf("Manhwa", "Fantasy", "Reincarnation"), content.genres)
        assertEquals("https://hiperdex.com/manga/sword-of-the-undying/1", content.web)

        val xml = ContentJsonConverter.toComicInfoXml(content)
        assertTrue("<Series>Sword of the Undying</Series>" in xml)
        assertTrue("<Number>1</Number>" in xml)
        assertTrue("<Writer>Lee Gwang-Su</Writer>" in xml)
        assertTrue("<Genre>Manhwa, Fantasy, Reincarnation</Genre>" in xml)
        assertTrue("<Day>2</Day>" in xml && "<Month>12</Month>" in xml && "<Year>2026</Year>" in xml)
        // the download state and reading flag are not a publication status
        assertFalse("PublishingStatus" in xml)
    }

    @Test
    fun specialCharactersAreEscaped() {
        val content =
            assertNotNull(
                ContentJsonConverter.parse("""{"title":"Tom & Jerry <3 \"Best\"","url":"x/1","site":"A"}"""),
            )
        val xml = ContentJsonConverter.toComicInfoXml(content)
        assertTrue("<Title>Tom &amp; Jerry &lt;3 &quot;Best&quot;</Title>" in xml)
    }

    @Test
    fun titleWithoutChapterMarkerIsKeptAsSeries() {
        val content = assertNotNull(ContentJsonConverter.parse("""{"title":"One Piece","url":"manga/one-piece","site":"A"}"""))
        assertEquals("One Piece", content.series)
        assertNull(content.chapterLabel)
        assertNull(content.chapterNumber)
        val decimal = assertNotNull(ContentJsonConverter.parse("""{"title":"Foo Chapter 12.5","url":"m/foo/12.5","site":"A"}"""))
        assertEquals("Foo", decimal.series)
        assertEquals("12.5", decimal.chapterNumber)
    }

    @Test
    fun unrelatedJsonIsNotMistakenForContentJson() {
        // the legacy details.json of the local source
        assertNull(ContentJsonConverter.parse("""{"title":"Some Manga","author":"A","genre":["x"]}"""))
        assertNull(ContentJsonConverter.parse("not json at all"))
        assertNull(ContentJsonConverter.parse("[1,2,3]"))
    }

    @Test
    fun aFolderWithPagesIsOneChapterAndTheCoverIsNoPage() {
        val root = tempDir()
        root.touch("lee gwang-su - Sword of the Undying/00001.webp")
        root.touch("lee gwang-su - Sword of the Undying/00002.webp")
        root.touch("lee gwang-su - Sword of the Undying/00010.webp")
        root.touch("lee gwang-su - Sword of the Undying/thumb.jpg")
        root.touch("lee gwang-su - Sword of the Undying/contentV2.json")
        val dir = File(root, "lee gwang-su - Sword of the Undying")

        assertTrue(LocalLayout.isFlatManga(dir))
        assertEquals(listOf("00001.webp", "00002.webp", "00010.webp"), LocalLayout.flatImages(dir).map { it.name })
    }

    @Test
    fun aSeriesWithChapterFoldersIsNotFlat() {
        val root = tempDir()
        root.touch("Series/Chapter 1/001.webp")
        root.touch("Series/Chapter 2/001.webp")
        assertFalse(LocalLayout.isFlatManga(File(root, "Series")))
        assertEquals(listOf("Series"), LocalLayout.mangaDirectories(root).map { it.name })
    }

    @Test
    fun wrapperFoldersAreLookedThrough() {
        val root = tempDir()
        // the shape of the "originals" sample: wrapper / series / chapter / pages + ComicInfo.xml
        root.touch("mangas(originsl)/A Modern Man/Chapter 1/001.webp")
        root.touch("mangas(originsl)/A Modern Man/Chapter 1/ComicInfo.xml")
        // the server copies a ComicInfo.xml (and may add a cover) to the series folder: still a series
        root.touch("mangas(originsl)/A Modern Man/ComicInfo.xml")
        root.touch("mangas(originsl)/A Modern Man/cover.jpg")
        root.touch("mangas(originsl)/Another/Chapter 1/001.webp")
        // a plain series next to it stays as it is
        root.touch("Plain/Chapter 1/001.webp")

        val found = LocalLayout.mangaDirectories(root).map { it.relativeTo(root).invariantSeparatorsPath }.sorted()
        assertEquals(listOf("Plain", "mangas(originsl)/A Modern Man", "mangas(originsl)/Another"), found)
    }

    @Test
    fun aWrapperOfDownloaderFoldersIsLookedThrough() {
        val root = tempDir()
        // the shape of the "need to change" sample
        root.touch("need_to_change/redice studio - Return/00001.jpg")
        root.touch("need_to_change/redice studio - Return/contentV2.json")
        root.touch("need_to_change/lee gwang-su - Sword/00001.webp")
        root.touch("need_to_change/lee gwang-su - Sword/contentV2.json")

        val found = LocalLayout.mangaDirectories(root).map { it.name }.sorted()
        assertEquals(listOf("lee gwang-su - Sword", "redice studio - Return"), found)
    }

    @Test
    fun folderWithChaptersAndLooseFilesIsNeverAWrapper() {
        val root = tempDir()
        root.touch("Series/cover.jpg")
        root.touch("Series/Chapter 1/001.webp")
        root.touch("Series/Chapter 2/001.webp")
        root.touch("Other/vol1.cbz")
        assertEquals(listOf("Other", "Series"), LocalLayout.mangaDirectories(root).map { it.name }.sorted())
        // hidden folders are skipped
        root.touch(".hidden/Chapter 1/001.webp")
        assertEquals(2, LocalLayout.mangaDirectories(root).size)
    }

    private fun namesIn(dir: File): List<String> {
        val files = dir.listFiles().orEmpty()
        return files.map { it.name }.sorted()
    }

    private fun treeOf(dir: File): List<String> {
        val paths = dir.walkTopDown().map { it.relativeTo(dir).path }
        return paths.sorted().toList()
    }

    private fun downloaderFolder(
        root: File,
        name: String = "lee gwang-su - Sword",
        pages: Int = 3,
    ): File {
        File(root, name).mkdirs()
        (1..pages).forEach { root.touch("$name/%05d.webp".format(it)) }
        root.touch("$name/thumb.jpg")
        File(root, "$name/contentV2.json").writeText(swordJson)
        return File(root, name)
    }

    @Test
    fun aDownloaderFolderBecomesChapterFolderWithComicInfo() {
        val root = tempDir()
        val dir = downloaderFolder(root)

        val chapter = assertNotNull(LocalFolderConverter.convert(dir, listOf(root)))
        assertEquals("Chapter 1", chapter.name)
        assertEquals(listOf("00001.webp", "00002.webp", "00003.webp"), LocalLayout.flatImages(chapter).map { it.name })
        assertTrue(File(chapter, "ComicInfo.xml").readText().contains("<Series>Sword of the Undying</Series>"))
        // original kept, hidden
        assertTrue(File(chapter, ".contentV2.json").isFile)
        assertFalse(File(dir, "contentV2.json").exists())
        // cover is the series cover now, nothing loose is left
        assertTrue(File(dir, "cover.jpg").isFile)
        assertFalse(File(dir, "thumb.jpg").exists())
        assertEquals(0, namesIn(dir).count { it.endsWith(".webp") })
        assertEquals(listOf("Chapter 1", "cover.jpg"), namesIn(dir))
        // the result is a normal series: not flat, not split into chapter "manga"
        assertFalse(LocalLayout.isFlatManga(dir))
        assertEquals(listOf(dir.name), LocalLayout.mangaDirectories(root).map { it.name })
    }

    @Test
    fun convertingTwiceChangesNothingTheSecondTime() {
        val root = tempDir()
        val dir = downloaderFolder(root)
        assertNotNull(LocalFolderConverter.convert(dir, listOf(root)))
        val before = treeOf(dir)
        assertNull(LocalFolderConverter.convert(dir, listOf(root)))
        assertEquals(before, treeOf(dir))
    }

    @Test
    fun convertedFoldersInAWrapperStayAWrapper() {
        val root = tempDir()
        val a = downloaderFolder(File(root, "need_to_change").also { it.mkdirs() }, "lee gwang-su - Sword")
        val b = downloaderFolder(File(root, "need_to_change"), "redice studio - Return")
        LocalFolderConverter.convert(a, listOf(root))
        LocalFolderConverter.convert(b, listOf(root))
        // also with the ComicInfo.xml the server copies to the series folder
        File(a, "ComicInfo.xml").writeText("x")
        val found = LocalLayout.mangaDirectories(root).map { it.name }.sorted()
        assertEquals(listOf("lee gwang-su - Sword", "redice studio - Return"), found)
    }

    @Test
    fun optOutFileKeepsTheFolderAsItIs() {
        val root = tempDir()
        val dir = downloaderFolder(root)
        File(dir, ".noconvert").writeText("")
        assertNull(LocalFolderConverter.convert(dir, listOf(root)))
        assertTrue(File(dir, "contentV2.json").isFile && File(dir, "00001.webp").isFile)

        val other = downloaderFolder(root, "other - Series")
        File(root, ".noconvert").writeText("") // switches the whole library off
        assertNull(LocalFolderConverter.convert(other, listOf(root)))
        assertTrue(File(other, "00001.webp").isFile)
    }

    @Test
    fun foldersThatAreNotDownloaderFoldersAreNeverTouched() {
        val root = tempDir()
        // flat pages but no json
        root.touch("Plain/001.webp")
        assertNull(LocalFolderConverter.convert(File(root, "Plain"), listOf(root)))
        assertTrue(File(root, "Plain/001.webp").isFile)
        // a json that is not a downloader file
        root.touch("Legacy/001.webp")
        File(root, "Legacy/contentV2.json").writeText("""{"title":"x","author":"y"}""")
        assertNull(LocalFolderConverter.convert(File(root, "Legacy"), listOf(root)))
        assertTrue(File(root, "Legacy/001.webp").isFile)
        // a series with chapter folders
        root.touch("Series/Chapter 1/001.webp")
        File(root, "Series/contentV2.json").writeText(swordJson)
        assertNull(LocalFolderConverter.convert(File(root, "Series"), listOf(root)))
    }

    @Test
    fun anExistingChapterFolderIsNeverOverwritten() {
        val root = tempDir()
        val dir = downloaderFolder(root)
        // not flat any more, so it is not converted at all
        root.touch("lee gwang-su - Sword/Chapter 1/keep.webp")
        assertNull(LocalFolderConverter.convert(dir, listOf(root)))
        assertTrue(File(dir, "Chapter 1/keep.webp").isFile)
        assertTrue(File(dir, "00001.webp").isFile)
    }

    @Test
    fun aCrashedConversionIsRecoveredOnTheNextRun() {
        val root = tempDir()
        val dir = downloaderFolder(root, pages = 4)
        // simulate: two pages and the json already moved to the staging folder, then the process died
        val staging = File(dir, ".converting-Chapter 1").also { it.mkdir() }
        File(dir, "00001.webp").renameTo(File(staging, "00001.webp"))
        File(dir, "00002.webp").renameTo(File(staging, "00002.webp"))
        File(dir, "contentV2.json").renameTo(File(staging, ".contentV2.json"))
        File(staging, "ComicInfo.xml").writeText("half")

        val chapter = assertNotNull(LocalFolderConverter.convert(dir, listOf(root)))
        assertEquals(listOf("00001.webp", "00002.webp", "00003.webp", "00004.webp"), LocalLayout.flatImages(chapter).map { it.name })
        assertTrue(File(chapter, "ComicInfo.xml").readText().contains("<Series>"))
        assertFalse(staging.exists())
    }

    @Test
    fun chapterFolderNamesAreSafeAndHaveAFallback() {
        fun name(json: String) = LocalFolderConverter.chapterFolderName(assertNotNull(ContentJsonConverter.parse(json)))
        assertEquals("Chapter 1", name("""{"title":"Foo","url":"m/foo","site":"A"}"""))
        assertEquals("Chapter 12.5", name("""{"title":"Foo Chapter 12.5","url":"m/foo/12.5","site":"A"}"""))
        assertEquals("Chapter 7", name("""{"title":"Foo Chapter 7","url":"m/foo/7","site":"A"}"""))
    }

    private fun jsonWithArtist(artist: String) = swordJson.replace("lee gwang-su", artist)

    @Test
    fun refreshRebuildsTheGeneratedComicInfoFromTheLatestJson() {
        val root = tempDir()
        root.touch("lee - Sword/Chapter 1/00001.webp")
        File(root, "lee - Sword/contentV2.json").writeText(swordJson)
        val dir = File(root, "lee - Sword")

        // first refresh writes it, an unchanged second one touches nothing
        assertEquals(1, LocalLibraryRefresher.refresh(listOf(dir), listOf(root)).rebuilt)
        val first = File(dir, "ComicInfo.xml").readText()
        assertTrue("Lee Gwang-Su" in first && ContentJsonConverter.isGenerated(first))
        assertEquals(0, LocalLibraryRefresher.refresh(listOf(dir), listOf(root)).rebuilt)

        // the json changes: the ComicInfo.xml follows
        File(dir, "contentV2.json").writeText(jsonWithArtist("someone else"))
        assertEquals(1, LocalLibraryRefresher.refresh(listOf(dir), listOf(root)).rebuilt)
        assertTrue("Someone Else" in File(dir, "ComicInfo.xml").readText())
    }

    @Test
    fun refreshKeepsAHandWrittenComicInfo() {
        val root = tempDir()
        root.touch("lee - Sword/Chapter 1/00001.webp")
        val dir = File(root, "lee - Sword")
        File(dir, "contentV2.json").writeText(swordJson)
        File(dir, "ComicInfo.xml").writeText("<?xml version=\"1.0\"?>\n<ComicInfo><Series>Mine</Series></ComicInfo>")

        val result = LocalLibraryRefresher.refresh(listOf(dir), listOf(root))
        assertEquals(0, result.rebuilt)
        assertEquals(1, result.keptHandWritten)
        assertTrue("Mine" in File(dir, "ComicInfo.xml").readText())
    }

    @Test
    fun refreshReplacesAComicInfoWrittenByTheFirstVersion() {
        val root = tempDir()
        root.touch("lee - Sword/Chapter 1/00001.webp")
        val dir = File(root, "lee - Sword")
        File(dir, "contentV2.json").writeText(swordJson)
        // what the first version wrote: no marker line
        val old = ContentJsonConverter.toComicInfoXml(assertNotNull(ContentJsonConverter.parse(jsonWithArtist("old name"))))
        File(dir, "ComicInfo.xml").writeText(old.lines().filterNot { "Generated by Suwayomi" in it }.joinToString("\n"))

        assertEquals(1, LocalLibraryRefresher.refresh(listOf(dir), listOf(root)).rebuilt)
        assertTrue("Lee Gwang-Su" in File(dir, "ComicInfo.xml").readText())
    }

    @Test
    fun refreshConvertsDownloaderFoldersAndFollowsTheHiddenJson() {
        val root = tempDir()
        val dir = downloaderFolder(root)
        val result = LocalLibraryRefresher.refresh(listOf(dir), listOf(root))
        assertEquals(1, result.converted)
        assertTrue(File(dir, "Chapter 1/00001.webp").isFile && File(dir, "ComicInfo.xml").isFile)

        // the original json of the converted chapter is edited: series and chapter ComicInfo follow
        File(dir, "Chapter 1/.contentV2.json").writeText(jsonWithArtist("new artist"))
        val again = LocalLibraryRefresher.refresh(listOf(dir), listOf(root))
        assertEquals(0, again.converted)
        assertEquals(2, again.rebuilt)
        assertTrue("New Artist" in File(dir, "ComicInfo.xml").readText())
        assertTrue("New Artist" in File(dir, "Chapter 1/ComicInfo.xml").readText())
    }

    @Test
    fun refreshSkipsOptedOutFoldersAndFoldersWithoutJson() {
        val root = tempDir()
        val dir = downloaderFolder(root)
        File(dir, ".noconvert").writeText("")
        assertEquals(0, LocalLibraryRefresher.refresh(listOf(dir), listOf(root)).folders)
        assertTrue(File(dir, "00001.webp").isFile && !File(dir, "ComicInfo.xml").exists())

        root.touch("Plain/Chapter 1/001.webp")
        val plain = LocalLibraryRefresher.refresh(listOf(File(root, "Plain")), listOf(root))
        assertEquals(1, plain.folders)
        assertEquals(0, plain.rebuilt)
        assertFalse(File(root, "Plain/ComicInfo.xml").exists())
    }

    @Test
    fun refreshRemovesAStaleNoXmlMarker() {
        val root = tempDir()
        root.touch("lee - Sword/Chapter 1/00001.webp")
        val dir = File(root, "lee - Sword")
        File(dir, ".noxml").writeText("")
        LocalLibraryRefresher.refresh(listOf(dir), listOf(root))
        assertFalse(File(dir, ".noxml").exists())
    }
}
