package com.edde746.tortuga.desktop

import com.edde746.tortuga.ui.app.SaveResult
import org.junit.Assume.assumeFalse
import java.awt.EventQueue
import java.awt.GraphicsEnvironment
import java.awt.Window
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JDialog
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.Timer
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileChoosersTest {
    private val file: File = Files.createTempFile("opened", ".json").toFile()

    @AfterTest
    fun delete() {
        file.delete()
    }

    /** A file picked by mistake (a video) is refused as unreadable, before it is read whole. */
    @Test
    fun aFileOverTheLimitIsUnreadable() {
        RandomAccessFile(file, "rw").use { it.setLength(MAX_OPENED_BYTES + 1L) }
        assertNull(readText(file))
    }

    @Test
    fun aFileAtTheLimitIsRead() {
        RandomAccessFile(file, "rw").use { it.setLength(MAX_OPENED_BYTES.toLong()) }
        assertEquals(MAX_OPENED_BYTES, readText(file)?.length)
    }

    /**
     * The save dialog's modal loop runs in an AWT event of its own, after the event that asked for it: inside the
     * caller's (a coroutine Compose's UI dispatcher is flushing), its nested frames flush that dispatcher again.
     */
    @Test
    fun theSaveDialogShowsAfterTheEventThatAskedForIt() {
        assumeFalse("no display", GraphicsEnvironment.isHeadless())
        val order = mutableListOf<String>()
        val answered = CountDownLatch(1)
        val parent = JFrame()
        try {
            EventQueue.invokeAndWait {
                // Cancels the dialog once it shows.
                Timer(50) { event ->
                    val dialog = Window.getWindows().filterIsInstance<JDialog>().firstOrNull { it.isShowing } ?: return@Timer
                    (event.source as Timer).stop()
                    (dialog.contentPane.components.single() as JFileChooser).cancelSelection()
                }.start()
                saveTextFile(parent, "export.json", "{}") { result ->
                    order += "answered $result"
                    answered.countDown()
                }
                order += "returned"
            }
            assertTrue(answered.await(30, TimeUnit.SECONDS), "the dialog never answered")
            assertEquals(listOf("returned", "answered ${SaveResult.CANCELLED}"), order)
        } finally {
            EventQueue.invokeAndWait(parent::dispose)
        }
    }
}
