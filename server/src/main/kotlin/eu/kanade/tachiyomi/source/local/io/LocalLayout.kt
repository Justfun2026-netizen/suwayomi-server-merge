/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package eu.kanade.tachiyomi.source.local.io

import eu.kanade.tachiyomi.source.local.metadata.ContentJsonConverter
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import java.io.File

/**
 * Decides what the folders of the local library mean. Pure file-system logic, so it can be tested
 * with temporary folders.
 *
 * Supported shapes:
 *  - `Series/Chapter 1/001.jpg ...` and `Series/chapter.cbz`: the classic local layout.
 *  - `Series/001.jpg ... [thumb.jpg] [contentV2.json | ComicInfo.xml]`: a folder that holds the
 *    pages itself is a single chapter.
 *  - `Wrapper/Series/...`: a folder that only groups other manga is looked through (up to
 *    [MAX_WRAPPER_DEPTH] levels). Only folders holding a `contentV2.json`, or that themselves
 *    contain sub-folders, count as manga inside a wrapper, so a normal series with chapter folders
 *    is never mistaken for one.
 */
object LocalLayout {
    private const val MAX_WRAPPER_DEPTH = 3
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "avif", "jxl", "bmp", "heic", "heif")

    /** Names the server or a downloader uses for the series cover; never a page of the chapter. */
    private val COVER_NAMES = setOf("cover", "thumb")

    private fun visible(dir: File): List<File> = dir.listFiles().orEmpty().filter { !it.name.startsWith('.') }

    fun isImage(file: File): Boolean = file.isFile && file.extension.lowercase() in IMAGE_EXTENSIONS

    fun isCover(file: File): Boolean = file.nameWithoutExtension.lowercase() in COVER_NAMES

    fun hasContentJson(dir: File): Boolean = File(dir, ContentJsonConverter.FILE_NAME).isFile

    /**
     * True if the folder directly holds pages: images (a cover is not one) or chapter archives.
     * Metadata files such as ComicInfo.xml or a json next to the chapters do not count, so a series
     * folder that gets a ComicInfo.xml or a cover is still recognised as a series, not as a chapter.
     */
    fun hasPages(dir: File): Boolean = visible(dir).any { it.isFile && ((isImage(it) && !isCover(it)) || Archive.isSupported(it)) }

    fun isWrapper(dir: File): Boolean {
        if (hasPages(dir)) return false
        val subDirs = visible(dir).filter { it.isDirectory }
        if (subDirs.isEmpty()) return false
        if (!subDirs.all { hasContentJson(it) || !hasPages(it) }) return false
        return subDirs.any { hasContentJson(it) || visible(it).any(File::isDirectory) }
    }

    /** The manga folders below [base], wrappers looked through. */
    fun mangaDirectories(base: File): List<File> =
        visible(base)
            .filter { it.isDirectory }
            .flatMap { expand(it, 0) }

    private fun expand(
        dir: File,
        depth: Int,
    ): List<File> =
        if (depth < MAX_WRAPPER_DEPTH && isWrapper(dir)) {
            visible(dir).filter { it.isDirectory }.flatMap { expand(it, depth + 1) }
        } else {
            listOf(dir)
        }

    /** The page images of a folder that is a chapter on its own, in reading order. */
    fun flatImages(dir: File): List<File> =
        visible(dir)
            .filter { isImage(it) && !isCover(it) }
            .sortedWith { a, b -> a.name.compareToCaseInsensitiveNaturalOrder(b.name) }

    /** A manga folder without chapter folders or archives, but with page images. */
    fun isFlatManga(dir: File): Boolean = visible(dir).none { it.isDirectory || Archive.isSupported(it) } && flatImages(dir).isNotEmpty()
}
