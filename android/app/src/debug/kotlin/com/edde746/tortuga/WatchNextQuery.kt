package com.edde746.tortuga

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.media.tv.TvContract.WatchNextPrograms
import com.edde746.tortuga.watchnext.WatchNext
import org.json.JSONArray
import org.json.JSONObject

/**
 * The test builds' answer to "which Watch Next rows does this app have": the TV provider lists an app's rows of
 * Android TV's Watch Next table ([WatchNextPrograms]) to that app and the launchers only, so the shell's `content query`
 * sees none of them. `am broadcast -n com.edde746.tortuga.dev/com.edde746.tortuga.WatchNextQuery` (the shell holds
 * DUMP, which guards it) answers in the broadcast's result data with a JSON array of this app's rows, each [COLUMNS]
 * as its strings (null where the row has none), "[]" where it has none; "null" where the app keeps none: a device
 * that isn't an Android TV ([WatchNext.create]) or has no TV provider.
 */
class WatchNextQuery : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        resultData = rows(context).toString()
    }

    private fun rows(context: Context): JSONArray? {
        if (WatchNext.create(context) == null) return null
        return context.contentResolver.query(WatchNextPrograms.CONTENT_URI, COLUMNS, null, null, null)?.use { cursor ->
            JSONArray().apply { while (cursor.moveToNext()) put(cursor.row()) }
        }
    }

    private fun Cursor.row(): JSONObject = JSONObject().apply {
        COLUMNS.forEachIndexed { index, column -> put(column, if (isNull(index)) JSONObject.NULL else getString(index)) }
    }

    private companion object {
        val COLUMNS = arrayOf(
            WatchNextPrograms._ID,
            WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID,
            WatchNextPrograms.COLUMN_TYPE,
            WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE,
            WatchNextPrograms.COLUMN_TITLE,
            WatchNextPrograms.COLUMN_SEASON_DISPLAY_NUMBER,
            WatchNextPrograms.COLUMN_EPISODE_DISPLAY_NUMBER,
            WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS,
            WatchNextPrograms.COLUMN_DURATION_MILLIS,
            WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS,
            WatchNextPrograms.COLUMN_POSTER_ART_URI,
            WatchNextPrograms.COLUMN_POSTER_ART_ASPECT_RATIO,
            WatchNextPrograms.COLUMN_INTENT_URI,
            WatchNextPrograms.COLUMN_BROWSABLE,
        )
    }
}
