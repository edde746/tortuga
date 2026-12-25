package com.edde746.tortuga.data.settings

/** The read-ahead cache's sizes in MiB: the ones Settings offers after Automatic, and the largest a device can hold. */
internal object CacheSizes {
    private val OFFERED = listOf(64, 128, 256, 512, 1024, 2048, 4096)
    private const val MEBIBYTE = 1024L * 1024

    /** The sizes offered where [largest] is the most the device can hold; null offers every size. */
    fun offered(largest: Int?): List<Int> = OFFERED.filter { largest == null || it <= largest }

    /**
     * The largest size offered to an app that can hold [appMemoryBytes]: at most a quarter of them, since mpv keeps a
     * third of the size again for seeking back and the decoder and the app need the rest; the smallest size in any case.
     */
    fun largest(appMemoryBytes: Long): Int = OFFERED.lastOrNull { it * MEBIBYTE <= appMemoryBytes / 4 } ?: OFFERED.first()
}
