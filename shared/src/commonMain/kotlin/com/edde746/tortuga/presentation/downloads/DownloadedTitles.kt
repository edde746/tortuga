package com.edde746.tortuga.presentation.downloads

import com.edde746.tortuga.downloads.Download
import com.edde746.tortuga.downloads.DownloadManager
import com.edde746.tortuga.kids.KidsGate
import com.edde746.tortuga.kids.KidsVerdict
import com.edde746.tortuga.model.MetaItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * The titles of [profileId]'s downloads and Keep synced rules as its kids rules ([kids]) judge them: by the meta saved
 * with a title's downloads, as its page and the player do, and by its id alone where none is saved. Without [kids], and
 * on a profile that isn't a kids profile, every title passes.
 */
internal class DownloadedTitles(private val profileId: String, private val downloads: DownloadManager, private val kids: KidsGate?) {
    /** The meta saved with each downloaded title, null for one that can't be read. */
    private val metas = HashMap<String, MetaItem?>()

    /** False until a kids profile's [metas] are read once. */
    private var read = false

    /** The profile's downloads, their titles' metas read; again whenever a verdict may have changed. */
    fun downloads(): Flow<List<Download>> {
        val list = downloads.downloads(profileId)
        return if (kids == null) list else combine(list, kids.changes) { downloads, _ -> downloads.also { read(it) } }
    }

    private suspend fun read(list: List<Download>) {
        if (kids?.active?.value != true) return
        metas.keys.retainAll(list.mapTo(HashSet()) { it.metaId })
        for (download in list) {
            if (download.metaId !in metas) metas[download.metaId] = downloads.savedMeta(download.type, download.metaId)
        }
        read = true
    }

    /** Whether the title [metaId] of [type] is listed. */
    fun shows(type: String, metaId: String): Boolean = verdict(type, metaId) == KidsVerdict.Allowed

    /** Whether the title [metaId] of [type] waits for its verdict. */
    fun judging(type: String, metaId: String): Boolean = verdict(type, metaId) == null

    private fun verdict(type: String, metaId: String): KidsVerdict? {
        if (kids?.active?.value != true) return KidsVerdict.Allowed
        if (!read) return null
        val meta = metas[metaId]
        return kids.verdictNow(type, metaId, meta?.preview, meta?.ids.orEmpty())
    }
}
