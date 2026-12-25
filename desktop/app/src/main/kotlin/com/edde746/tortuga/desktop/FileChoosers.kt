package com.edde746.tortuga.desktop

import com.edde746.tortuga.log.Log
import com.edde746.tortuga.ui.app.SaveResult
import dev.edde746.desktop.DialogAlreadyOpenException
import dev.edde746.desktop.FileDialogs
import dev.edde746.desktop.FileType
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

private const val TAG = "Files"

/**
 * The largest file the open dialog reads; a bigger one is refused as unreadable before it fills the heap (a video
 * picked by mistake, read whole).
 */
internal const val MAX_OPENED_BYTES = 32 * 1024 * 1024

/**
 * The app's file dialogs over [window] (the platform library's [FileDialogs], made once the window exists): Windows's
 * common item dialogs owned by the window, or the desktop portal's file chooser parented to it under Wayland (exported
 * through xdg-foreign as `wayland:<handle>`); one at a time. Call each from the UI thread; the answers come back there.
 * Reading and writing the chosen file happen on a thread of their own. None logs a path or a file's text. [close]
 * before the window goes.
 */
internal class FileChoosers(private val window: AppWindow) : AutoCloseable {
    private val dialogs = lazy { FileDialogs(window.dialogParent, uiThread, PlatformLog) }

    /**
     * A dialog the app asked for: [type] `OPEN`, `SAVE` or `FOLDER`, titled [title] (empty: the system's own), listing
     * [filter]'s extensions (null: every file).
     */
    data class Request(val type: String, val title: String, val filter: List<String>?)

    /** The dialog open over the window, as the app asked for it; null while none is. For the test report. */
    @Volatile var open: Request? = null
        private set

    /**
     * The folder picker of Settings → Downloads' folder, titled [title], opened at [initial] where that folder exists:
     * [chosen] gets the picked folder's absolute path, nothing when the user cancels. [failed] when the dialog fails,
     * but for one asked for while another is open, which stays the answer to both.
     */
    fun chooseDirectory(title: String, initial: String?, chosen: (String) -> Unit, failed: () -> Unit) {
        open = Request("FOLDER", title, null)
        dialogs.value.chooseDirectory(
            title, initial,
            answered = { folder ->
                open = null
                folder?.let { chosen(it.absolutePath) }
            },
            failed = { e ->
                open = null
                Log.w(TAG) { "The folder picker failed: ${e.javaClass.simpleName}" }
                if (e !is DialogAlreadyOpenException) failed()
            },
        )
    }

    /**
     * The save dialog of Settings → Export and import and of Settings → Home's Export collections
     * (`TortugaPlatform.saveFile`), in the system's own title, [fileName] proposed, listing JSON files (a name typed
     * without an extension gets `.json`). [text] is written as UTF-8 on a thread of its own, then [done] runs on the UI
     * thread; FAILED also when the dialog fails.
     */
    fun saveTextFile(fileName: String, text: String, done: (SaveResult) -> Unit) {
        val json = FileType("JSON", "json")
        open = Request("SAVE", "", json.extensions)
        dialogs.value.chooseSaveFile(
            "", fileName, json,
            answered = { file ->
                open = null
                if (file == null) done(SaveResult.Cancelled) else write(file, text, done)
            },
            failed = {
                open = null
                done(SaveResult.Failed)
            },
        )
    }

    /**
     * The open dialog (`TortugaPlatform.openFile`: Settings → Export and import, Settings → Home's Import collections,
     * the player's shader import), in the system's own title, every file listed. The chosen file is read on a thread of
     * its own and decoded strictly as UTF-8, then its name and text go to [opened], or [failed] runs when it can't be
     * read, is over [MAX_OPENED_BYTES], isn't UTF-8 or the dialog failed, on the UI thread; nothing when the user
     * cancels.
     */
    fun openTextFile(opened: (name: String, text: String) -> Unit, failed: () -> Unit) {
        open = Request("OPEN", "", null)
        dialogs.value.chooseOpenFile(
            "", null,
            answered = { file ->
                open = null
                file?.let { read(it, opened, failed) }
            },
            failed = {
                open = null
                failed()
            },
        )
    }

    /** Ends a dialog still open over the window. Before the window goes. */
    override fun close() {
        if (dialogs.isInitialized()) dialogs.value.close()
    }
}

/** Writes [text] into [file] as UTF-8 on a thread of its own, then [done] on the UI thread. */
private fun write(file: File, text: String, done: (SaveResult) -> Unit) {
    thread(name = "Files.save", isDaemon = true) {
        val saved = try {
            file.writeText(text)
            Log.i(TAG) { "Saved a file of ${text.length} characters" }
            true
        } catch (e: IOException) {
            Log.w(TAG) { "The file couldn't be written: ${e.javaClass.simpleName}" }
            false
        }
        uiThread.execute { done(if (saved) SaveResult.Saved(file.name) else SaveResult.Failed) }
    }
}

/** Reads [file] on a thread of its own ([readText]): its name and text to [opened], else [failed], on the UI thread. */
private fun read(file: File, opened: (name: String, text: String) -> Unit, failed: () -> Unit) {
    thread(name = "Files.open", isDaemon = true) {
        val text = readText(file)
        uiThread.execute { if (text != null) opened(file.name, text) else failed() }
    }
}

/**
 * [file]'s text, strictly UTF-8, or null when it can't be read, is over [MAX_OPENED_BYTES] or isn't UTF-8 (a
 * CharacterCodingException is an IOException). Running out of memory is a file that couldn't be read too, not the
 * reader's end with no answer.
 */
internal fun readText(file: File): String? = try {
    val bytes = ByteArrayOutputStream()
    file.inputStream().use {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = it.read(buffer)
            if (n < 0) break
            if (bytes.size() + n > MAX_OPENED_BYTES) throw IOException("over $MAX_OPENED_BYTES bytes")
            bytes.write(buffer, 0, n)
        }
    }
    bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
} catch (e: IOException) {
    Log.w(TAG) { "The file couldn't be read: ${e.javaClass.simpleName}" }
    null
} catch (e: OutOfMemoryError) {
    Log.w(TAG) { "The file couldn't be read: ${e.javaClass.simpleName}" }
    null
}
