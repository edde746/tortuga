package com.edde746.tortuga.presentation.library

import com.edde746.tortuga.app.AppGraph
import com.edde746.tortuga.data.library.LibraryItem
import com.edde746.tortuga.data.library.TitleMark
import com.edde746.tortuga.presentation.board.finishedSeries
import com.edde746.tortuga.presentation.board.watchedTitles
import com.edde746.tortuga.presentation.board.withFinished
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.shareIn

/**
 * What the screens follow of [profileId]'s library, each read once per change for all of them ([AppGraph.libraryFlows]): a
 * playback changes it every few seconds. One that starts following gets the last list at once, which a write just made may
 * be about to replace; nothing is kept once none follows.
 */
internal class LibraryFlows(graph: AppGraph, profileId: String) {
    /** [com.edde746.tortuga.data.library.LibraryRepository.observeLibrary]. */
    val library: Flow<List<LibraryItem>> = graph.data.library.observeLibrary(profileId).sharedIn(graph.scope)

    /** [com.edde746.tortuga.data.library.LibraryRepository.observeWatched]. */
    val watched: Flow<List<LibraryItem>> = graph.data.library.observeWatched(profileId).sharedIn(graph.scope)

    /** The series watched to their last episode out ([com.edde746.tortuga.presentation.board.finishedSeries]). */
    val finished: Flow<Set<String>> by lazy { graph.watchedTitles(profileId, ::finishedSeries).sharedIn(graph.scope) }

    /** What the cards show of their titles ([com.edde746.tortuga.presentation.board.titleMarks]). */
    val marks: Flow<Map<String, TitleMark>> by lazy {
        combine(graph.data.library.observeMarks(profileId), finished, ::withFinished).distinctUntilChanged().sharedIn(graph.scope)
    }

    private fun <T> Flow<T>.sharedIn(scope: CoroutineScope): Flow<T> =
        shareIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)
}

/** [profileId]'s one [LibraryFlows]. */
internal fun AppGraph.libraryFlows(profileId: String): LibraryFlows = libraryFlows.getOrPut(profileId) { LibraryFlows(this, profileId) }
