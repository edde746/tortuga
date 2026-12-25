package com.edde746.tortuga.ui.image

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.annotation.DelicateCoilApi
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.request.Options

/** Every image comes by [load], until `SingletonImageLoader.reset()` (after the test). */
@OptIn(DelicateCoilApi::class)
internal fun loadImages(load: suspend () -> FetchResult) {
    val fetcher = object : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader) = object : Fetcher {
            override suspend fun fetch() = load()
        }
    }
    SingletonImageLoader.setUnsafe(ImageLoader.Builder(PlatformContext.INSTANCE).components { add(fetcher) }.build())
}
