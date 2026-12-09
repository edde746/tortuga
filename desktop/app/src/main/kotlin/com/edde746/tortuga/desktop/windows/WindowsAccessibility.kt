package com.edde746.tortuga.desktop.windows

import com.edde746.tortuga.desktop.bind
import com.edde746.tortuga.desktop.int
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandle

/**
 * Windows' accessibility settings the app follows: whether a screen reader runs (`SPI_GETSCREENREADER`, which Narrator,
 * NVDA and JAWS set while they run) and Settings → Accessibility → Text size (`TextScaleFactor` under the user's
 * `Software\Microsoft\Accessibility`, a percentage from 100 to 225, absent at 100).
 */
internal object WindowsAccessibility {
    fun screenReader(): Boolean = Arena.ofConfined().use { a ->
        val value = a.allocate(JAVA_INT)
        check(systemParametersInfoW.int(SPI_GETSCREENREADER, 0, value, 0) != 0) { "SystemParametersInfoW(SPI_GETSCREENREADER) failed" }
        value.get(JAVA_INT, 0) != 0
    }

    /** Text size as a factor of the desktop's scale: 1 to 2.25. */
    fun textScale(): Float =
        (WindowsRegistry.dword(WindowsRegistry.Root.CURRENT_USER, "Software\\Microsoft\\Accessibility", "TextScaleFactor") ?: 100L) / 100f

    private const val SPI_GETSCREENREADER = 0x0046

    private val systemParametersInfoW: MethodHandle = SymbolLookup.libraryLookup("user32", Arena.global())
        .bind("SystemParametersInfoW", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT))
}
