package com.edde746.tortuga.data.settings

import com.edde746.tortuga.model.TransportUrl
import com.edde746.tortuga.sync.api.SyncProtocol
import com.edde746.tortuga.sync.engine.utf8Length
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * How a profile arranged Home's rows ([ProfileSetting.HomeRows]): [order] lists row keys in the profile's order,
 * [hidden] the rows left off Home. A row's key names where it comes from, the same on every launch and device (an
 * addon catalog's: the addon's transport URL with the catalog's type, id and extra; a tracker list's: the service and
 * the list's id; Continue Watching's: [CONTINUE_WATCHING], which can only be hidden: it stays first). The empty
 * layout is Home's default: every row, in the default order.
 *
 * The rules are pure: [arrange] puts the rows Home has now in the profile's order, [reordered], [withHidden], [pruned]
 * and [moved] make the layout to store after a change.
 */
@Serializable(with = HomeLayoutSerializer::class)
data class HomeLayout(val order: List<String> = emptyList(), val hidden: List<String> = emptyList()) {
    fun isHidden(key: String): Boolean = key in hidden

    /**
     * [rows] (unique keys, in Home's default order) in the profile's order, hidden rows included. Rows [order] lists
     * keep its order; a row it doesn't list (a newly installed addon's, a newly connected tracker's) takes its default
     * place among them: at the end when no listed row follows it by default, at the start when none precedes it, and
     * otherwise right after the row before it.
     */
    fun arrange(rows: List<String>): List<String> {
        val present = rows.toHashSet()
        val result = order.filter { it in present }.distinct().toMutableList()
        val placed = result.toHashSet()
        val lastListed = rows.indexOfLast { it in placed }
        rows.forEachIndexed { index, key ->
            if (key in placed) return@forEachIndexed
            val at = if (index > lastListed) {
                result.size
            } else {
                rows.subList(0, index).lastOrNull { it in placed }?.let { result.indexOf(it) + 1 } ?: 0
            }
            result.add(at, key)
            placed += key
        }
        return result
    }

    /**
     * The layout with [arranged] (every row Home has now, in the profile's new order) as its order. A key of the
     * current order that isn't among them stays when [kept] says its row may come back (a tracker list this device
     * doesn't read), right after the key it followed; the others are dropped.
     */
    fun reordered(arranged: List<String>, kept: (String) -> Boolean): HomeLayout {
        val result = arranged.distinct().toMutableList()
        val placed = result.toHashSet()
        var previous: String? = null
        for (key in order.distinct()) {
            if (key !in placed && kept(key)) {
                result.add(previous?.let { result.indexOf(it) + 1 } ?: 0, key)
                placed += key
            }
            if (key in placed) previous = key
        }
        return copy(order = result)
    }

    /** The layout with the row [key] hidden or shown. */
    fun withHidden(key: String, hidden: Boolean): HomeLayout =
        copy(hidden = if (hidden) (this.hidden + key).distinct() else this.hidden - key)

    /**
     * The layout without the keys of rows that are gone (an addon removed, a tracker disconnected): those not
     * in [present] that [kept] doesn't keep. Continue Watching's is always kept.
     */
    fun pruned(present: Set<String>, kept: (String) -> Boolean): HomeLayout {
        fun stays(key: String) = key == CONTINUE_WATCHING || key in present || kept(key)
        return HomeLayout(order.filter(::stays).distinct(), hidden.filter(::stays).distinct())
    }

    /** Whether the profile arranged or hid a row whose key starts with [prefix]. */
    fun names(prefix: String): Boolean = order.any { it.startsWith(prefix) } || hidden.any { it.startsWith(prefix) }

    /** The layout with the rows whose keys start with [from] known by [to] instead. */
    fun moved(from: String, to: String): HomeLayout {
        fun List<String>.moved() = map { if (it.startsWith(from)) to + it.removePrefix(from) else it }
        return HomeLayout(order.moved(), hidden.moved())
    }

    companion object {
        /** Continue Watching's key: hidden or not, never in [order]. */
        const val CONTINUE_WATCHING: String = "continueWatching"

        /** What the key of an addon catalog's row starts with, its link and then `|` following. */
        internal const val ADDON_PREFIX: String = "addon|"

        /** The link of the addon whose catalog's row has [key]; null for any other row. */
        internal fun addonLink(key: String): String? {
            if (!key.startsWith(ADDON_PREFIX)) return null
            val end = key.indexOf(TransportUrl.MANIFEST_PATH + "|")
            return if (end < 0) null else key.substring(ADDON_PREFIX.length, end + TransportUrl.MANIFEST_PATH.length)
        }
    }
}

/**
 * The stored layout: its keys as they are, or, past [PLAIN_BYTES] of them, each addon's link once in `links` and
 * `addon|#<its index>|…` in the keys. An addon's link can be thousands of characters, and a setting over the sync
 * server's record limit would stay on this device; Tortuga 1.0.0 reads only the first form, so the second is kept for
 * the layouts that wouldn't sync in it.
 */
internal object HomeLayoutSerializer : KSerializer<HomeLayout> {
    @Serializable
    private class Stored(val order: List<String> = emptyList(), val hidden: List<String> = emptyList(), val links: List<String> = emptyList())

    override val descriptor: SerialDescriptor = Stored.serializer().descriptor

    override fun serialize(encoder: Encoder, value: HomeLayout) {
        val keys = value.order + value.hidden
        val stored = if (keys.sumOf { utf8Length(it) + KEY_BYTES } <= PLAIN_BYTES) {
            Stored(value.order, value.hidden)
        } else {
            val links = keys.mapNotNull(HomeLayout::addonLink).distinct()
            val prefixes = links.withIndex().associate { (index, link) -> link to "${HomeLayout.ADDON_PREFIX}#$index" }
            fun short(key: String): String {
                val link = HomeLayout.addonLink(key) ?: return key
                return prefixes.getValue(link) + key.substring(HomeLayout.ADDON_PREFIX.length + link.length)
            }
            Stored(value.order.map(::short), value.hidden.map(::short), links)
        }
        encoder.encodeSerializableValue(Stored.serializer(), stored)
    }

    override fun deserialize(decoder: Decoder): HomeLayout {
        val stored = decoder.decodeSerializableValue(Stored.serializer())
        if (stored.links.isEmpty()) return HomeLayout(stored.order, stored.hidden)
        fun whole(key: String): String {
            val number = key.removePrefix("${HomeLayout.ADDON_PREFIX}#")
            if (number == key) return key
            val link = number.substringBefore('|').toIntOrNull()?.let(stored.links::getOrNull) ?: return key
            return HomeLayout.ADDON_PREFIX + link + "|" + number.substringAfter('|')
        }
        return HomeLayout(stored.order.map(::whole), stored.hidden.map(::whole))
    }

    /** What a key takes in a record besides itself: its escaped quotes and the comma. */
    private const val KEY_BYTES = 5

    /** The record limit without the 2 KiB left for the record around the keys. */
    private const val PLAIN_BYTES = SyncProtocol.MAX_RECORD_BYTES - 2 * 1024
}
