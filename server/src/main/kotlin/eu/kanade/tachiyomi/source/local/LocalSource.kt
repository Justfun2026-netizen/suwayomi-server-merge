@file:Suppress("ktlint:standard:property-naming")

package eu.kanade.tachiyomi.source.local

import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.local.filter.OrderBy
import eu.kanade.tachiyomi.source.local.image.LocalCoverManager
import eu.kanade.tachiyomi.source.local.io.Archive
import eu.kanade.tachiyomi.source.local.io.Format
import eu.kanade.tachiyomi.source.local.io.LocalFolderConverter
import eu.kanade.tachiyomi.source.local.io.LocalLayout
import eu.kanade.tachiyomi.source.local.io.LocalLibraryRefresher
import eu.kanade.tachiyomi.source.local.io.LocalSourceFileSystem
import eu.kanade.tachiyomi.source.local.loader.EpubPageLoader
import eu.kanade.tachiyomi.source.local.loader.RarPageLoader
import eu.kanade.tachiyomi.source.local.loader.ZipPageLoader
import eu.kanade.tachiyomi.source.local.metadata.COMIC_INFO_FILE
import eu.kanade.tachiyomi.source.local.metadata.ComicInfo
import eu.kanade.tachiyomi.source.local.metadata.ContentJsonConverter
import eu.kanade.tachiyomi.source.local.metadata.MangaDetails
import eu.kanade.tachiyomi.source.local.metadata.copyFromComicInfo
import eu.kanade.tachiyomi.source.local.metadata.fillChapterMetadata
import eu.kanade.tachiyomi.source.local.metadata.fillMangaMetadata
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.util.chapter.ChapterRecognition
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import eu.kanade.tachiyomi.util.storage.EpubFile
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import nl.adaptivity.xmlutil.ExperimentalXmlUtilApi
import nl.adaptivity.xmlutil.core.KtXmlReader
import nl.adaptivity.xmlutil.serialization.XML
import org.apache.commons.compress.archivers.zip.ZipFile
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.manga.impl.util.source.GetSource.registerSource
import suwayomi.tachidesk.manga.impl.util.storage.ImageUtil
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.manga.model.table.SourceTable
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import kotlin.time.Duration.Companion.days
import com.github.junrar.Archive as JunrarArchive

class LocalSource(
    private val fileSystem: LocalSourceFileSystem,
    private val coverManager: LocalCoverManager,
) : CatalogueSource,
    UnmeteredSource {
    private val json: Json by injectLazy()
    private val xml: XML by injectLazy()

    private val POPULAR_FILTERS = FilterList(OrderBy.Popular())
    private val LATEST_FILTERS = FilterList(OrderBy.Latest())

    override val name: String = NAME

    override val id: Long = ID

    override val lang: String = LANG

    override fun toString() = name

    override val supportsLatest: Boolean = true

    // Browse related
    override suspend fun getPopularManga(page: Int) = getSearchManga(page, "", POPULAR_FILTERS)

    override suspend fun getLatestUpdates(page: Int) = getSearchManga(page, "", LATEST_FILTERS)

    override suspend fun getSearchManga(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage {
        val lastModifiedLimit by lazy { if (filters === LATEST_FILTERS) System.currentTimeMillis() - LATEST_THRESHOLD else 0L }
        var mangaDirs =
            fileSystem
                .getMangaDirectories()
                // Filter out folders that are hidden
                .filter { !it.dir.name.startsWith('.') }
                .distinctBy { it.url }
                .filter {
                    // Filter by query or last modified
                    if (lastModifiedLimit == 0L) {
                        it.dir.name.contains(query, ignoreCase = true)
                    } else {
                        it.dir.lastModified() >= lastModifiedLimit
                    }
                }

        filters.forEach { filter ->
            when (filter) {
                is OrderBy.Popular -> {
                    mangaDirs =
                        if (filter.state!!.ascending) {
                            mangaDirs.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.dir.name })
                        } else {
                            mangaDirs.sortedWith(compareByDescending(String.CASE_INSENSITIVE_ORDER) { it.dir.name })
                        }
                }

                is OrderBy.Latest -> {
                    mangaDirs =
                        if (filter.state!!.ascending) {
                            mangaDirs.sortedBy { it.dir.lastModified() }
                        } else {
                            mangaDirs.sortedByDescending { it.dir.lastModified() }
                        }
                }

                else -> {
                    // Do nothing
                }
            }
        }

        // Transform mangaDirs to list of SManga
        val mangas =
            mangaDirs.map { mangaDir ->
                SManga.create().apply {
                    title = mangaDir.dir.name
                    url = mangaDir.url

                    // Try to find the cover
                    coverManager
                        .find(mangaDir.url)
                        ?.takeIf(File::exists)
                        ?.let { thumbnail_url = it.absolutePath }
                }
            }

        // Fetch chapters of all the manga
        mangas.forEach { manga ->
            runBlocking {
                val chapters = getChapterList(manga)
                if (chapters.isNotEmpty()) {
                    val chapter = chapters.last()
                    val format = getFormat(chapter)

                    if (format is Format.Epub) {
                        EpubFile(format.file).use { epub ->
                            epub.fillMangaMetadata(manga)
                        }
                    }

                    // Copy the cover from the first chapter found if not available
                    if (manga.thumbnail_url == null) {
                        updateCover(chapter, manga)
                    }
                }
            }
        }

        return MangasPage(mangas.toList(), false)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate =
        supervisorScope {
            val asyncManga = if (fetchDetails) async { getMangaDetails(manga) } else null
            val asyncChapters = if (fetchChapters) async { getChapterList(manga) } else null
            SMangaUpdate(asyncManga?.await() ?: manga, asyncChapters?.await() ?: chapters)
        }

    // Manga details related
    private suspend fun getMangaDetails(manga: SManga): SManga =
        withContext(Dispatchers.IO) {
            convertDownloaderFolder(manga.url)

            coverManager.find(manga.url)?.let {
                manga.thumbnail_url = it.absolutePath
            }

            // Augment manga details based on metadata files
            try {
                val mangaDirFiles = fileSystem.getFilesInMangaDirectory(manga.url).toList()

                val comicInfoFile =
                    mangaDirFiles
                        .firstOrNull { it.name == COMIC_INFO_FILE }
                val noXmlFile =
                    mangaDirFiles
                        .firstOrNull { it.name == ".noxml" }
                val contentJson =
                    mangaDirFiles
                        .firstOrNull { it.name == ContentJsonConverter.FILE_NAME }
                        ?.let { ContentJsonConverter.readFrom(it.parentFile) }
                val legacyJsonDetailsFile =
                    mangaDirFiles
                        .firstOrNull { it.extension == "json" && it.name != ContentJsonConverter.FILE_NAME }

                when {
                    // Top level ComicInfo.xml
                    comicInfoFile != null -> {
                        noXmlFile?.delete()
                        setMangaDetailsFromComicInfoFile(comicInfoFile.inputStream(), manga)
                    }

                    // TODO: automatically convert these to ComicInfo.xml
                    legacyJsonDetailsFile != null -> {
                        json.decodeFromStream<MangaDetails>(legacyJsonDetailsFile.inputStream()).run {
                            title?.let { manga.title = it }
                            author?.let { manga.author = it }
                            artist?.let { manga.artist = it }
                            description?.let { manga.description = it }
                            genre?.let { manga.genre = it.joinToString() }
                            status?.let { manga.status = it }
                        }
                    }

                    // contentV2.json of a downloader: convert it to a real ComicInfo.xml (once) and read that
                    contentJson != null -> {
                        val comicInfoXml = ContentJsonConverter.toComicInfoXml(contentJson)
                        try {
                            File(mangaDirFiles.first { it.name == ContentJsonConverter.FILE_NAME }.parentFile, COMIC_INFO_FILE)
                                .writeText(comicInfoXml, StandardCharsets.UTF_8)
                        } catch (e: Exception) {
                            // e.g. read-only library: the details are still read from the converted text
                            logger.warn(e) { "Could not write $COMIC_INFO_FILE for ${manga.url}" }
                        }
                        setMangaDetailsFromComicInfoFile(comicInfoXml.byteInputStream(StandardCharsets.UTF_8), manga)
                    }

                    // Copy ComicInfo.xml from a chapter archive or chapter folder to the top level if found.
                    // A ".noxml" marker only says "nothing was found last time": it must not hide a file that
                    // appeared since, so the search runs every time and the marker follows its result.
                    else -> {
                        val chapterArchives =
                            mangaDirFiles
                                .filter(Archive::isSupported)
                                .toList()

                        val mangaDir = fileSystem.getMangaDirectory(manga.url)
                        val folderPath = mangaDir?.absolutePath

                        val copiedFile =
                            copyComicInfoFileFromArchive(chapterArchives, folderPath)
                                ?: copyComicInfoFileFromDirectory(mangaDirFiles.filter { it.isDirectory }, folderPath)
                        if (copiedFile != null) {
                            noXmlFile?.delete()
                            setMangaDetailsFromComicInfoFile(copiedFile.inputStream(), manga)
                        } else if (noXmlFile == null) {
                            File("$folderPath/.noxml").createNewFile()
                        }
                    }
                }
            } catch (e: Throwable) {
                logger.error(e) { "Error setting manga details from local metadata for ${manga.title}" }
            }

            return@withContext manga
        }

    private fun copyComicInfoFileFromArchive(
        chapterArchives: List<File>,
        folderPath: String?,
    ): File? {
        for (chapter in chapterArchives) {
            when (Format.valueOf(chapter)) {
                is Format.Zip -> {
                    ZipFile.builder().setFile(chapter).get().use { zip: ZipFile ->
                        zip.getEntry(COMIC_INFO_FILE)?.let { comicInfoFile ->
                            zip.getInputStream(comicInfoFile).buffered().use { stream ->
                                return copyComicInfoFile(stream, folderPath)
                            }
                        }
                    }
                }

                is Format.Rar -> {
                    JunrarArchive(chapter).use { rar ->
                        rar.fileHeaders.firstOrNull { it.fileName == COMIC_INFO_FILE }?.let { comicInfoFile ->
                            rar.getInputStream(comicInfoFile).buffered().use { stream ->
                                return copyComicInfoFile(stream, folderPath)
                            }
                        }
                    }
                }

                else -> {}
            }
        }
        return null
    }

    /** The ComicInfo.xml of the first chapter folder that has one becomes the series' ComicInfo.xml. */
    private fun copyComicInfoFileFromDirectory(
        chapterDirs: List<File>,
        folderPath: String?,
    ): File? =
        chapterDirs
            .filter { !it.name.startsWith('.') }
            .sortedWith { a, b -> a.name.compareToCaseInsensitiveNaturalOrder(b.name) }
            .firstNotNullOfOrNull { dir -> File(dir, COMIC_INFO_FILE).takeIf { it.isFile } }
            ?.let { found -> copyComicInfoFile(found.inputStream().buffered(), folderPath) }

    private fun copyComicInfoFile(
        comicInfoFileStream: InputStream,
        folderPath: String?,
    ): File =
        File("$folderPath/$COMIC_INFO_FILE").apply {
            outputStream().use { outputStream ->
                comicInfoFileStream.use { it.copyTo(outputStream) }
            }
        }

    @OptIn(ExperimentalXmlUtilApi::class)
    private fun setMangaDetailsFromComicInfoFile(
        stream: InputStream,
        manga: SManga,
    ) {
        val comicInfo =
            KtXmlReader(stream, StandardCharsets.UTF_8.name()).use {
                xml.decodeFromReader<ComicInfo>(it)
            }

        manga.copyFromComicInfo(comicInfo)
    }

    // Chapters
    private suspend fun getChapterList(manga: SManga): List<SChapter> {
        convertDownloaderFolder(manga.url)
        val chapters = getChapters(manga)
        if (chapters.isNotEmpty()) return chapters

        // A folder that holds the pages itself is one chapter
        val mangaDir = fileSystem.getMangaDirectory(manga.url) ?: return chapters
        if (!LocalLayout.isFlatManga(mangaDir)) return chapters
        val content = ContentJsonConverter.readFrom(mangaDir)
        return listOf(
            SChapter.create().apply {
                url = manga.url
                name = content?.chapterLabel ?: content?.chapterNumber?.let { "Chapter $it" } ?: "Chapter 1"
                date_upload = content?.uploadDateMs ?: mangaDir.lastModified()
                chapter_number = content?.chapterNumber?.toFloatOrNull() ?: 1f
            },
        )
    }

    /**
     * Refresh of the whole library on disk: converts downloader folders and rebuilds the generated
     * ComicInfo.xml files from the latest contentV2.json (see [LocalLibraryRefresher]).
     */
    suspend fun refreshLibraryFolders(): LocalLibraryRefresher.Result =
        withContext(Dispatchers.IO) {
            LocalLibraryRefresher.refresh(
                fileSystem.getMangaDirectories().map { it.dir }.toList(),
                fileSystem.getBaseDirectories().toList(),
            )
        }

    /**
     * A downloader folder (pages + contentV2.json) is turned into `Chapter N/` + ComicInfo.xml once.
     * Does nothing for every other folder, and for folders opted out with a `.noconvert` file.
     */
    private fun convertDownloaderFolder(mangaUrl: String) {
        val dir = fileSystem.getMangaDirectory(mangaUrl) ?: return
        LocalFolderConverter.convert(dir, fileSystem.getBaseDirectories().toList())?.let {
            logger.info { "Converted downloader folder '$mangaUrl' to '${it.name}/' with ComicInfo.xml" }
        }
    }

    private fun getChapters(manga: SManga): List<SChapter> =
        fileSystem
            .getFilesInMangaDirectory(manga.url)
            // Only keep supported formats
            .filterNot { it.name.orEmpty().startsWith('.') }
            .filter { it.isDirectory || Archive.isSupported(it) }
            .map { chapterFile ->
                SChapter.create().apply {
                    url = "${manga.url}/${chapterFile.name}"
                    name =
                        if (chapterFile.isDirectory) {
                            chapterFile.name
                        } else {
                            chapterFile.nameWithoutExtension
                        }
                    date_upload = chapterFile.lastModified()
                    chapter_number =
                        ChapterRecognition
                            .parseChapterNumber(manga.title, this.name, this.chapter_number.toDouble())
                            .toFloat()

                    val format = Format.valueOf(chapterFile)
                    if (format is Format.Epub) {
                        EpubFile(format.file).use { epub ->
                            epub.fillChapterMetadata(this)
                        }
                    }
                }
            }.sortedWith { c1, c2 ->
                val c = c2.chapter_number.compareTo(c1.chapter_number)
                if (c == 0) c2.name.compareToCaseInsensitiveNaturalOrder(c1.name) else c
            }.toList()

    // Filters
    override fun getFilterList() = FilterList(OrderBy.Popular())

    // TODO Fix Memory Leak
    override suspend fun getPageList(chapter: SChapter): List<Page> =
        when (val format = getFormat(chapter)) {
            is Format.Directory -> {
                // when the manga folder itself is the chapter, its cover file is not a page
                val ownCover = fileSystem.isMangaLevelDirectory(format.file)
                format.file
                    .listFiles()
                    .orEmpty()
                    .filter { !it.isDirectory && ImageUtil.isImage(it.name, it::inputStream) }
                    .filter { !ownCover || !LocalLayout.isCover(it) }
                    .sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
                    .mapIndexed { index, page ->
                        Page(
                            index,
                            imageUrl = applicationDirs.localMangaRoot + "/" + chapter.url + "/" + page.name,
                        )
                    }
            }

            is Format.Zip -> {
                val loader = ZipPageLoader(format.file)
                val pages = loader.getPages()
                pageCache[chapter.url] = pages.map { it.stream!! }

                pages
            }

            is Format.Rar -> {
                val loader = RarPageLoader(format.file)
                val pages = loader.getPages()
                pageCache[chapter.url] = pages.map { it.stream!! }

                pages
            }

            is Format.Epub -> {
                val loader = EpubPageLoader(format.file)
                val pages = loader.getPages()
                pageCache[chapter.url] = pages.map { it.stream!! }

                pages
            }
        }

    fun getFormat(chapter: SChapter): Format {
        try {
            return fileSystem
                .getBaseDirectories()
                .map { dir -> File(dir, chapter.url) }
                .find { it.exists() }
                ?.let(Format.Companion::valueOf)
                ?: throw Exception("Chapter not found")
        } catch (e: Format.UnknownFormatException) {
            throw Exception("Invalid chapter format")
        } catch (e: Exception) {
            throw e
        }
    }

    private fun updateCover(
        chapter: SChapter,
        manga: SManga,
    ): File? =
        try {
            when (val format = getFormat(chapter)) {
                is Format.Directory -> {
                    val entry =
                        format.file
                            .listFiles()
                            ?.sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
                            ?.find { !it.isDirectory && ImageUtil.isImage(it.name) { FileInputStream(it) } }

                    entry?.let { coverManager.update(manga, it.inputStream()) }
                }

                is Format.Zip -> {
                    ZipFile.builder().setFile(format.file).get().use { zip ->
                        val entry =
                            zip.entries
                                .toList()
                                .sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
                                .find { !it.isDirectory && ImageUtil.isImage(it.name) { zip.getInputStream(it) } }

                        entry?.let { coverManager.update(manga, zip.getInputStream(it)) }
                    }
                }

                is Format.Rar -> {
                    JunrarArchive(format.file).use { archive ->
                        val entry =
                            archive.fileHeaders
                                .sortedWith { f1, f2 -> f1.fileName.compareToCaseInsensitiveNaturalOrder(f2.fileName) }
                                .find { !it.isDirectory && ImageUtil.isImage(it.fileName) { archive.getInputStream(it) } }

                        entry?.let { coverManager.update(manga, archive.getInputStream(it)) }
                    }
                }

                is Format.Epub -> {
                    EpubFile(format.file).use { epub ->
                        val entry =
                            epub
                                .getImagesFromPages()
                                .firstOrNull()
                                ?.let { epub.getEntry(it) }

                        entry?.let { coverManager.update(manga, epub.getInputStream(it)) }
                    }
                }
            }
        } catch (e: Throwable) {
            logger.error(e) { "Error updating cover for ${manga.title}" }
            null
        }

    companion object {
        const val ID = 0L
        const val LANG = "localsourcelang"
        const val NAME = "Local source"

        const val EXTENSION_NAME = "Local Source fake extension"

        private val LATEST_THRESHOLD = 7.days.inWholeMilliseconds

        private val logger = KotlinLogging.logger {}

        private val applicationDirs: ApplicationDirs by injectLazy()

        val pageCache: MutableMap<String, List<() -> InputStream>> = mutableMapOf()

        fun register() {
            transaction {
                val sourceRecord = SourceTable.selectAll().where { SourceTable.id eq ID }.firstOrNull()

                if (sourceRecord == null) {
                    // must do this to avoid database integrity errors
                    val extensionId =
                        ExtensionTable.insertAndGetId {
                            it[apkName] = "localSource"
                            it[name] = EXTENSION_NAME
                            it[pkgName] = LocalSource::class.java.`package`.name
                            it[versionName] = "1.2"
                            it[versionCode] = 0
                            it[lang] = LANG
                            it[extensionLib] = "1.2"
                            it[contentWarning] = 0
                            it[isInstalled] = true
                        }

                    SourceTable.insert {
                        it[id] = ID
                        it[name] = NAME
                        it[lang] = LANG
                        it[extension] = extensionId
                    }
                }
            }

            val fs = LocalSourceFileSystem(applicationDirs)
            registerSource(ID to LocalSource(fs, LocalCoverManager(fs)))
        }
    }
}
