package com.edde746.tortuga.ui.image

import coil3.Bitmap
import coil3.size.Size
import coil3.transform.Transformation
import kotlin.math.roundToInt

/**
 * Blurs an image past recognition, so an episode's still gives nothing away: each cell of a grid [CELLS] across (the
 * image's aspect kept) is the average of the pixels under it, and the grid is box-blurred [PASSES] times, close to a
 * Gaussian over about 1/16 of the width; drawn at the image's size, the screen's filtering spreads it smoothly. Only
 * colours and their rough layout are left. It runs on the decoded pixels, so it works the same on every Android
 * version (a Compose blur draws nothing different before Android 12) and on the desktop. The pixels are read
 * [STRIP] rows at a time and the grid written in one go ([argbBitmap]), as lists scroll new stills in. Coil runs it off
 * the main thread, once per image and size, and keeps what it gives in its memory cache, so a list scrolls past it at no
 * cost.
 */
internal object StillBlur : Transformation() {
    override val cacheKey = "stillBlur"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val image = input.toComposeBitmap()
        val width = image.width
        val height = image.height
        val columns = CELLS
        val rows = (CELLS * height.toFloat() / width).roundToInt().coerceAtLeast(1)
        // The sums of each cell's channels and its pixel count, from a strip of rows at a time.
        val cells = columns * rows
        val alpha = LongArray(cells)
        val red = LongArray(cells)
        val green = LongArray(cells)
        val blue = LongArray(cells)
        val counts = IntArray(cells)
        val column = IntArray(width) { x -> x * columns / width }
        val strip = IntArray(width * minOf(STRIP, height))
        for (top in 0 until height step STRIP) {
            val lines = minOf(STRIP, height - top)
            image.readPixels(strip, startY = top, height = lines)
            for (line in 0 until lines) {
                val cellRow = (top + line) * rows / height * columns
                val start = line * width
                for (x in 0 until width) {
                    val cell = cellRow + column[x]
                    val pixel = strip[start + x]
                    alpha[cell] += (pixel ushr 24).toLong()
                    red[cell] += (pixel shr 16 and 0xFF).toLong()
                    green[cell] += (pixel shr 8 and 0xFF).toLong()
                    blue[cell] += (pixel and 0xFF).toLong()
                    counts[cell]++
                }
            }
        }
        val channels = listOf(alpha, red, green, blue).map { sums -> FloatArray(cells) { sums[it].toFloat() / counts[it].coerceAtLeast(1) } }
        val scratch = FloatArray(maxOf(columns, rows))
        repeat(PASSES) {
            for (channel in channels) {
                boxBlur(channel, columns, rows, across = true, scratch)
                boxBlur(channel, columns, rows, across = false, scratch)
            }
        }
        val (a, r, g, b) = channels
        val pixels = IntArray(cells) { cell ->
            (a[cell].roundToInt() shl 24) or (r[cell].roundToInt() shl 16) or (g[cell].roundToInt() shl 8) or b[cell].roundToInt()
        }
        return argbBitmap(pixels, columns, rows)
    }
}

/**
 * One pass of a 3-wide box blur along the rows ([across]) or the columns of [values], a [columns] × [rows] grid, through
 * [line] (at least as long as a row and a column); the edges repeat their last cell.
 */
private fun boxBlur(values: FloatArray, columns: Int, rows: Int, across: Boolean, line: FloatArray) {
    val lines = if (across) rows else columns
    val length = if (across) columns else rows
    for (l in 0 until lines) {
        fun index(i: Int) = if (across) l * columns + i else i * columns + l
        for (i in 0 until length) line[i] = values[index(i)]
        for (i in 0 until length) {
            values[index(i)] = (line[(i - 1).coerceAtLeast(0)] + line[i] + line[(i + 1).coerceAtMost(length - 1)]) / 3f
        }
    }
}

/** The grid's cells across: a 16:9 still is 24 × 14 of them. */
private const val CELLS = 24

/** The box blur's passes over the grid: three come close to a Gaussian of 1.4 cells. */
private const val PASSES = 3

/** The rows of the image read at once: a 720p still's in 23 reads rather than 720. */
private const val STRIP = 32
