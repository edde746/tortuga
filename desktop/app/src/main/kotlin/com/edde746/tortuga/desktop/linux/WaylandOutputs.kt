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
 * The session's outputs (`wl_output`: each one's current mode and scale), read on a Wayland connection of its own
 * before the window opens, for the window's first size: a Wayland client never learns where the compositor will place
 * it, and KWin maps a window larger than its output as it is.
 */
internal object WaylandOutputs {
    private const val TAG = "WaylandOutputs"

    /** What the output's height loses to the window's title bar and a panel: room the content never gets. */
    private const val CHROME_HEIGHT = 80

    /** An output's size in the compositor's logical pixels: its current mode over its scale, turned as it is. */
    class Output(val width: Int, val height: Int, val scale: Int)

    /**
     * A content area of [widthDp]×[heightDp] at [pixelsPerDp] (the output's scale when null) in the window's dp (the
     * compositor's logical pixels), scaled down to fit the smallest output with the room for its title bar and a panel,
     * so it fits whichever output the compositor opens it on. As asked when no output can be read.
     */
    fun fit(widthDp: Int, heightDp: Int, pixelsPerDp: Float?): Pair<Int, Int> {
        val output = outputs().minByOrNull { it.width.toLong() * it.height } ?: return widthDp to heightDp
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
                    Listeners.outputs[output.address()] = Listeners.Mode()
                    check(Wl.addListener.invokeWithArguments(output, Listeners.output, MemorySegment.NULL) as Int == 0) { "wl_proxy_add_listener failed" }
                    output
                }
                // The outputs' events (geometry, mode, scale, done) come with the next roundtrip.
                check(Wl.roundtrip.invokeWithArguments(display) as Int >= 0) { "the Wayland connection failed" }
                return outputs.mapNotNull { output ->
                    val mode = Listeners.outputs.remove(output.address())
                    Wl.proxyDestroy.invokeWithArguments(output)
                    mode?.takeIf { it.width > 0 && it.height > 0 }?.let {
                        val turned = it.transform % 2 == 1
                        val scale = it.scale.coerceAtLeast(1)
                        Output((if (turned) it.height else it.width) / scale, (if (turned) it.width else it.height) / scale, scale)
                    }
                }
            } finally {
                Listeners.registries.remove(registry.address())
                Wl.proxyDestroy.invokeWithArguments(registry)
            }
        } finally {
            Wl.disconnect.invokeWithArguments(display)
        }
    }

    /** The registry's and the outputs' events, by their proxy, while [read] waits for them. */
    private object Listeners {
        class Seen {
            /** Each output's global name and version. */
            val outputs = mutableListOf<Pair<Int, Int>>()
        }

        class Mode {
            var width = 0
            var height = 0
            var scale = 1
            var transform = 0
        }

        val registries = java.util.concurrent.ConcurrentHashMap<Long, Seen>()
        val outputs = java.util.concurrent.ConcurrentHashMap<Long, Mode>()

        /** `wl_output.mode`'s flag of the output's current mode. */
        private const val MODE_CURRENT = 0x1

        @JvmStatic
        @Suppress("unused") // the upcall's target
        fun global(data: MemorySegment, registry: MemorySegment, name: Int, iface: MemorySegment, version: Int) {
            try {
                if (iface.reinterpret(Long.MAX_VALUE).getString(0) == "wl_output") registries[registry.address()]?.outputs?.add(name to version)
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
