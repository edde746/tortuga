package com.edde746.tortuga.desktop.linux

import com.edde746.tortuga.log.Log
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import kotlin.math.roundToInt

/**
 * The session's outputs (each one's current mode, and its logical size from xdg-output), read on a Wayland connection of
 * its own before the window opens, for the window's first size: a Wayland client never learns where the compositor will
 * place it, and KWin maps a window larger than its output as it is.
 */
internal object WaylandOutputs {
    private const val TAG = "WaylandOutputs"

    /** What the output's height loses to the window's title bar and a panel: room the content never gets. */
    private const val CHROME_HEIGHT = 80

    /** xdg-output's manager, which nearly every compositor has (KWin, Mutter, wlroots', Hyprland). */
    private const val XDG_OUTPUT_MANAGER = "zxdg_output_manager_v1"

    /** An output's size in the compositor's logical pixels, turned as it is, and its pixels per logical one. */
    class Output(val width: Int, val height: Int, val scale: Float)

    /** What the compositor announces of an output. */
    class Announced {
        /** `wl_output`'s: the current mode in pixels before [transform], and the scale, rounded up to a whole number. */
        var width = 0
        var height = 0
        var scale = 1
        var transform = 0

        /**
         * xdg-output's logical size, turned and at the real scale; 0 where the compositor has no xdg-output. GNOME
         * without fractional scaling can lay its screens out in pixels: it then sends the whole mode here, whatever
         * the [scale], and only whole scales exist.
         */
        var logicalWidth = 0
        var logicalHeight = 0

        /**
         * The output; null without a mode. Its logical size is xdg-output's, as [scale] can't say 1.25 or 1.5: a
         * compositor sends 2 for both. Without xdg-output, or where it sends the mode of a scaled output, the mode
         * over [scale].
         */
        fun output(): Output? {
            if (width <= 0 || height <= 0) return null
            val turned = transform % 2 == 1
            val across = if (turned) height else width
            val down = if (turned) width else height
            val whole = scale.coerceAtLeast(1)
            if (logicalWidth > 0 && logicalHeight > 0 && (logicalWidth != across || whole == 1)) {
                return Output(logicalWidth, logicalHeight, across.toFloat() / logicalWidth)
            }
            return Output(across / whole, down / whole, whole.toFloat())
        }
    }

    /**
     * A content area of [widthDp]×[heightDp] at [pixelsPerDp] (the output's scale when null) in the window's dp (the
     * compositor's logical pixels), scaled down to fit the smallest output with the room for its title bar and a panel,
     * so it fits whichever output the compositor opens it on. As asked when no output can be read.
     */
    fun fit(widthDp: Int, heightDp: Int, pixelsPerDp: Float?, outputs: List<Output> = outputs()): Pair<Int, Int> {
        val output = outputs.minByOrNull { it.width.toLong() * it.height } ?: return widthDp to heightDp
        val logicalPerDp = pixelsPerDp?.let { it / output.scale } ?: 1f
        val width = widthDp * logicalPerDp
        val height = heightDp * logicalPerDp
        val fit = minOf(1f, output.width / width, (output.height - CHROME_HEIGHT) / height)
        return (width * fit).roundToInt() to (height * fit).roundToInt()
    }

    /** The outputs the compositor announces; none when they can't be read (logged). */
    fun outputs(): List<Output> = try {
        read()
    } catch (e: Throwable) {
        Log.w(TAG, e) { "the outputs couldn't be read: the window opens at the size asked for" }
        emptyList()
    }

    private fun read(): List<Output> {
        val display = Wl.connect.invokeWithArguments(MemorySegment.NULL) as MemorySegment
        check(display.address() != 0L) { "no Wayland display" }
        try {
            // wl_display.get_registry (opcode 1)
            val registry = Arena.ofConfined().use { a -> Wl.marshalArray(display, 1, Wl.core("wl_registry"), 1, a, MemorySegment.NULL) }
            val seen = Listeners.Seen()
            Listeners.registries[registry.address()] = seen
            try {
                check(Wl.addListener.invokeWithArguments(registry, Listeners.registry, MemorySegment.NULL) as Int == 0) { "wl_proxy_add_listener failed" }
                check(Wl.roundtrip.invokeWithArguments(display) as Int >= 0) { "the Wayland connection failed" }
                val outputs = seen.outputs.map { (name, version) ->
                    val bound = minOf(version, 2)
                    // wl_registry.bind (opcode 0): name, interface, version, new_id
                    val output = Arena.ofConfined().use { a ->
                        Wl.marshalArray(registry, 0, Wl.core("wl_output"), bound, a, name, a.allocateFrom("wl_output"), bound, MemorySegment.NULL)
                    }
                    Listeners.outputs[output.address()] = Announced()
                    check(Wl.addListener.invokeWithArguments(output, Listeners.output, MemorySegment.NULL) as Int == 0) { "wl_proxy_add_listener failed" }
                    output
                }
                val xdgOutputs = seen.xdgOutputManager?.let { name -> xdgOutputs(registry, name, outputs) }.orEmpty()
                // The outputs' events (geometry, mode, scale, logical_size, done) come with the next roundtrip.
                check(Wl.roundtrip.invokeWithArguments(display) as Int >= 0) { "the Wayland connection failed" }
                for (xdgOutput in xdgOutputs) {
                    Listeners.outputs.remove(xdgOutput.address())
                    Wl.proxyDestroy.invokeWithArguments(xdgOutput)
                }
                return outputs.mapNotNull { output ->
                    val announced = Listeners.outputs.remove(output.address())
                    Wl.proxyDestroy.invokeWithArguments(output)
                    announced?.output()
                }
            } finally {
                Listeners.registries.remove(registry.address())
                Wl.proxyDestroy.invokeWithArguments(registry)
            }
        } finally {
            Wl.disconnect.invokeWithArguments(display)
        }
    }

    /** The xdg-output of each of [outputs] from the manager [name], its events told to the output's [Announced]. */
    private fun xdgOutputs(registry: MemorySegment, name: Int, outputs: List<MemorySegment>): List<MemorySegment> = Arena.ofConfined().use { a ->
        // wl_registry.bind (opcode 0): name, interface, version, new_id
        val manager = Wl.marshalArray(registry, 0, XdgOutput.manager, 1, a, name, a.allocateFrom(XDG_OUTPUT_MANAGER), 1, MemorySegment.NULL)
        val made = outputs.map { output ->
            // zxdg_output_manager_v1.get_xdg_output (opcode 1): new_id, wl_output
            val xdgOutput = Wl.marshalArray(manager, 1, XdgOutput.output, 1, a, MemorySegment.NULL, output)
            Listeners.outputs[xdgOutput.address()] = Listeners.outputs.getValue(output.address())
            check(Wl.addListener.invokeWithArguments(xdgOutput, Listeners.xdgOutput, MemorySegment.NULL) as Int == 0) { "wl_proxy_add_listener failed" }
            xdgOutput
        }
        Wl.proxyDestroy.invokeWithArguments(manager)
        made
    }

    /** xdg-output's interfaces, version 1 (xdg-output-unstable-v1.xml). */
    private object XdgOutput {
        val manager: MemorySegment = WaylandInterface.allocate()
        val output: MemorySegment = WaylandInterface.allocate()

        init {
            val destroy = WaylandInterface.Message("destroy", "", emptyList())
            WaylandInterface.define(
                manager, XDG_OUTPUT_MANAGER,
                requests = listOf(destroy, WaylandInterface.Message("get_xdg_output", "no", listOf(output, Wl.core("wl_output")))),
            )
            WaylandInterface.define(
                output, "zxdg_output_v1",
                requests = listOf(destroy),
                events = listOf(
                    WaylandInterface.Message("logical_position", "ii", listOf(null, null)),
                    WaylandInterface.Message("logical_size", "ii", listOf(null, null)),
                    WaylandInterface.Message("done", "", emptyList()),
                ),
            )
        }
    }

    /** The registry's and the outputs' events, by their proxy, while [read] waits for them. */
    private object Listeners {
        class Seen {
            /** Each output's global name and version. */
            val outputs = mutableListOf<Pair<Int, Int>>()

            /** xdg-output's manager's global name; null where the compositor has none. */
            var xdgOutputManager: Int? = null
        }

        val registries = java.util.concurrent.ConcurrentHashMap<Long, Seen>()

        /** By the output's proxy and by its xdg-output's. */
        val outputs = java.util.concurrent.ConcurrentHashMap<Long, Announced>()

        /** `wl_output.mode`'s flag of the output's current mode. */
        private const val MODE_CURRENT = 0x1

        @JvmStatic
        @Suppress("unused") // the upcall's target
        fun global(data: MemorySegment, registry: MemorySegment, name: Int, iface: MemorySegment, version: Int) {
            try {
                val seen = registries[registry.address()] ?: return
                when (iface.reinterpret(Long.MAX_VALUE).getString(0)) {
                    "wl_output" -> seen.outputs += name to version
                    XDG_OUTPUT_MANAGER -> seen.xdgOutputManager = name
                }
            } catch (_: Throwable) {
                // Nothing crosses into libwayland.
            }
        }

        @JvmStatic
        @Suppress("unused") // the upcall's target
        fun globalRemove(data: MemorySegment, registry: MemorySegment, name: Int) = Unit

        @JvmStatic
        @Suppress("unused") // the upcall's target
        fun geometry(
            data: MemorySegment, output: MemorySegment, x: Int, y: Int, physicalWidth: Int, physicalHeight: Int, subpixel: Int,
            make: MemorySegment, model: MemorySegment, transform: Int,
        ) {
            outputs[output.address()]?.transform = transform
        }

        @JvmStatic
        @Suppress("unused") // the upcall's target
        fun mode(data: MemorySegment, output: MemorySegment, flags: Int, width: Int, height: Int, refresh: Int) {
            if (flags and MODE_CURRENT == 0) return
            outputs[output.address()]?.let {
                it.width = width
                it.height = height
            }
        }

        @JvmStatic
        @Suppress("unused") // the upcall's target
        fun done(data: MemorySegment, output: MemorySegment) = Unit

        @JvmStatic
        @Suppress("unused") // the upcall's target
        fun scale(data: MemorySegment, output: MemorySegment, factor: Int) {
            outputs[output.address()]?.scale = factor
        }

        @JvmStatic
        @Suppress("unused") // the upcall's target
        fun logicalPosition(data: MemorySegment, xdgOutput: MemorySegment, x: Int, y: Int) = Unit

        @JvmStatic
        @Suppress("unused") // the upcall's target
        fun logicalSize(data: MemorySegment, xdgOutput: MemorySegment, width: Int, height: Int) {
            outputs[xdgOutput.address()]?.let {
                it.logicalWidth = width
                it.logicalHeight = height
            }
        }

        /** `struct wl_registry_listener`: global, global_remove. */
        val registry: MemorySegment = table(
            "global" to FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT),
            "globalRemove" to FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT),
        )

        /** `struct wl_output_listener` up to version 2: geometry, mode, done, scale. */
        val output: MemorySegment = table(
            "geometry" to FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT),
            "mode" to FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT),
            "done" to FunctionDescriptor.ofVoid(ADDRESS, ADDRESS),
            "scale" to FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT),
        )

        /** `struct zxdg_output_v1_listener` of version 1: logical_position, logical_size, done. */
        val xdgOutput: MemorySegment = table(
            "logicalPosition" to FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT),
            "logicalSize" to FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT),
            "done" to FunctionDescriptor.ofVoid(ADDRESS, ADDRESS),
        )

        /** A listener struct of upcall stubs to this object's functions of these names. */
        private fun table(vararg functions: Pair<String, FunctionDescriptor>): MemorySegment {
            val lookup = MethodHandles.lookup()
            val table = Arena.global().allocate(8L * functions.size, 8)
            functions.forEachIndexed { i, (name, descriptor) ->
                val type = MethodType.methodType(Void.TYPE, descriptor.argumentLayouts().map { if (it == JAVA_INT) Int::class.java else MemorySegment::class.java })
                val stub = Linker.nativeLinker().upcallStub(lookup.findStatic(Listeners::class.java, name, type), descriptor, Arena.global())
                table.set(ADDRESS, 8L * i, stub)
            }
            return table
        }
    }

    /** libwayland-client's calls [read] makes. */
    private object Wl {
        private val lib = SymbolLookup.libraryLookup("libwayland-client.so.0", Arena.global())
        private val linker = Linker.nativeLinker()

        private fun fn(name: String, descriptor: FunctionDescriptor): MethodHandle = linker.downcallHandle(lib.findOrThrow(name), descriptor)

        val connect = fn("wl_display_connect", FunctionDescriptor.of(ADDRESS, ADDRESS))
        val disconnect = fn("wl_display_disconnect", FunctionDescriptor.ofVoid(ADDRESS))
        val roundtrip = fn("wl_display_roundtrip", FunctionDescriptor.of(JAVA_INT, ADDRESS))
        val proxyDestroy = fn("wl_proxy_destroy", FunctionDescriptor.ofVoid(ADDRESS))
        val addListener = fn("wl_proxy_add_listener", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS))
        private val marshalArrayFlags = fn(
            "wl_proxy_marshal_array_flags",
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS),
        )

        /** The interface libwayland-client defines (`wl_registry_interface`, `wl_output_interface`). */
        fun core(name: String): MemorySegment = lib.findOrThrow("${name}_interface")

        /** Request [opcode] of [proxy] with [args] as a `wl_argument` array (Int for `i`/`u`, MemorySegment for the rest). */
        fun marshalArray(proxy: MemorySegment, opcode: Int, iface: MemorySegment, version: Int, a: Arena, vararg args: Any): MemorySegment {
            val array = a.allocate(8L * maxOf(1, args.size), 8)
            args.forEachIndexed { i, v ->
                when (v) {
                    is Int -> array.set(JAVA_INT, 8L * i, v)
                    is MemorySegment -> array.set(ADDRESS, 8L * i, v)
                    else -> error("no wl_argument for ${v::class}")
                }
            }
            val made = marshalArrayFlags.invokeWithArguments(proxy, opcode, iface, version, 0, array) as MemorySegment
            check(made.address() != 0L) { "request $opcode made no object" }
            return made
        }
    }
}
