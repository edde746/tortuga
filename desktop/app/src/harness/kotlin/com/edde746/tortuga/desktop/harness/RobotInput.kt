package com.edde746.tortuga.desktop.harness

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.system.exitProcess

/**
 * Harness only (Linux test runs): real mouse and keyboard input into the KDE Plasma Wayland session, one command per
 * line on stdin, each answered `ok` or `error <reason>` on stdout once done.
 *
 *     tortuga-input -Dtortuga.input.scale=<the output's scale> @harness.args com.edde746.tortuga.desktop.harness.RobotInputKt
 *
 * Through KWin's fake input protocol (`org_kde_kwin_fake_input`), which KWin feeds through its own input handling as it
 * does a device's, so the events reach the window under the pointer or with the keyboard focus as a user's do. KWin
 * offers fake input only to an executable that an application entry (`.desktop` file) names in `Exec` with
 * `X-KDE-Wayland-Interfaces=org_kde_kwin_fake_input`: the harness starts this program from such an executable
 * (`tortuga-input`, a copy of `java`). Screen coordinates are physical pixels, the pixels the app's report uses; KWin's
 * are logical pixels, the physical ones over the output's scale. KWin 6.4 takes fake key presses as its shortcuts too
 * (Alt+F4 closes the window); KWin 6.3 doesn't (Alt+F4 reaches the window as keys and closes nothing).
 *
 * Commands (keys by name, [KEYS]: a letter, a digit, F1 to F12, or ENTER, ESCAPE, CONTROL, CONTEXT_MENU and the other
 * names of the keys a US layout has; a chord joins them with `+`):
 * - `move X Y`
 * - `click X Y [left|right|middle]`, `double X Y`
 * - `press X Y` / `release X Y` (the left button, for a drag)
 * - `wheel X Y NOTCHES [KEY]` (positive scrolls down), with KEY held, e.g. `SHIFT` (sideways)
 * - `key NAME[+NAME...]`, e.g. `key ENTER`, `key CONTROL+A`, `key CONTEXT_MENU`
 * - `type TEXT`: US-layout key presses for printable ASCII (the test host's layout)
 */
fun main() {
    val input = runCatching {
        FakeInput(requireNotNull(System.getProperty("tortuga.input.scale")?.toDoubleOrNull()) { "-Dtortuga.input.scale=<scale> missing" })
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

/** A mouse button: its Linux input event code (`BTN_*`). */
private enum class Button(val code: Int) {
    LEFT(0x110),
    MIDDLE(0x112),
    RIGHT(0x111),
}

private fun run(input: FakeInput, line: String) {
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
        "type" -> rest.forEach { typeChar(input, it) }
        else -> throw IllegalArgumentException("unknown command '$command'")
    }
}

private fun button(name: String) =
    Button.entries.find { it.name.equals(name, ignoreCase = true) } ?: throw IllegalArgumentException("unknown button '$name'")

private fun click(input: FakeInput, button: Button) {
    input.button(button, true)
    Thread.sleep(40)
    input.button(button, false)
}

/**
 * KWin's `org_kde_kwin_fake_input` (version 4) over libwayland-client, its own connection to the session's compositor.
 * Each request is followed by a roundtrip, so KWin has handled it (and sent the window its events) when the command
 * answers. Positions are [scale]d from physical to KWin's logical pixels.
 */
private class FakeInput(private val scale: Double) {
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

    fun move(x: Int, y: Int) = send(POINTER_MOTION_ABSOLUTE, fixed(x / scale), fixed(y / scale))
    fun button(button: Button, down: Boolean) = send(BUTTON, button.code, if (down) 1 else 0)

    /**
     * [notches] wheel steps, positive down: an axis event of a notch ([NOTCH]) each, followed by a zero one, which KWin
     * passes on as `axis_stop`, as a wheel's notch ends.
     */
    fun wheel(notches: Int) = repeat(abs(notches)) {
        send(AXIS, AXIS_VERTICAL, if (notches < 0) -NOTCH else NOTCH)
        send(AXIS, AXIS_VERTICAL, 0)
    }

    /** The key of Linux input event code [code] (`KEY_*`) down or up. */
    fun key(code: Int, down: Boolean) = send(KEYBOARD_KEY, code, if (down) 1 else 0)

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
         * A notch, in wl_fixed (1/256): 15 units. KWin passes a fake axis on without a wheel step (axis_value120), and
         * compose-dcomp takes a bare axis as notches of 15 units each, as libinput reports a wheel's.
         */
        const val NOTCH = 15 * 256

        fun fixed(value: Double) = (value * 256).roundToInt()
    }
}

/**
 * Key names to Linux input event codes (`KEY_*`): the keys a US layout has, by the names `java.awt.event.KeyEvent`'s
 * `VK_*` constants have them without the prefix (the harness's scripts send those), and MENU for CONTEXT_MENU.
 */
private val KEYS: Map<String, Int> = buildMap {
    fun row(letters: String, first: Int) = letters.forEachIndexed { i, c -> put(c.toString(), first + i) }
    row("QWERTYUIOP", 16)
    row("ASDFGHJKL", 30)
    row("ZXCVBNM", 44)
    "1234567890".forEachIndexed { i, c -> put(c.toString(), 2 + i) }
    (0 until 10).forEach { put("F${it + 1}", 59 + it) }
    put("F11", 87)
    put("F12", 88)
    put("ESCAPE", 1)
    put("MINUS", 12)
    put("EQUALS", 13)
    put("BACK_SPACE", 14)
    put("TAB", 15)
    put("OPEN_BRACKET", 26)
    put("CLOSE_BRACKET", 27)
    put("ENTER", 28)
    put("CONTROL", 29)
    put("SEMICOLON", 39)
    put("QUOTE", 40)
    put("BACK_QUOTE", 41)
    put("SHIFT", 42)
    put("BACK_SLASH", 43)
    put("COMMA", 51)
    put("PERIOD", 52)
    put("SLASH", 53)
    put("ALT", 56)
    put("SPACE", 57)
    put("CAPS_LOCK", 58)
    put("HOME", 102)
    put("UP", 103)
    put("PAGE_UP", 104)
    put("LEFT", 105)
    put("RIGHT", 106)
    put("END", 107)
    put("DOWN", 108)
    put("PAGE_DOWN", 109)
    put("INSERT", 110)
    put("DELETE", 111)
    put("META", 125)
    put("WINDOWS", 125)
    // KEY_COMPOSE, the key XKB names Menu.
    put("CONTEXT_MENU", 127)
    put("MENU", 127)
}

private fun keyCode(name: String): Int = KEYS[name.uppercase()] ?: throw IllegalArgumentException("unknown key '$name'")

/** Presses [codes] in order and releases them in reverse. */
private fun chord(input: FakeInput, codes: List<Int>) {
    codes.forEach { input.key(it, true); Thread.sleep(30) }
    codes.asReversed().forEach { input.key(it, false); Thread.sleep(30) }
}

private fun typeChar(input: FakeInput, c: Char) {
    val (name, shift) = US_KEYS[c] ?: when (c) {
        in 'a'..'z' -> c.uppercase() to false
        in 'A'..'Z' -> c.toString() to true
        in '0'..'9' -> c.toString() to false
        else -> throw IllegalArgumentException("can't type '$c'")
    }
    chord(input, if (shift) listOf(keyCode("SHIFT"), keyCode(name)) else listOf(keyCode(name)))
    Thread.sleep(12)
}

/** Printable ASCII other than letters and digits on a US layout: the key's name and whether it needs Shift. */
private val US_KEYS: Map<Char, Pair<String, Boolean>> = buildMap {
    fun plain(chars: String, vararg names: String) = chars.forEachIndexed { i, c -> put(c, names[i] to false) }
    fun shifted(chars: String, vararg names: String) = chars.forEachIndexed { i, c -> put(c, names[i] to true) }
    plain(
        " -=[]\\;',./`",
        "SPACE", "MINUS", "EQUALS", "OPEN_BRACKET", "CLOSE_BRACKET", "BACK_SLASH", "SEMICOLON", "QUOTE", "COMMA", "PERIOD",
        "SLASH", "BACK_QUOTE",
    )
    shifted(
        "_+{}|:\"<>?~!@#$%^&*()",
        "MINUS", "EQUALS", "OPEN_BRACKET", "CLOSE_BRACKET", "BACK_SLASH", "SEMICOLON", "QUOTE", "COMMA", "PERIOD", "SLASH",
        "BACK_QUOTE", "1", "2", "3", "4", "5", "6", "7", "8", "9", "0",
    )
}
