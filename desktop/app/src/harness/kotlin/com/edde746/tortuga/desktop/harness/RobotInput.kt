package com.edde746.tortuga.desktop.harness

import dev.edde746.desktop.DesktopWindow
import java.awt.MouseInfo
import java.awt.Robot
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.system.exitProcess

/**
 * Harness only (Linux test runs): real mouse and keyboard input into the KDE Plasma Wayland session, one command per
 * line on stdin, each answered `ok` or `error <reason>` on stdout once done.
 *
 *     java -Dsun.java2d.uiScale=1 @harness.args com.edde746.tortuga.desktop.harness.RobotInputKt
 *
 * Two paths, one per kind of app window. Screen coordinates are physical pixels either way, the pixels the app's
 * report uses.
 *
 * For an Xwayland window (the default): java.awt.Robot, which sends XTEST to Xwayland. KWin passes emulated X11 input
 * (XTEST through Xwayland's EI) only from the executables named in `kwinrc` `[Xwayland] XwaylandEisNoPromptApps`,
 * which is `java` for test runs; anything else gets a permission prompt. Screen coordinates are X11 root pixels,
 * which are physical pixels there (Xwayland apps scale themselves). The pointer moves through XTEST as the buttons
 * do, so KWin's pointer moves and Xwayland's follows it. Robot's own mouseMove is an XWarpPointer, which moves only
 * Xwayland's pointer (KWin follows a warp only while the app hides the cursor): KWin's stays behind, and when KWin
 * sends its position between a click's press and release, the release lands there and the click is lost (about one
 * run in two).
 *
 * For a native Wayland window (JetBrains Runtime's WLToolkit), with `-Dtortuga.input=wayland
 * -Dtortuga.input.scale=<the output's scale>`: KWin's fake input protocol (`org_kde_kwin_fake_input`), which KWin
 * feeds through its own input handling as it does a device's, so the events reach the window under the pointer or
 * with the keyboard focus as a user's do. Under WLToolkit java.awt.Robot sends nothing (JetBrains Runtime 25), unless
 * it goes through the RemoteDesktop portal, which asks the user first. KWin offers fake input only to an executable
 * that an application entry (`.desktop` file) names in `Exec` with `X-KDE-Wayland-Interfaces=org_kde_kwin_fake_input`:
 * the harness starts this program from such an executable, a copy of `java`. KWin's coordinates are logical pixels,
 * the physical ones over the scale. KWin 6.4 takes fake key presses as its shortcuts too (Alt+F4 closes the window);
 * KWin 6.3 doesn't (Alt+F4 reaches the window as keys and closes nothing).
 *
 * Commands (keys are AWT `KeyEvent.VK_*` names without the prefix; a chord joins them with `+`):
 * - `move X Y`
 * - `click X Y [left|right|middle]`, `double X Y`
 * - `press X Y` / `release X Y` (the left button, for a drag)
 * - `wheel X Y NOTCHES [KEY]` (positive scrolls down, as AWT counts), with KEY held, e.g. `SHIFT` (sideways)
 * - `key NAME[+NAME...]`, e.g. `key ENTER`, `key CONTROL+A`
 * - `xkey KEYSYM`: one key by X keysym name, for keys Robot can't send (`xkey Menu`)
 * - `type TEXT`: US-layout key presses for printable ASCII (the test host's layout)
 */
fun main() {
    val input = runCatching {
        when (val path = System.getProperty("tortuga.input")) {
            null -> X11Input()
            "wayland" -> FakeInput(requireNotNull(System.getProperty("tortuga.input.scale")?.toDoubleOrNull()) { "-Dtortuga.input.scale=<scale> missing" })
            else -> throw IllegalArgumentException("unknown -Dtortuga.input=$path")
        }
    }
    for (line in generateSequence(::readLine)) {
        if (line.isBlank()) continue
        val reply = try {
            run(input.getOrThrow(), line)
            "ok"
        } catch (e: Exception) {
            "error ${e.message ?: e::class.simpleName}"
        }
        println(reply)
        System.out.flush()
    }
    exitProcess(0)
}

/** One way into the session: the pointer, its buttons and wheel, and keys by AWT key code. */
private interface Input {
    fun move(x: Int, y: Int)
    fun button(button: Button, down: Boolean)

    /** [notches] wheel steps, positive down. */
    fun wheel(notches: Int)
    fun key(code: Int, down: Boolean)

    /** A press and release of the key X names [keysym]. */
    fun keysym(keysym: String)
}

/** A mouse button: its AWT mask and its Linux input event code (`BTN_*`). */
private enum class Button(val mask: Int, val code: Int) {
    LEFT(InputEvent.BUTTON1_DOWN_MASK, 0x110),
    MIDDLE(InputEvent.BUTTON2_DOWN_MASK, 0x112),
    RIGHT(InputEvent.BUTTON3_DOWN_MASK, 0x111),
}

private fun run(input: Input, line: String) {
    val command = line.substringBefore(' ')
    val rest = line.substringAfter(' ', "")
    val args = rest.split(' ').filter { it.isNotEmpty() }
    fun int(i: Int) = args.getOrNull(i)?.toIntOrNull() ?: throw IllegalArgumentException("'$command' needs a number at ${i + 1}")
    when (command) {
        "move" -> input.move(int(0), int(1))
        "click" -> {
            input.move(int(0), int(1))
            click(input, button(args.getOrNull(2) ?: "left"))
        }
        "double" -> {
            input.move(int(0), int(1))
            click(input, Button.LEFT)
            Thread.sleep(80)
            click(input, Button.LEFT)
        }
        "press" -> {
            input.move(int(0), int(1))
            input.button(Button.LEFT, true)
        }
        "release" -> {
            input.move(int(0), int(1))
            input.button(Button.LEFT, false)
        }
        "wheel" -> {
            input.move(int(0), int(1))
            val held = args.getOrNull(3)?.let(::keyCode)
            if (held == null) {
                input.wheel(int(2))
            } else {
                input.key(held, true)
                try {
                    Thread.sleep(60)
                    input.wheel(int(2))
                    Thread.sleep(60)
                } finally {
                    input.key(held, false)
                }
            }
        }
        "key" -> chord(input, rest.trim().split('+').map(::keyCode))
        "xkey" -> input.keysym(rest.trim())
        "type" -> rest.forEach { typeChar(input, it) }
        else -> throw IllegalArgumentException("unknown command '$command'")
    }
}

private fun button(name: String) =
    Button.entries.find { it.name.equals(name, ignoreCase = true) } ?: throw IllegalArgumentException("unknown button '$name'")

private fun click(input: Input, button: Button) {
    input.button(button, true)
    Thread.sleep(40)
    input.button(button, false)
}

/** java.awt.Robot through XTEST into Xwayland, and XTest itself for what Robot doesn't send ([XTest]). */
private class X11Input : Input {
    private val robot = Robot().apply { autoDelay = 0 }

    override fun move(x: Int, y: Int) = moveTo(x, y)
    override fun button(button: Button, down: Boolean) = if (down) robot.mousePress(button.mask) else robot.mouseRelease(button.mask)
    override fun wheel(notches: Int) = robot.mouseWheel(notches)
    override fun key(code: Int, down: Boolean) = if (down) robot.keyPress(code) else robot.keyRelease(code)
    override fun keysym(keysym: String) = XTest.key(keysym)
}

/**
 * What java.awt.Robot doesn't send through XTEST: keys its keysym table lacks (no VK_CONTEXT_MENU: the key arrives as
 * keycode 0), by X keysym name (`Menu`), and pointer motion (moveTo). From this same `java` process, so KWin takes it.
 */
private object XTest {
    private val linker = Linker.nativeLinker()
    private val arena = Arena.global()
    private val x11 = SymbolLookup.libraryLookup("libX11.so.6", arena)
    private val xtst = SymbolLookup.libraryLookup("libXtst.so.6", arena)
    private fun fn(lookup: SymbolLookup, name: String, descriptor: FunctionDescriptor) =
        linker.downcallHandle(lookup.find(name).orElseThrow(), descriptor)
    private val openDisplay = fn(x11, "XOpenDisplay", FunctionDescriptor.of(ADDRESS, ADDRESS))
    private val stringToKeysym = fn(x11, "XStringToKeysym", FunctionDescriptor.of(JAVA_LONG, ADDRESS))
    private val keysymToKeycode = fn(x11, "XKeysymToKeycode", FunctionDescriptor.of(JAVA_BYTE, ADDRESS, JAVA_LONG))
    private val flush = fn(x11, "XFlush", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    private val fakeKey = fn(xtst, "XTestFakeKeyEvent", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_LONG))
    private val fakeMotion = fn(xtst, "XTestFakeMotionEvent", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG))
    private val display: MemorySegment by lazy {
        (openDisplay.invokeExact(MemorySegment.NULL) as MemorySegment).also { check(it.address() != 0L) { "XOpenDisplay failed" } }
    }

    fun key(keysymName: String) {
        val keysym = stringToKeysym.invokeExact(arena.allocateFrom(keysymName)) as Long
        require(keysym != 0L) { "unknown X keysym '$keysymName'" }
        val keycode = (keysymToKeycode.invokeExact(display, keysym) as Byte).toInt() and 0xff
        require(keycode != 0) { "no keycode for X keysym '$keysymName'" }
        for (down in intArrayOf(1, 0)) {
            fakeKey.invokeExact(display, keycode, down, 0L) as Int
            flush.invokeExact(display) as Int
            Thread.sleep(40)
        }
    }

    /** An absolute motion to [x], [y] on the current screen. */
    fun motion(x: Int, y: Int) {
        fakeMotion.invokeExact(display, -1, x, y, 0L) as Int
        flush.invokeExact(display) as Int
    }
}

/**
 * Moves KWin's pointer (XTEST through EI, in KWin's logical pixels: root pixels over Xwayland's scale, which KWin
 * gives X clients as `Xft.dpi`) and waits up to a second for Xwayland's pointer, which KWin's motion moves, to get
 * there. Over the app's windows it does within milliseconds (the first motion also waits for Xwayland's EI
 * connection); over what KWin draws itself (a title bar) it doesn't follow, and the wait runs out.
 */
private fun moveTo(x: Int, y: Int) {
    val scale = DesktopWindow.uiScale
    XTest.motion((x / scale).roundToInt(), (y / scale).roundToInt())
    val slack = ceil(scale).toInt()
    val until = System.nanoTime() + 1_000_000_000
    while (System.nanoTime() < until) {
        val at = MouseInfo.getPointerInfo()?.location
        if (at != null && abs(at.x - x) <= slack && abs(at.y - y) <= slack) return
        Thread.sleep(10)
    }
}

/**
 * KWin's `org_kde_kwin_fake_input` (version 4) over libwayland-client, its own connection to the session's compositor.
 * Each request is followed by a roundtrip, so KWin has handled it (and sent the window its events) when the command
 * answers. Positions are [scale]d from physical to KWin's logical pixels.
 */
private class FakeInput(private val scale: Double) : Input {
    private val linker = Linker.nativeLinker()
    private val arena = Arena.global()
    private val wayland = SymbolLookup.libraryLookup("libwayland-client.so.0", arena)
    private fun fn(name: String, descriptor: FunctionDescriptor) = linker.downcallHandle(wayland.find(name).orElseThrow(), descriptor)
    private val connect = fn("wl_display_connect", FunctionDescriptor.of(ADDRESS, ADDRESS))
    private val marshal = fn("wl_proxy_marshal_array_flags", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS))
    private val addListener = fn("wl_proxy_add_listener", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS))
    private val roundtrip = fn("wl_display_roundtrip", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    private val proxyVersion = fn("wl_proxy_get_version", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    private val display = (connect.invokeExact(MemorySegment.NULL) as MemorySegment)
        .also { check(it.address() != 0L) { "no Wayland display (WAYLAND_DISPLAY=${System.getenv("WAYLAND_DISPLAY")})" } }
    private var globalName = -1
    private var globalVersion = 0
    private val fakeInput: MemorySegment

    init {
        val registry = request(
            display, WL_DISPLAY_GET_REGISTRY, wayland.find("wl_registry_interface").orElseThrow(),
            proxyVersion.invokeExact(display) as Int, MemorySegment.NULL,
        )
        val onGlobal = MethodHandles.lookup().findVirtual(
            FakeInput::class.java, "onGlobal",
            MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java, Int::class.java, MemorySegment::class.java, Int::class.java),
        ).bindTo(this)
        val onGlobalRemove = MethodHandles.empty(MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java, Int::class.java))
        val listener = arena.allocate(ADDRESS, 2)
        listener.setAtIndex(ADDRESS, 0, linker.upcallStub(onGlobal, FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT), arena))
        listener.setAtIndex(ADDRESS, 1, linker.upcallStub(onGlobalRemove, FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT), arena))
        addListener.invokeExact(registry, listener, MemorySegment.NULL) as Int
        sync()
        val exe = ProcessHandle.current().info().command().orElse("this executable")
        check(globalName >= 0) {
            "KWin offers no $INTERFACE to $exe: it needs an application entry (.desktop) with Exec=$exe and X-KDE-Wayland-Interfaces=$INTERFACE in KDE's service cache (kbuildsycoca6)"
        }
        check(globalVersion >= VERSION) { "KWin's $INTERFACE is version $globalVersion, older than $VERSION (keyboard_key)" }
        fakeInput = request(registry, WL_REGISTRY_BIND, interfaceTable(), VERSION, globalName, arena.allocateFrom(INTERFACE), VERSION, MemorySegment.NULL)
        send(AUTHENTICATE, arena.allocateFrom("Tortuga test harness"), arena.allocateFrom("input for the app under test"))
    }

    @Suppress("unused") // wl_registry.global, through its upcall stub
    private fun onGlobal(data: MemorySegment, registry: MemorySegment, name: Int, iface: MemorySegment, version: Int) {
        if (iface.reinterpret(Long.MAX_VALUE).getString(0) == INTERFACE) {
            globalName = name
            globalVersion = version
        }
    }

    override fun move(x: Int, y: Int) = send(POINTER_MOTION_ABSOLUTE, fixed(x / scale), fixed(y / scale))
    override fun button(button: Button, down: Boolean) = send(BUTTON, button.code, if (down) 1 else 0)

    /**
     * An axis event a notch ([NOTCH]), each followed by a zero one, which KWin passes on as `axis_stop`: JetBrains
     * Runtime then drops the remainder it carries over (0.002 a notch), which would turn the next notch the other way
     * into a smaller one.
     */
    override fun wheel(notches: Int) = repeat(abs(notches)) {
        send(AXIS, AXIS_VERTICAL, if (notches < 0) -NOTCH else NOTCH)
        send(AXIS, AXIS_VERTICAL, 0)
    }
    override fun key(code: Int, down: Boolean) =
        send(KEYBOARD_KEY, EVDEV[code] ?: throw IllegalArgumentException("no Linux key code for ${KeyEvent.getKeyText(code)}"), if (down) 1 else 0)

    override fun keysym(keysym: String) {
        val code = KEYSYMS[keysym] ?: throw IllegalArgumentException("no Linux key code for X keysym '$keysym'")
        for (down in intArrayOf(1, 0)) {
            send(KEYBOARD_KEY, code, down)
            Thread.sleep(40)
        }
    }

    /** A request on the fake input object, handled by KWin when this returns. */
    private fun send(opcode: Int, vararg args: Any) {
        request(fakeInput, opcode, MemorySegment.NULL, VERSION, *args)
        sync()
    }

    /** `wl_proxy_marshal_array_flags`: [args] as `wl_argument`s (an Int, or a MemorySegment for a string or new id). */
    private fun request(proxy: MemorySegment, opcode: Int, iface: MemorySegment, version: Int, vararg args: Any): MemorySegment =
        Arena.ofConfined().use { call ->
            val array = call.allocate(JAVA_LONG, maxOf(1, args.size).toLong())
            args.forEachIndexed { i, arg ->
                when (arg) {
                    is Int -> array.set(JAVA_INT, i * 8L, arg)
                    is MemorySegment -> array.setAtIndex(ADDRESS, i.toLong(), arg)
                    else -> throw IllegalArgumentException("wl_argument $arg")
                }
            }
            marshal.invokeExact(proxy, opcode, iface, version, 0, array) as MemorySegment
        }

    private fun sync() {
        val dispatched = roundtrip.invokeExact(display) as Int
        check(dispatched >= 0) { "the Wayland connection to KWin failed" }
    }

    /** The protocol's `wl_interface`, up to [VERSION]: libwayland checks each request's arguments against it. */
    private fun interfaceTable(): MemorySegment {
        val requests = listOf(
            "authenticate" to "ss", "pointer_motion" to "ff", "button" to "uu", "axis" to "uf",
            "touch_down" to "2uff", "touch_motion" to "2uff", "touch_up" to "2u", "touch_cancel" to "2", "touch_frame" to "2",
            "pointer_motion_absolute" to "3ff", "keyboard_key" to "4uu",
        )
        // No request takes an object, so every argument's type is null.
        val types = arena.allocate(ADDRESS, 3)
        val messages = arena.allocate(ADDRESS, 3L * requests.size)
        requests.forEachIndexed { i, (name, signature) ->
            messages.setAtIndex(ADDRESS, 3L * i, arena.allocateFrom(name))
            messages.setAtIndex(ADDRESS, 3L * i + 1, arena.allocateFrom(signature))
            messages.setAtIndex(ADDRESS, 3L * i + 2, types)
        }
        // struct wl_interface { const char *name; int version; int method_count; const struct wl_message *methods;
        // int event_count; const struct wl_message *events; }
        return arena.allocate(40, 8).apply {
            set(ADDRESS, 0, arena.allocateFrom(INTERFACE))
            set(JAVA_INT, 8, VERSION)
            set(JAVA_INT, 12, requests.size)
            set(ADDRESS, 16, messages)
            set(JAVA_INT, 24, 0)
            set(ADDRESS, 32, MemorySegment.NULL)
        }
    }

    private companion object {
        const val INTERFACE = "org_kde_kwin_fake_input"
        const val VERSION = 4
        const val WL_DISPLAY_GET_REGISTRY = 1
        const val WL_REGISTRY_BIND = 0
        const val AUTHENTICATE = 0
        const val BUTTON = 2
        const val AXIS = 3
        const val POINTER_MOTION_ABSOLUTE = 9
        const val KEYBOARD_KEY = 10
        const val AXIS_VERTICAL = 0

        /**
         * A notch, in wl_fixed (1/256). A real wheel's notch reaches the window with a wheel step (axis_value120), which
         * JetBrains Runtime 25 turns into a rotation of 1 at a scroll amount of 3; KWin passes a fake axis on without
         * one, which it reads as smooth scrolling, a scroll amount of 1 at 0.28 rotations a unit. So a notch is three
         * rotations: 3 × 915/256 units, 3.002 rotations (one rotation is 915/256 units, 1.0008, which AWT and Compose
         * take as whole within 0.001), as far as a real notch scrolls.
         */
        const val NOTCH = 3 * 915

        fun fixed(value: Double) = (value * 256).roundToInt()
    }
}

/** AWT key codes to Linux input event codes (`KEY_*`), the keys a US layout has. */
private val EVDEV: Map<Int, Int> = buildMap {
    fun row(letters: String, first: Int) = letters.forEachIndexed { i, c -> put(KeyEvent.VK_A + (c - 'A'), first + i) }
    row("QWERTYUIOP", 16)
    row("ASDFGHJKL", 30)
    row("ZXCVBNM", 44)
    "1234567890".forEachIndexed { i, c -> put(KeyEvent.VK_0 + (c - '0'), 2 + i) }
    (0 until 10).forEach { put(KeyEvent.VK_F1 + it, 59 + it) }
    put(KeyEvent.VK_F11, 87)
    put(KeyEvent.VK_F12, 88)
    put(KeyEvent.VK_ESCAPE, 1)
    put(KeyEvent.VK_MINUS, 12)
    put(KeyEvent.VK_EQUALS, 13)
    put(KeyEvent.VK_BACK_SPACE, 14)
    put(KeyEvent.VK_TAB, 15)
    put(KeyEvent.VK_OPEN_BRACKET, 26)
    put(KeyEvent.VK_CLOSE_BRACKET, 27)
    put(KeyEvent.VK_ENTER, 28)
    put(KeyEvent.VK_CONTROL, 29)
    put(KeyEvent.VK_SEMICOLON, 39)
    put(KeyEvent.VK_QUOTE, 40)
    put(KeyEvent.VK_BACK_QUOTE, 41)
    put(KeyEvent.VK_SHIFT, 42)
    put(KeyEvent.VK_BACK_SLASH, 43)
    put(KeyEvent.VK_COMMA, 51)
    put(KeyEvent.VK_PERIOD, 52)
    put(KeyEvent.VK_SLASH, 53)
    put(KeyEvent.VK_ALT, 56)
    put(KeyEvent.VK_SPACE, 57)
    put(KeyEvent.VK_CAPS_LOCK, 58)
    put(KeyEvent.VK_HOME, 102)
    put(KeyEvent.VK_UP, 103)
    put(KeyEvent.VK_PAGE_UP, 104)
    put(KeyEvent.VK_LEFT, 105)
    put(KeyEvent.VK_RIGHT, 106)
    put(KeyEvent.VK_END, 107)
    put(KeyEvent.VK_DOWN, 108)
    put(KeyEvent.VK_PAGE_DOWN, 109)
    put(KeyEvent.VK_INSERT, 110)
    put(KeyEvent.VK_DELETE, 111)
    put(KeyEvent.VK_META, 125)
    put(KeyEvent.VK_WINDOWS, 125)
    put(KeyEvent.VK_CONTEXT_MENU, 127)
}

/** X keysym names to Linux input event codes, for `xkey`: KEY_COMPOSE is the key XKB names Menu. */
private val KEYSYMS = mapOf("Menu" to 127)

private fun keyCode(name: String): Int =
    runCatching { KeyEvent::class.java.getField("VK_${name.uppercase()}").getInt(null) }
        .getOrElse { throw IllegalArgumentException("unknown key '$name'") }

/** Presses [codes] in order and releases them in reverse. */
private fun chord(input: Input, codes: List<Int>) {
    codes.forEach { input.key(it, true); Thread.sleep(30) }
    codes.asReversed().forEach { input.key(it, false); Thread.sleep(30) }
}

private fun typeChar(input: Input, c: Char) {
    val (code, shift) = US_KEYS[c] ?: when (c) {
        in 'a'..'z' -> (KeyEvent.VK_A + (c - 'a')) to false
        in 'A'..'Z' -> (KeyEvent.VK_A + (c - 'A')) to true
        in '0'..'9' -> (KeyEvent.VK_0 + (c - '0')) to false
        else -> throw IllegalArgumentException("can't type '$c'")
    }
    chord(input, if (shift) listOf(KeyEvent.VK_SHIFT, code) else listOf(code))
    Thread.sleep(12)
}

/** Printable ASCII other than letters and digits on a US layout: the key and whether it needs Shift. */
private val US_KEYS: Map<Char, Pair<Int, Boolean>> = buildMap {
    fun plain(chars: String, vararg codes: Int) = chars.forEachIndexed { i, c -> put(c, codes[i] to false) }
    fun shifted(chars: String, vararg codes: Int) = chars.forEachIndexed { i, c -> put(c, codes[i] to true) }
    plain(
        " -=[]\\;',./`",
        KeyEvent.VK_SPACE, KeyEvent.VK_MINUS, KeyEvent.VK_EQUALS, KeyEvent.VK_OPEN_BRACKET, KeyEvent.VK_CLOSE_BRACKET,
        KeyEvent.VK_BACK_SLASH, KeyEvent.VK_SEMICOLON, KeyEvent.VK_QUOTE, KeyEvent.VK_COMMA, KeyEvent.VK_PERIOD,
        KeyEvent.VK_SLASH, KeyEvent.VK_BACK_QUOTE,
    )
    shifted(
        "_+{}|:\"<>?~!@#$%^&*()",
        KeyEvent.VK_MINUS, KeyEvent.VK_EQUALS, KeyEvent.VK_OPEN_BRACKET, KeyEvent.VK_CLOSE_BRACKET, KeyEvent.VK_BACK_SLASH,
        KeyEvent.VK_SEMICOLON, KeyEvent.VK_QUOTE, KeyEvent.VK_COMMA, KeyEvent.VK_PERIOD, KeyEvent.VK_SLASH,
        KeyEvent.VK_BACK_QUOTE, KeyEvent.VK_1, KeyEvent.VK_2, KeyEvent.VK_3, KeyEvent.VK_4, KeyEvent.VK_5, KeyEvent.VK_6,
        KeyEvent.VK_7, KeyEvent.VK_8, KeyEvent.VK_9, KeyEvent.VK_0,
    )
}
