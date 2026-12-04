/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.duplicates

import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

/**
 * Perceptual cover hash (difference hash, 64 bit). Two covers of the same series on different sources usually
 * differ by only a few bits even when the size or JPEG quality differs. Only used when the cover can be decoded;
 * images ImageIO cannot read (for example WebP) give null, and null is never treated as "different".
 */
object CoverHash {
    private const val COLUMNS = 9
    private const val ROWS = 8

    /** Hash of an image given as a luma lookup; the outer 5% is ignored so borders and watermarks matter less. */
    fun ofLuma(
        width: Int,
        height: Int,
        luma: (x: Int, y: Int) -> Int,
    ): Long? {
        val marginX = width / 20
        val marginY = height / 20
        val w = width - 2 * marginX
        val h = height - 2 * marginY
        if (w < COLUMNS || h < ROWS) return null
        val cells = Array(ROWS) { DoubleArray(COLUMNS) }
        for (row in 0 until ROWS) {
            val y0 = marginY + row * h / ROWS
            val y1 = maxOf(y0 + 1, marginY + (row + 1) * h / ROWS)
            for (column in 0 until COLUMNS) {
                val x0 = marginX + column * w / COLUMNS
                val x1 = maxOf(x0 + 1, marginX + (column + 1) * w / COLUMNS)
                var sum = 0L
                for (y in y0 until y1) {
                    for (x in x0 until x1) sum += luma(x, y)
                }
                cells[row][column] = sum.toDouble() / ((y1 - y0) * (x1 - x0))
            }
        }
        var bits = 0L
        for (row in 0 until ROWS) {
            for (column in 0 until ROWS) {
                if (cells[row][column] > cells[row][column + 1]) bits = bits or (1L shl (row * ROWS + column))
            }
        }
        // A flat image (blank or placeholder cover) carries no identity.
        val ones = java.lang.Long.bitCount(bits)
        return if (ones < 8 || ones > 56) null else bits
    }

    fun ofBytes(bytes: ByteArray): Long? {
        val image = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull() ?: return null
        return runCatching {
            ofLuma(image.width, image.height) { x, y ->
                val rgb = image.getRGB(x, y)
                (((rgb shr 16) and 0xff) * 299 + ((rgb shr 8) and 0xff) * 587 + (rgb and 0xff) * 114) / 1000
            }
        }.getOrNull()
    }

    fun distance(
        a: Long,
        b: Long,
    ): Int = java.lang.Long.bitCount(a xor b)
}
