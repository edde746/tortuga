package com.edde746.tortuga.desktop.linux

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT

/**
 * The interface tables (`struct wl_interface`, `struct wl_message`) of the Wayland protocols libwayland-client has no
 * code for, at version 1 and for the process's lifetime, as libwayland keeps pointers to them.
 */
internal object WaylandInterface {
    private const val INTERFACE_SIZE = 40L
    private const val MESSAGE_SIZE = 24L

    /** A request or an event: its [signature] and, for each argument, the interface of its object (null: none). */
    class Message(val name: String, val signature: String, val types: List<MemorySegment?>)

    /** An interface for [define] to fill: allocated first, as messages point at each other's interfaces. */
    fun allocate(): MemorySegment = Arena.global().allocate(INTERFACE_SIZE, 8)

    fun define(iface: MemorySegment, name: String, requests: List<Message>, events: List<Message> = emptyList()) {
        iface.set(ADDRESS, 0, Arena.global().allocateFrom(name))
        iface.set(JAVA_INT, 8, 1)
        iface.set(JAVA_INT, 12, requests.size)
        iface.set(ADDRESS, 16, table(requests))
        iface.set(JAVA_INT, 24, events.size)
        iface.set(ADDRESS, 32, table(events))
    }

    private fun table(messages: List<Message>): MemorySegment {
        if (messages.isEmpty()) return MemorySegment.NULL
        val arena = Arena.global()
        val table = arena.allocate(MESSAGE_SIZE * messages.size, 8)
        messages.forEachIndexed { i, m ->
            val types = arena.allocate(8L * maxOf(1, m.types.size), 8)
            m.types.forEachIndexed { j, t -> types.set(ADDRESS, 8L * j, t ?: MemorySegment.NULL) }
            table.set(ADDRESS, MESSAGE_SIZE * i, arena.allocateFrom(m.name))
            table.set(ADDRESS, MESSAGE_SIZE * i + 8, arena.allocateFrom(m.signature))
            table.set(ADDRESS, MESSAGE_SIZE * i + 16, types)
        }
        return table
    }
}
