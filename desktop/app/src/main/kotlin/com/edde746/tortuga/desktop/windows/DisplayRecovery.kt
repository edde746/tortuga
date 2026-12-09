package com.edde746.tortuga.desktop.windows

import com.edde746.tortuga.desktop.windows.WindowsDisplay.Mode

/** A display as [DisplayRecovery] puts it back ([WindowsDisplay]). */
internal interface RecoverableDisplay {
    fun hdr(): WindowsDisplay.Hdr?
    fun setHdr(enabled: Boolean): Boolean
    fun registryMode(): Mode?
    fun saveMode(mode: Mode): Boolean
}

/**
 * What the display matching switched on one monitor ([monitor], its device path: a GDI name can pass to another monitor
 * when monitors come and go), and the run that switched it ([owner]): [hdr] when it turned HDR on; [savedMode] and
 * [writtenMode] while [WindowsDisplay.setMode] has the registry hold another mode than the user's. A mode set as a
 * temporary one needs nothing here: Windows drops it as its process ends.
 */
internal data class DisplaySwitch(
    val monitor: String,
    val owner: String,
    val hdr: Boolean = false,
    val savedMode: Mode? = null,
    val writtenMode: Mode? = null,
) {
    val isEmpty: Boolean get() = !hdr && writtenMode == null
}

/**
 * The display matching's record of what it switched, kept while it is switched, so that what a run that died left
 * switched (a crash or a kill, where no shutdown hook runs: HDR stays on, washing the desktop out) is put back by a later
 * run ([recover], at its start and at each display change). Each run records its own switch before Windows is asked
 * ([record]); a switch whose run still lives (this one, another one) is never touched. A switch is put back only while
 * the display still shows it (HDR on; the registry holding the written mode), so a setting changed since stays; one
 * whose monitor isn't connected stays recorded until it is.
 *
 * [read] and [write] keep the record (one string; null for none), [isAlive] says whether a run lives, [find] gives the
 * display a monitor is on now (null while it isn't connected).
 */
internal class DisplayRecovery(
    private val read: () -> String?,
    private val write: (String?) -> Unit,
    private val owner: String,
    private val isAlive: (owner: String) -> Boolean,
    private val find: (monitor: String) -> RecoverableDisplay?,
) {
    /** Records this run's [switch] in place of its earlier one on the same monitor; an empty one forgets it. */
    fun record(switch: DisplaySwitch) {
        require(switch.owner == owner) { "a switch of another run: ${switch.owner}" }
        val others = decode(read()).filterNot { it.owner == owner && it.monitor == switch.monitor }
        store(if (switch.isEmpty) others else others + switch)
    }

    /** Puts back what runs that died left switched; the switches put back, for the report. */
    fun recover(): List<DisplaySwitch> {
        val switches = decode(read())
        val done = switches.filter { it.owner != owner && !isAlive(it.owner) && find(it.monitor)?.let { display -> putBack(it, display) } == true }
        if (done.isNotEmpty()) store(switches - done.toSet())
        return done
    }

    private fun store(switches: List<DisplaySwitch>) = write(switches.takeIf { it.isNotEmpty() }?.let(::encode))

    companion object {
        /**
         * Puts [switch] back on [display]: HDR off while it is on, the user's mode back in the registry (and on the
         * display) while the registry holds the written one; true once nothing of it is left.
         */
        fun putBack(switch: DisplaySwitch, display: RecoverableDisplay): Boolean {
            val hdr = !switch.hdr || when (display.hdr()?.enabled) {
                null -> false
                true -> display.setHdr(false)
                false -> true
            }
            val saved = switch.savedMode
            val mode = switch.writtenMode == null || saved == null || when (display.registryMode()?.let { it.same(switch.writtenMode) }) {
                null -> false
                true -> display.saveMode(saved)
                false -> true
            }
            return hdr && mode
        }

        /** One switch a line: monitor, owner, HDR, saved and written mode (`<width>x<height>@<GDI frequency>`). */
        fun encode(switches: List<DisplaySwitch>): String = switches.joinToString("\n") {
            listOf(it.monitor, it.owner, if (it.hdr) "1" else "0", it.savedMode.text(), it.writtenMode.text()).joinToString(SEPARATOR)
        }

        /** [encode]'s switches; a line it can't read is dropped (nothing can be put back from it). */
        fun decode(text: String?): List<DisplaySwitch> = text.orEmpty().lines().mapNotNull { line ->
            val fields = line.split(SEPARATOR)
            if (fields.size != 5 || fields[0].isEmpty() || fields[1].isEmpty()) return@mapNotNull null
            DisplaySwitch(fields[0], fields[1], fields[2] == "1", mode(fields[3]), mode(fields[4]))
        }

        private const val SEPARATOR = "|"

        private fun Mode?.text(): String = if (this == null) "" else "${width}x$height@$frequency"

        private fun mode(text: String): Mode? {
            val match = Regex("""(\d+)x(\d+)@(\d+)""").matchEntire(text) ?: return null
            val (width, height, frequency) = match.destructured
            return Mode(width.toInt(), height.toInt(), frequency.toInt(), WindowsDisplay.refreshOf(frequency.toInt()))
        }

        private fun Mode.same(other: Mode) = width == other.width && height == other.height && frequency == other.frequency
    }
}
