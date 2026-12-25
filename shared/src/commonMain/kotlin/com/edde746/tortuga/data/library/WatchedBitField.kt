package com.edde746.tortuga.data.library

import com.edde746.tortuga.log.Log
import com.edde746.tortuga.model.MetaItem
import kotlin.io.encoding.Base64

/**
 * Stremio's per-video watched marks (stremio-core's `stremio-watched-bitfield` crate, ported as is), stored in
 * [LibraryItemState.watchedVideos] so a library item stays what Stremio writes.
 *
 * The stored text is `{anchor video id}:{anchor length}:{bits}`: one bit per video of the meta, in its
 * [MetaItem.watchedOrder], least significant bit first, zlib-compressed and base64-encoded. The anchor is the last
 * watched video, so when videos are added before it (a new special, a re-numbered season) the bits are shifted to its
 * new position when read; when the anchor video is gone, the marks start over empty, as in Stremio. Sync and import
 * refuse a field that isn't one ([WatchedField.parse]); one stored before that reads as no marks and is never replaced
 * by a mark ([readable]).
 */
internal class WatchedBitField private constructor(
    private val bits: BitField8,
    val videoIds: List<String>,
    /** How many of the first [bits] are of videos that [videoIds] lacks, kept as they are ([readable]). */
    private val unlisted: Int = 0,
) {
    /** Each video's bit, by id (the first of an id listed twice, as `indexOf` finds it). */
    private val positions: Map<String, Int> by lazy {
        HashMap<String, Int>(videoIds.size * 2).also { map -> videoIds.forEachIndexed { index, id -> map.getOrPut(id) { index } } }
    }

    fun isWatched(videoId: String): Boolean {
        val index = positions[videoId] ?: return false
        return bits[unlisted + index]
    }

    /** Sets the mark of [videoId]; a video not in [videoIds] is ignored. */
    fun set(videoId: String, watched: Boolean) {
        val index = positions[videoId] ?: return
        bits[unlisted + index] = watched
    }

    /** The stored form (stremio-core `WatchedField::from(WatchedBitField)`). */
    fun serialize(): String {
        // With no mark but the unlisted videos', the first listed one places them.
        val last = maxOf(bits.lastIndexOf(true) ?: 0, unlisted)
        return WatchedField(videoIds.getOrNull(last - unlisted) ?: "undefined", last + 1, bits).serialize()
    }

    companion object {
        /**
         * The marks of [meta]'s videos in [serialized] (stremio-core `LibraryItemState::watched_bitfield`): none when
         * it is absent or unreadable (logged).
         */
        fun of(serialized: String?, meta: MetaItem): WatchedBitField = readable(serialized, meta) ?: empty(meta.watchedOrder)

        /**
         * The marks of [meta]'s videos in [serialized] to change: none when it is absent, null when it is unreadable
         * (logged). A write leaves an unreadable field as it is: marks set over none would replace every mark it holds.
         * The marks of videos that a saved [meta] ([MetaItem.saved]) lacks before the anchor stay in the field.
         */
        fun readable(serialized: String?, meta: MetaItem): WatchedBitField? {
            val ids = meta.watchedOrder
            if (serialized == null) return empty(ids)
            return try {
                parse(serialized, ids, keepUnlisted = meta.saved)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, e) { "a stored watched field doesn't read: its marks read as none" }
                null
            }
        }

        /** [serialized]'s marks are of [meta]'s videos: it reads, and its anchor is one of them (else they start over, [parse]). */
        fun isOf(serialized: String, meta: MetaItem): Boolean = anchor(serialized)?.let(meta::video) != null

        /** [serialized] marks any video, whichever title's; none when it is absent or unreadable (logged). */
        fun marksAny(serialized: String?): Boolean = serialized != null && try {
            WatchedField.parse(serialized).bits.lastIndexOf(true) != null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, e) { "a stored watched field doesn't read: its marks read as none" }
            false
        }

        /**
         * [serialized] marks every video from the first it marks to the last, whichever title's (specials nobody marked
         * come before the first); so does one that marks none, or is absent or unreadable (logged).
         */
        fun marksWithoutGap(serialized: String?): Boolean = serialized == null || try {
            val bits = WatchedField.parse(serialized).bits
            val last = bits.lastIndexOf(true)
            last == null || (0..last).dropWhile { !bits[it] }.all { bits[it] }
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, e) { "a stored watched field doesn't read: its marks read as none" }
            true
        }

        /**
         * [serialized] marks videos later than the ones [meta] lists: [meta] is an older or partial list of the title's
         * ([MetaItem.saved]), and the anchor isn't in it. Read over it they'd be none, and a mark would replace them all.
         */
        fun isPast(serialized: String?, meta: MetaItem): Boolean =
            meta.saved && serialized != null && !isOf(serialized, meta) && marksAny(serialized)

        /** The id of the video [serialized] is anchored on; null when it is unreadable (logged). */
        fun anchor(serialized: String): String? = try {
            WatchedField.parse(serialized).anchor
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, e) { "a stored watched field doesn't read: its marks are taken for no title's" }
            null
        }

        /** Every video unwatched. */
        fun empty(videoIds: List<String>): WatchedBitField = WatchedBitField(BitField8(videoIds.size), videoIds)

        /**
         * `WatchedBitField::construct_and_resize`: reads [serialized] against [videoIds], shifting the bits to where
         * the anchor video is now. Unlike stremio-core, the shift reads every stored bit, not only as many as
         * [videoIds] has: with videos gone before the anchor, the marks up to the anchor move down and stay. The first
         * marks, which that leaves without a video, go; with [keepUnlisted] they stay in the field.
         *
         * @throws IllegalArgumentException when [serialized] isn't a watched field.
         */
        fun parse(serialized: String, videoIds: List<String>, keepUnlisted: Boolean = false): WatchedBitField {
            val field = WatchedField.parse(serialized)
            val anchorIndex = videoIds.indexOf(field.anchor)
            if (anchorIndex < 0) return empty(videoIds)
            val offset = field.anchorLength - anchorIndex - 1
            if (offset == 0 || offset > 0 && keepUnlisted) {
                return WatchedBitField(BitField8.withValues(field.bits.values, offset + videoIds.size), videoIds, unlisted = offset)
            }
            val resized = BitField8(videoIds.size)
            for (i in videoIds.indices) {
                val previous = i + offset
                if (previous >= 0 && previous < field.bits.length) resized[i] = field.bits[previous]
            }
            return WatchedBitField(resized, videoIds)
        }

        private const val TAG = "library"
    }
}

/**
 * A watched field as stored, not yet laid over a video list: the [anchor] video's id, the [anchorLength] of the bits
 * up to it, and the [bits] (all of them, [BitField8.length] a whole number of bytes).
 */
internal class WatchedField(val anchor: String, val anchorLength: Int, val bits: BitField8) {
    /** The stored form. */
    fun serialize(): String = "$anchor:$anchorLength:${bits.encode()}"

    companion object {
        /**
         * @throws IllegalArgumentException when [text] isn't a watched field, its anchor length past its bits included
         * (1 over none is the field of no videos, `undefined:1:…`).
         */
        fun parse(text: String): WatchedField {
            val components = text.split(':')
            require(components.size >= 3) { "not enough components" }
            val anchorLength = components[components.size - 2].toIntOrNull()?.takeIf { it >= 0 }
                ?: throw IllegalArgumentException("bad anchor length")
            val bits = BitField8.decode(components.last(), length = null)
            require(anchorLength <= maxOf(bits.length, 1)) { "anchor length past the bits" }
            return WatchedField(components.subList(0, components.size - 2).joinToString(":"), anchorLength, bits)
        }
    }
}

/** stremio-watched-bitfield's `BitField8`: [length] bits over [values], least significant bit of each byte first. */
internal class BitField8 private constructor(length: Int, values: ByteArray) {
    var length: Int = length
        private set
    var values: ByteArray = values
        private set

    constructor(length: Int) : this(length, ByteArray(byteCount(length)))

    /** False past the stored bytes. */
    operator fun get(index: Int): Boolean {
        val byte = index / 8
        return byte < values.size && (values[byte].toInt() ushr (index % 8)) and 1 != 0
    }

    /** Past the stored bytes, the field grows to take [index] (and [length] becomes every bit of it). */
    operator fun set(index: Int, value: Boolean) {
        val byte = index / 8
        if (byte >= values.size) {
            values = values.copyOf(byte + 1)
            length = values.size * 8
        }
        val mask = 1 shl (index % 8)
        values[byte] = (if (value) values[byte].toInt() or mask else values[byte].toInt() and mask.inv()).toByte()
    }

    fun lastIndexOf(value: Boolean): Int? = (length - 1 downTo 0).firstOrNull { get(it) == value }

    /** base64 of the zlib-compressed bytes. */
    fun encode(): String = Base64.Default.encode(Zlib.deflate(values))

    companion object {
        private val lenientBase64 = Base64.Default.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)

        /** [values] as [length] bits (all of them when null), padded with zero bytes to hold that many. */
        fun withValues(values: ByteArray, length: Int?): BitField8 {
            val bitLength = length ?: (values.size * 8)
            val bytes = byteCount(bitLength)
            return BitField8(bitLength, if (bytes > values.size) values.copyOf(bytes) else values.copyOf())
        }

        /** @throws IllegalArgumentException for text that isn't base64 of a zlib stream. */
        fun decode(encoded: String, length: Int?): BitField8 = withValues(Zlib.inflate(lenientBase64.decode(encoded)), length)

        private fun byteCount(bits: Int) = (bits + 7) / 8
    }
}
