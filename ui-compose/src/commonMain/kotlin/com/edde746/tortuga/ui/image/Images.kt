package com.edde746.tortuga.ui.image

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.isUnspecified
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import coil3.Bitmap
import coil3.ComponentRegistry
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.compose.CrossfadePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.setSingletonImageLoaderFactory
import coil3.compose.useExistingImageAsPlaceholder
import coil3.disk.DiskCache
import coil3.PlatformContext
import coil3.Uri
import coil3.decode.DataSource
import coil3.filePath
import coil3.intercept.Interceptor
import coil3.network.ConnectivityChecker
import coil3.network.DeDupeConcurrentRequestStrategy
import coil3.network.NetworkFetcher
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.crossfade
import coil3.request.transformations
import coil3.toUri
import com.edde746.tortuga.ui.probe.perfImage
import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import okio.Path.Companion.toOkioPath
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Makes Coil load images through the app's [http] client (`AppGraph.http`: its User-Agent, proxy and TLS settings)
 * and decode them through the platform's [addDecoders], with a short crossfade ([RemoteImage] fades its own in), keeping
 * them on disk in [directory] ([artworkImageLoader]). Files are read only from [artworkFolders], the folders artwork is
 * saved in with downloads. Call once, at the root of the app, before any [RemoteImage].
 */
// setSingletonImageLoaderFactory is Coil's documented Compose Multiplatform setup; it is marked experimental.
@OptIn(ExperimentalCoilApi::class)
@Composable
fun ProvideImageLoader(http: HttpClient, directory: File, artworkFolders: () -> Set<String>) {
    setSingletonImageLoaderFactory { context -> artworkImageLoader(context, http, directory, artworkFolders) }
}

/**
 * [ProvideImageLoader]'s loader: its disk cache in [directory] ([openArtworkDiskCache]), not Coil's shared default, and
 * its addresses checked ([ArtworkAddresses]) and what it stored renewed ([ArtworkFreshness]). It always asks the network: Coil's own check fails a request at once while
 * the active network doesn't claim to reach the internet, as Android 8 has it for a VPN that carries only some of the
 * traffic.
 */
@OptIn(ExperimentalCoilApi::class)
internal fun artworkImageLoader(context: PlatformContext, http: HttpClient, directory: File, artworkFolders: () -> Set<String>): ImageLoader =
    ImageLoader.Builder(context)
        .components {
            add(ArtworkAddresses(artworkFolders))
            add(
                NetworkFetcher.Factory(
                    networkClient = { ArtworkClient(http) },
                    cacheStrategy = { ArtworkFreshness() },
                    connectivityChecker = { ConnectivityChecker.ONLINE },
                    // Two cards of one picture: the second takes what the first stored.
                    concurrentRequestStrategy = { DeDupeConcurrentRequestStrategy() },
                ),
            )
            addDecoders()
        }
        .diskCache { openArtworkDiskCache(directory) }
        .crossfade(true)
        .build()

/**
 * Lets only web addresses, `data:` ones and files in [folders] through to Coil's fetchers. An image's address is an
 * addon's text, and Coil also opens files: on Windows a path such as `file:////host/share/x.png` names another
 * computer, which Windows signs in to with the user's credentials as it opens it. The check never touches the file.
 */
private class ArtworkAddresses(private val folders: () -> Set<String>) : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val uri = when (val data = request.data) {
            is String -> data.toUri()
            is Uri -> data
            else -> return chain.proceed()
        }
        return if (allows(uri)) chain.proceed() else ErrorResult(null, request, IllegalArgumentException("Not an image address the app opens"))
    }

    private fun allows(uri: Uri): Boolean = when (uri.scheme?.lowercase()) {
        "http", "https", "data" -> true
        null, "file" -> uri.filePath?.let(::saved) == true
        else -> false
    }

    /** [path], as Coil would open it, lies in one of [folders]. `Path.of` needs Android 14. */
    private fun saved(path: String): Boolean = try {
        val file = Paths.get(path).normalize()
        folders().any { file.startsWith(Paths.get(it).normalize()) }
    } catch (_: InvalidPathException) {
        false
    }
}

/**
 * Coil's disk cache in [directory] (the app's own, never the system's shared temporary folder, where other users could
 * read what was viewed), which is created readable by its owner alone where the file system has POSIX permissions, once
 * this process holds `<directory>.lock` beside it. Null while another loader holds it, in this process or another (a
 * second Tortuga on the same data): that loader keeps its artwork in memory only, as two writers would corrupt the
 * cache's journal. The hold ends when the disk cache shuts down.
 */
internal fun openArtworkDiskCache(directory: File): DiskCache? {
    val path = directory.toPath()
    Files.createDirectories(path)
    if ("posix" in path.fileSystem.supportedFileAttributeViews()) Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
    val channel = FileChannel.open(path.resolveSibling("${directory.name}.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
    val lock = try {
        channel.tryLock()
    } catch (e: OverlappingFileLockException) {
        null
    }
    if (lock == null) {
        channel.close()
        return null
    }
    return HeldDiskCache(DiskCache.Builder().directory(directory.toOkioPath()).build(), channel)
}

/** [delegate], its directory held through [lock] (its lock file's channel) until it shuts down. */
private class HeldDiskCache(private val delegate: DiskCache, private val lock: FileChannel) : DiskCache by delegate {
    override fun shutdown() {
        delegate.shutdown()
        lock.close()
    }
}

/**
 * This platform's decoders, ahead of Coil's own: each image decoded at the size it is drawn, shrunk without aliasing,
 * and SVG drawings (an addon's logo) drawn at that size.
 */
internal expect fun ComponentRegistry.Builder.addDecoders()

/**
 * An image from [url] (posters, backgrounds, logos), cropped to the bounds by default, placed by [alignment] where it
 * doesn't fill them; without [url], or once it fails to load, the one from [fallbackUrl] instead (unless it is the
 * same). [fallback] shows while it loads and [missing] (else [fallback] still) once no image is to come (no URL, or the
 * last one failed, which calls [onMissing]), so a card is never an empty box; [blank] (a card's own fill) fills the
 * bounds under it. A loaded image fades in over [blank] ([fadingIn]), which goes when the fade ends: nothing is drawn
 * under an image once it is in. [blurred] shows [url]'s image blurred past recognition ([StillBlur]); [fallbackUrl]'s
 * stays sharp. An image is made at the size it first shows at; a [growing]
 * one (a picture as large as the window) is made again once its bounds have grown and settled, the one before showing
 * until then. Its first successful load marks `image` to the perf probe ([perfImage]); each gives [onAspect] the
 * image's width over height.
 */
@Composable
fun RemoteImage(
    url: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    alignment: Alignment = Alignment.Center,
    blank: Color = Color.Unspecified,
    fallbackUrl: String? = null,
    blurred: Boolean = false,
    growing: Boolean = false,
    onAspect: ((Float) -> Unit)? = null,
    onMissing: (() -> Unit)? = null,
    missing: (@Composable () -> Unit)? = null,
    fallback: @Composable () -> Unit = {},
) {
    var failed by remember(url, fallbackUrl) { mutableStateOf(false) }
    val shown = if (failed || url == null) fallbackUrl else url
    val blur = blurred && shown == url
    var loaded by remember(shown) { mutableStateOf(false) }
    // A growing image's bounds, the size it is made at, and the last one made; and whether no image is to come.
    var bounds by remember { mutableStateOf(IntSize.Zero) }
    var target by remember { mutableStateOf(IntSize.Zero) }
    var made by remember(shown) { mutableStateOf<Painter?>(null) }
    var gone by remember(shown) { mutableStateOf(shown == null) }
    if (growing) {
        LaunchedEffect(Unit) {
            snapshotFlow { bounds }.collectLatest {
                if (it.width <= target.width && it.height <= target.height) return@collectLatest
                if (target != IntSize.Zero) delay(GROWTH_SETTLE_MS)
                target = it
            }
        }
    }
    val placed = if (growing) modifier.onSizeChanged { bounds = it } else modifier
    Box(if (loaded || blank.isUnspecified) placed.perfImage(loaded) else placed.perfImage(loaded).background(blank)) {
        if (!loaded) (if (gone) missing ?: fallback else fallback)()
        if (shown != null && (!growing || target != IntSize.Zero)) {
            // Coil's crossfade fades an image in over nothing, whatever is behind the card: fadingIn's is over the blank.
            val context = LocalPlatformContext.current
            val request = remember(shown, context, blur, target) {
                ImageRequest.Builder(context).data(shown).crossfade(false).apply {
                    if (blur) transformations(StillBlur)
                    if (growing) size(target.width, target.height).useExistingImageAsPlaceholder(made != null)
                }.build()
            }
            AsyncImage(
                model = request,
                contentDescription = contentDescription,
                modifier = Modifier.matchParentSize(),
                transform = {
                    val before = made
                    when {
                        before == null -> it.fadingIn(blank, contentScale)
                        it is AsyncImagePainter.State.Error -> it.copy(painter = before)
                        else -> it
                    }
                },
                alignment = alignment,
                contentScale = contentScale,
                onState = {
                    if (growing && it is AsyncImagePainter.State.Success) made = it.painter
                    loaded = it is AsyncImagePainter.State.Success || made != null
                    if (it is AsyncImagePainter.State.Success && onAspect != null) {
                        val image = it.result.image
                        if (image.width > 0 && image.height > 0) onAspect(image.width.toFloat() / image.height)
                    }
                    if (it is AsyncImagePainter.State.Error && made == null) {
                        if (url != null && !failed && fallbackUrl != null && fallbackUrl != url) {
                            failed = true
                        } else {
                            gone = true
                            onMissing?.invoke()
                        }
                    }
                },
            )
        }
    }
}

/** How long a [RemoteImage]'s bounds must hold still before it is made again for them: a window's edge being dragged. */
private const val GROWTH_SETTLE_MS = 300L

/**
 * An image just loaded from the network or the disk fading in over 200 ms over [blank], which stays whole under it
 * until the fade ends and is then dropped ([CrossfadePainter] lets go of its start). One from the memory cache shows at
 * once, as with Coil's crossfade.
 */
private fun AsyncImagePainter.State.fadingIn(blank: Color, contentScale: ContentScale): AsyncImagePainter.State =
    if (this is AsyncImagePainter.State.Success && result.dataSource != DataSource.MEMORY_CACHE) {
        val start = if (blank.isSpecified) ColorPainter(blank) else null
        copy(painter = CrossfadePainter(start, painter, contentScale, fadeStart = false, preferEndFirstIntrinsicSize = true))
    } else {
        this
    }

/** Coil's software bitmap (a [coil3.transform.Transformation]'s input) as Compose's, to draw it into another. */
internal expect fun Bitmap.toComposeBitmap(): ImageBitmap

/** Compose's bitmap as Coil's (a [coil3.transform.Transformation]'s output); on Android a hardware bitmap. */
internal expect fun ImageBitmap.toCoilBitmap(): Bitmap

/**
 * Frees a [coil3.transform.Transformation]'s input once it is drawn into the output, which Coil hands it alone (it
 * caches only the output): on desktop Skia's pixels go at once instead of when the garbage collector finds the bitmap;
 * nothing on Android.
 */
internal expect fun Bitmap.closeNative()

/**
 * Coil's bitmap of [width] × [height] [pixels], row by row as unpremultiplied ARGB, written in one go (a
 * [coil3.transform.Transformation]'s output); on Android a hardware bitmap.
 */
internal expect fun argbBitmap(pixels: IntArray, width: Int, height: Int): Bitmap
