package com.edde746.tortuga.desktop

import com.edde746.tortuga.log.Log
import com.edde746.tortuga.ui.app.SaveResult
import dev.edde746.desktop.DesktopWindow
import dev.edde746.desktop.FileDialogs
import dev.edde746.desktop.FileType
import dev.edde746.mpv.engine.jvm.WaylandSession
import java.awt.EventQueue
import java.awt.Window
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

/*
 * The app's file dialogs, the platform library's [FileDialogs] (a JFileChooser in the system's look, the desktop
 * portal's inside the Flatpak), and the reading and writing of the files they choose. A portal dialog is attached to
 * the window: a native Wayland window as `wayland:<handle>` (exported through xdg-foreign,
 * [WaylandSession.portalParent]), an X11 one as its X window ([DesktopWindow.portalParent]); one the compositor
 * doesn't export within a second shows on its own. [FileDialogs] asks for the parent on its portal thread, off the AWT
 * event thread, which the export needs free. Call each on the AWT event thread (Compose's main thread). None logs a
 * path or a file's text.
 */
private val dialogs = FileDialogs(
    portalParent = { window -> WaylandSession.portalParent(window) ?: DesktopWindow.portalParent(window) },
    log = PlatformLog,
)

/**
 * The folder picker of Settings → Downloads' folder over [parent], titled [title], opened at [initial] where that
 * folder exists: [chosen] gets the picked folder's absolute path, nothing when the user cancels or the portal fails
 * (logged).
 */
internal fun chooseDirectory(parent: Window, title: String, initial: String?, chosen: (String) -> Unit) =
    dialogs.chooseDirectory(
        parent, title, initial,
        answered = { folder -> folder?.let { chosen(it.absolutePath) } },
        failed = { e -> Log.w(TAG) { "The folder picker failed: ${e.javaClass.simpleName}" } },
    )

/**
 * The save dialog of Settings → Export and import and of Settings → Home's Export collections
 * (`TortugaPlatform.saveFile`) over [parent], [fileName] proposed, listing JSON files (a name typed without an
 * extension gets `.json`). [text] is written as UTF-8 on a thread of its own, then [done] runs on the AWT event thread;
 * FAILED also when the portal fails.
 */
internal fun saveTextFile(parent: Window, fileName: String, text: String, done: (SaveResult) -> Unit) =
    dialogs.chooseSaveFile(
        parent, fileName, FileType("JSON", "json"),
        answered = { file -> if (file == null) done(SaveResult.CANCELLED) else write(file, text, done) },
        failed = { done(SaveResult.FAILED) },
    )

/**
 * The open dialog (`TortugaPlatform.openFile`: Settings → Export and import, Settings → Home's Import collections, the
 * player's shader import) over [parent]. The chosen file is read on a thread of its own and decoded strictly as UTF-8,
 * then its name and text go to [opened], or [failed] runs when it can't be read, is over [MAX_OPENED_BYTES], isn't
 * UTF-8 or the portal failed, on the AWT event thread; nothing when the user cancels.
 */
internal fun openTextFile(parent: Window, opened: (name: String, text: String) -> Unit, failed: () -> Unit) =
    dialogs.chooseOpenFile(parent, answered = { file -> file?.let { read(it, opened, failed) } }, failed = { failed() })

/** Writes [text] into [file] as UTF-8 on a thread of its own, then [done] on the AWT event thread. */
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
        EventQueue.invokeLater { done(if (saved) SaveResult.SAVED else SaveResult.FAILED) }
    }
}

/** Reads [file] on a thread of its own ([readText]): its name and text to [opened], else [failed], on the AWT event thread. */
private fun read(file: File, opened: (name: String, text: String) -> Unit, failed: () -> Unit) {
    thread(name = "Files.open", isDaemon = true) {
        val text = readText(file)
        EventQueue.invokeLater { if (text != null) opened(file.name, text) else failed() }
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
