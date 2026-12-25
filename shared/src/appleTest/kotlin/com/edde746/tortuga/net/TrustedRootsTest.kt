package com.edde746.tortuga.net

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalForeignApi::class)
class TrustedRootsTest {
    /** mpv refuses to start without the file, and the system clears caches under a running app. */
    @Test
    fun aFileClearedMeanwhileIsWrittenAgain() {
        val files = NSFileManager.defaultManager
        assertTrue(files.removeItemAtPath(trustedRootsFile(), error = null), "the first ask writes the file")
        assertTrue(files.fileExistsAtPath(trustedRootsFile()), "the next ask writes it again")
    }
}
