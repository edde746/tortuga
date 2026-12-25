package com.edde746.tortuga.ui.image

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.annotation.DelicateCoilApi
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** A [RemoteImage] as large as its window, which grows: made again for the new size once that has settled. */
@OptIn(ExperimentalTestApi::class, DelicateCoilApi::class)
class GrowingImageTest {
    @AfterTest
    fun forgetTheImageLoader() = SingletonImageLoader.reset()

    /** The sizes the image was made at, in px; the first made is red, a later one green once [release]d. */
    private val made = CopyOnWriteArrayList<coil3.size.Size>()
    private val release = CompletableDeferred<Unit>()

    @Test
    fun theImageIsMadeAgainOnceItsGrownBoundsSettleAndTheOneBeforeShowsUntilThen() = runComposeUiTest {
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(PlatformContext.INSTANCE).components { add(Pictures()) }.build())
        var width by mutableStateOf(200.dp)
        setContent {
            Box(Modifier.size(width, 100.dp).testTag("picture")) {
                RemoteImage("https://art.test/background.png", contentDescription = null, modifier = Modifier.fillMaxSize(), growing = true)
            }
        }
        until("the first image") { middle() == Color.Red }

        for (dragged in listOf(300.dp, 350.dp, 400.dp)) {
            width = dragged
            mainClock.advanceTimeBy(100)
        }
        until("the second request") { made.size == 2 }
        val scale = density.density
        assertEquals(coil3.size.Size((400 * scale).toInt(), (100 * scale).toInt()), made.last(), "made for the size it settled at")
        assertEquals(Color.Red, middle(), "the first image shows while the second is made")
        release.complete(Unit)
        until("the second image") { middle() == Color.Green }

        width = 250.dp
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
        assertEquals(2, made.size, "a smaller size needs no new image")
        assertEquals(Color.Green, middle())
    }

    private inner class Pictures : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader) = Fetcher {
            made += options.size
            val first = made.size == 1
            if (!first) release.await()
            // Sampled: decoded smaller than its source, so the memory cache's copy doesn't do for a larger size.
            ImageFetchResult(picture(if (first) Color.Red else Color.Green), isSampled = true, dataSource = DataSource.NETWORK)
        }
    }

    private fun picture(color: Color) = ImageBitmap(40, 20).also {
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(it), Size(40f, 20f)) { drawRect(color) }
    }.toCoilBitmap().asImage()

    private fun ComposeUiTest.middle(): Color {
        val pixels = onNodeWithTag("picture").captureToImage().toPixelMap()
        return pixels[pixels.width / 2, pixels.height / 2]
    }

    /** Frames until [reached]: Coil loads off the test's clock. */
    private fun ComposeUiTest.until(what: String, reached: () -> Boolean) {
        val started = TimeSource.Monotonic.markNow()
        while (!reached()) {
            assertTrue(started.elapsedNow() < 10.seconds, "$what didn't come")
            mainClock.advanceTimeByFrame()
        }
    }
}
