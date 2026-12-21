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

/**
 * KWin's server-side title bar and frame of the window drawn in Breeze Dark's colour scheme, whatever the desktop's:
 * KDE's decoration palette (`org_kde_kwin_server_decoration_palette`), asked for the window's surface on its own
 * Wayland connection, where the compositor has it. KWin keeps the palette for the surface's lifetime, so it is asked
 * for once and the object stays with the connection. Elsewhere (GNOME, which has no such protocol) nothing.
 *
 * The requests go on an event queue of their own, so the window's queue never sees this protocol's objects; the
 * palette manager is bound only once the registry has announced it: a request the compositor doesn't know is a protocol
 * error, which would end the window's connection.
 */
internal object KdeDecorationPalette {
    private const val TAG = "KdePalette"

    /** KWin reads the file itself: a path on the host (a Flatpak's own /usr is not), where KDE installs Breeze's schemes. */
    private const val BREEZE_DARK = "/usr/share/color-schemes/BreezeDark.colors"

    private const val MANAGER = "org_kde_kwin_server_decoration_palette_manager"

    /**
     * Asks KWin to draw the decoration of [surface] (a `wl_surface*` on [display], a `wl_display*`) in Breeze Dark's
     * colours. On the thread that runs the window's connection, between its dispatches.
     */
    fun applyDark(display: Long, surface: Long) {
        try {
            if (!apply(MemorySegment.ofAddress(display), MemorySegment.ofAddress(surface))) {
                Log.i(TAG) { "the compositor has no decoration palette: the window keeps its own chrome" }
            }
        } catch (e: Throwable) {
            // libwayland-client missing or an older one: the window keeps the compositor's chrome.
            Log.w(TAG, e) { "the decoration palette couldn't be set" }
        }
    }

    private fun apply(display: MemorySegment, surface: MemorySegment): Boolean {
        val queue = Wl.createQueue.invokeWithArguments(display) as MemorySegment
        check(queue.address() != 0L) { "wl_display_create_queue failed" }
        val wrapper = Wl.createWrapper.invokeWithArguments(display) as MemorySegment
        check(wrapper.address() != 0L) { "wl_proxy_create_wrapper failed" }
        Wl.setQueue.invokeWithArguments(wrapper, queue)
        // wl_display.get_registry (opcode 1)
        val registry = Wl.marshal(wrapper, 1, Wl.core("wl_registry"), 1, MemorySegment.NULL)
        Wl.destroyWrapper.invokeWithArguments(wrapper)
        val announced = Registry.listen(registry)
        check(Wl.roundtripQueue.invokeWithArguments(display, queue) as Int >= 0) { "the Wayland connection failed" }
        val name = announced.manager
        Registry.forget(registry)
        if (name == null) {
            Wl.proxyDestroy.invokeWithArguments(registry)
            Wl.destroyQueue.invokeWithArguments(queue)
            return false
        }
        // wl_registry.bind (opcode 0): name, interface, version, new_id
        val manager = Arena.ofConfined().use { a ->
            Wl.marshalArray(registry, 0, Protocols.manager, 1, a, name, a.allocateFrom(MANAGER), 1, MemorySegment.NULL)
        }
        // The palette object stays for the surface's lifetime: releasing it puts the default palette back.
        val palette = Wl.marshal(manager, 0, Protocols.palette, 1, MemorySegment.NULL, surface)
        Arena.ofConfined().use { a -> Wl.marshalArray(palette, 0, MemorySegment.NULL, 1, a, a.allocateFrom(BREEZE_DARK)) }
        Wl.proxyDestroy.invokeWithArguments(manager)
        Wl.proxyDestroy.invokeWithArguments(registry)
        Wl.flush.invokeWithArguments(display)
        return true
    }

    /** The registry's `global` events while [apply] waits for them: the palette manager's name, if announced. */
    private object Registry {
        class Announced {
            @Volatile var manager: Int? = null
        }

        private val listening = HashMap<Long, Announced>()

        fun listen(registry: MemorySegment): Announced {
            val announced = Announced()
            synchronized(listening) { listening[registry.address()] = announced }
            check(Wl.addListener.invokeWithArguments(registry, listener, MemorySegment.NULL) as Int == 0) { "wl_proxy_add_listener failed" }
            return announced
        }

        fun forget(registry: MemorySegment) {
            synchronized(listening) { listening.remove(registry.address()) }
        }

        @JvmStatic
        @Suppress("unused") // the upcall's target
        fun global(data: MemorySegment, registry: MemorySegment, name: Int, iface: MemorySegment, version: Int) {
            try {
                if (iface.reinterpret(Long.MAX_VALUE).getString(0) == MANAGER) {
                    synchronized(listening) { listening[registry.address()] }?.manager = name
                }
            } catch (_: Throwable) {
                // Nothing crosses into libwayland.
            }
        }

        @JvmStatic
        @Suppress("unused") // the upcall's target
        fun globalRemove(data: MemorySegment, registry: MemorySegment, name: Int) = Unit

        /** `struct wl_registry_listener`: global, global_remove. */
        private val listener: MemorySegment = run {
            val lookup = MethodHandles.lookup()
            val global = Linker.nativeLinker().upcallStub(
                lookup.findStatic(
                    Registry::class.java, "global",
                    MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java, Int::class.java, MemorySegment::class.java, Int::class.java),
                ),
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT),
                Arena.global(),
            )
            val remove = Linker.nativeLinker().upcallStub(
                lookup.findStatic(
                    Registry::class.java, "globalRemove",
                    MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java, Int::class.java),
                ),
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT),
                Arena.global(),
            )
            Arena.global().allocate(16, 8).also {
                it.set(ADDRESS, 0, global)
                it.set(ADDRESS, 8, remove)
            }
        }
    }

    /** libwayland-client's calls [apply] makes. */
    private object Wl {
        private val lib = SymbolLookup.libraryLookup("libwayland-client.so.0", Arena.global())
        private val linker = Linker.nativeLinker()

        private fun fn(name: String, descriptor: FunctionDescriptor, vararg options: Linker.Option): MethodHandle =
            linker.downcallHandle(lib.findOrThrow(name), descriptor, *options)

        val createQueue = fn("wl_display_create_queue", FunctionDescriptor.of(ADDRESS, ADDRESS))
        val destroyQueue = fn("wl_event_queue_destroy", FunctionDescriptor.ofVoid(ADDRESS))
        val createWrapper = fn("wl_proxy_create_wrapper", FunctionDescriptor.of(ADDRESS, ADDRESS))
        val destroyWrapper = fn("wl_proxy_wrapper_destroy", FunctionDescriptor.ofVoid(ADDRESS))
        val setQueue = fn("wl_proxy_set_queue", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS))
        val roundtripQueue = fn("wl_display_roundtrip_queue", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
        val flush = fn("wl_display_flush", FunctionDescriptor.of(JAVA_INT, ADDRESS))
        val proxyDestroy = fn("wl_proxy_destroy", FunctionDescriptor.ofVoid(ADDRESS))
        val addListener = fn("wl_proxy_add_listener", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS))
        private val marshalArrayFlags = fn(
            "wl_proxy_marshal_array_flags",
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS),
        )

        /** The interface libwayland-client defines (`wl_registry_interface`, …). */
        fun core(name: String): MemorySegment = lib.findOrThrow("${name}_interface")

        /** Request [opcode] of [proxy] whose arguments are all pointers ([args]); its new object of [iface], if any. */
        fun marshal(proxy: MemorySegment, opcode: Int, iface: MemorySegment, version: Int, vararg args: MemorySegment): MemorySegment =
            Arena.ofConfined().use { a -> marshalArray(proxy, opcode, iface, version, a, *args) }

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
            check(iface.address() == 0L || made.address() != 0L) { "request $opcode made no object" }
            return made
        }
    }

    /** The interface tables (`struct wl_interface`, `struct wl_message`) of KDE's decoration palette protocol. */
    private object Protocols {
        private val arena = Arena.global()
        val manager: MemorySegment = arena.allocate(INTERFACE_SIZE, 8)
        val palette: MemorySegment = arena.allocate(INTERFACE_SIZE, 8)

        init {
            // org_kde_kwin_server_decoration_palette_manager v1: create(new_id palette, object wl_surface)
            define(manager, MANAGER, listOf(Message("create", "no", listOf(palette, Wl.core("wl_surface")))))
            // org_kde_kwin_server_decoration_palette v1: set_palette(string), release()
            define(palette, "org_kde_kwin_server_decoration_palette", listOf(Message("set_palette", "s", listOf(null)), Message("release", "", emptyList())))
        }

        private class Message(val name: String, val signature: String, val types: List<MemorySegment?>)

        private fun define(iface: MemorySegment, name: String, requests: List<Message>) {
            val messages = arena.allocate(MESSAGE_SIZE * requests.size, 8)
            requests.forEachIndexed { i, m ->
                val types = arena.allocate(8L * maxOf(1, m.types.size), 8)
                m.types.forEachIndexed { j, t -> types.set(ADDRESS, 8L * j, t ?: MemorySegment.NULL) }
                messages.set(ADDRESS, MESSAGE_SIZE * i, arena.allocateFrom(m.name))
                messages.set(ADDRESS, MESSAGE_SIZE * i + 8, arena.allocateFrom(m.signature))
                messages.set(ADDRESS, MESSAGE_SIZE * i + 16, types)
            }
            iface.set(ADDRESS, 0, arena.allocateFrom(name))
            iface.set(JAVA_INT, 8, 1)
            iface.set(JAVA_INT, 12, requests.size)
            iface.set(ADDRESS, 16, messages)
            iface.set(JAVA_INT, 24, 0)
            iface.set(ADDRESS, 32, MemorySegment.NULL)
        }
    }

    private const val INTERFACE_SIZE = 40L
    private const val MESSAGE_SIZE = 24L
}
