package com.edde746.tortuga.ui.image

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import coil3.Bitmap
import coil3.ComponentRegistry
import coil3.ImageLoader
import coil3.decode.Decoder
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.svg.SvgDecoder
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

internal actual fun Bitmap.toComposeBitmap(): ImageBitmap = asComposeImageBitmap()

internal actual fun ImageBitmap.toCoilBitmap(): Bitmap = asSkiaBitmap()

internal actual fun Bitmap.closeNative() = close()

// Skia's BGRA bytes in memory order are the ARGB ints' little-endian bytes.
internal actual fun argbBitmap(pixels: IntArray, width: Int, height: Int): Bitmap {
    val bytes = ByteArray(pixels.size * 4)
    for ((i, pixel) in pixels.withIndex()) {
        bytes[i * 4] = pixel.toByte()
        bytes[i * 4 + 1] = (pixel shr 8).toByte()
        bytes[i * 4 + 2] = (pixel shr 16).toByte()
        bytes[i * 4 + 3] = (pixel ushr 24).toByte()
    }
    val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL)
    return Bitmap().apply {
        allocPixels(info)
        installPixels(info, bytes, width * 4)
    }
}

internal actual fun ComponentRegistry.Builder.addDecoders() {
    // First: the other takes every image.
    add(BoundedSvg)
    add(FilteredSkiaDecoder.Factory())
}

/** SVG drawings of [MAX_ENCODED_BYTES] at most: Coil's decoder reads a file whole, [FilteredSkiaDecoder] refuses the others. */
private object BoundedSvg : Decoder.Factory {
    private val svg = SvgDecoder.Factory()

    override fun create(result: SourceFetchResult, options: Options, imageLoader: ImageLoader): Decoder? =
        svg.create(result, options, imageLoader)?.takeUnless { result.source.source().request(MAX_ENCODED_BYTES + 1) }
}
