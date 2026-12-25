package com.edde746.tortuga.kids

import com.edde746.tortuga.model.ImdbId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A title a parent allowed or blocked on a kids profile (the profile settings `kids.allowed` and `kids.blocked`).
 *
 * @param id the title's IMDb id (`tt…`) when known, else its addon id as given; stored as `key`.
 * @param type the addon type (`movie`, `series`).
 * @param name the title's name when it was added, for the editor's lists.
 * @param otherIds the other ids the title is known by (`tmdb:603` of `tt0133093`), as far as they were known: a catalog
 *   can list it by any of them. A build before this field keeps to [id].
 */
@Serializable
data class KidsTitle(@SerialName("key") val id: String, val type: String, val name: String, @SerialName("ids") val otherIds: List<String> = emptyList()) {
    /** The rule's place in its list: one rule per key ([keyOf]). */
    val key: String get() = keyOf(type, id)

    /** Which titles the parent's rule is about: any that goes by one of them. */
    internal val keys: Set<String> get() = otherIds.mapTo(linkedSetOf(key)) { keyOf(type, it) }

    /** This rule known by [other]'s ids too. */
    internal fun knownAs(other: KidsTitle): KidsTitle {
        val ids = (otherIds + other.id + other.otherIds).distinct() - id
        return if (ids.size == otherIds.size) this else copy(otherIds = ids)
    }

    companion object {
        /**
         * The rule key of the title [id] of [type]: an IMDb id names one title whatever its type; any other id only
         * within its type (TMDB numbers its films and its series apart: `tmdb:123` is a film and a series).
         */
        fun keyOf(type: String, id: String): String = if (ImdbId.parse(id) != null) id else "$type/$id"
    }
}
