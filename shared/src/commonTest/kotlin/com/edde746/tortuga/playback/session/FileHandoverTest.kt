package com.edde746.tortuga.playback.session

import com.edde746.tortuga.input.InputProfile
import com.edde746.tortuga.playback.resolve.redirect
import com.edde746.tortuga.presentation.player.FakeHost
import com.edde746.tortuga.presentation.player.FakePreferences
import com.edde746.tortuga.presentation.player.PlaybackStatus
import com.edde746.tortuga.presentation.player.PlayerChoices
import com.edde746.tortuga.presentation.player.PlayerConfig
import com.edde746.tortuga.presentation.player.PlayerStore
import dev.edde746.mpv.engine.Chapter
import dev.edde746.mpv.engine.DynamicRange
import dev.edde746.mpv.engine.Track
import dev.edde746.mpv.engine.TrackKind
import dev.edde746.mpv.engine.VideoInfo
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The player between two files: the engine takes a load only once it is done with the file it has, and reports that one
 * until then. None of it may show as the next file's: its picture, its place, its tracks, its chapters.
 */
class FileHandoverTest {
    @Test
    fun theLastEpisodesReportsShowNothingOfItInTheNext() = runTest {
        val p = player(this)
        p.h.engine.report { it.copy(positionSeconds = 1500.0, chapters = listOf(Chapter("Intro", 0.0), Chapter("Episode", 90.0))) }
        p.h.settle()
        assertTrue(p.store.state.value.hasFirstFrame)

        p.h.engine.busy = true
        p.h.session.playNextEpisode()
        p.h.settle()
        assertEquals("https://cdn.example/e2.mkv", p.h.engine.loads.last().url)
        // The engine asked for the next file still tells of the last one, stopped or not.
        for (loaded in listOf(true, false)) {
            p.h.engine.report {
                it.copy(
                    loaded = loaded, positionSeconds = 1500.0, durationSeconds = 3000.0, eof = true, playbackRestarts = 3, tracks = TRACKS,
                    video = WIDE, volume = 40.0,
                )
            }
            p.h.settle()
            val state = p.store.state.value
            assertEquals(PlaybackStatus.OPENING, state.status)
            assertFalse(state.hasFirstFrame)
            assertFalse(state.seekable)
            assertEquals(emptyList(), state.audioTracks.filter { it.id != null })
            assertNull(state.prompt)
            assertEquals(0.0, p.store.timeline.value.positionSeconds)
            assertEquals(0.0, p.store.timeline.value.durationSeconds)
            assertEquals(40.0, p.h.session.engineState.value.volume, "the player's settings are no file's")
        }

        p.h.engine.take()
        p.h.engine.report { it.copy(video = null) }
        p.h.engine.open(duration = 2400.0)
        p.h.settle()
        assertEquals(PlaybackStatus.PLAYING, p.store.state.value.status)
        assertFalse(p.store.state.value.hasFirstFrame, "its picture's size isn't known")
        p.h.engine.report { it.copy(video = TALL) }
        p.h.settle()
        assertTrue(p.store.state.value.hasFirstFrame)
        assertEquals(2400.0, p.store.timeline.value.durationSeconds)
    }

    @Test
    fun aNextEpisodeThatFailsToLoadIsAFailureAndNotTheLastEpisode() = runTest {
        val p = player(this)
        val last = p.h.engine.state
        p.h.engine.busy = true
        p.h.session.playNextEpisode()
        p.h.settle()
        p.h.engine.take()
        p.h.engine.fail("mpv refused the file")
        p.h.settle()
        assertEquals(PlaybackStatus.FAILED, p.store.state.value.status)

        // mpv plays on the file it had, which the engine tells of again.
        p.h.engine.report { last }
        p.h.settle()
        assertEquals(PlaybackStatus.FAILED, p.store.state.value.status)
        assertFalse(p.store.state.value.hasFirstFrame)
        assertEquals(0.0, p.store.timeline.value.durationSeconds)
    }

    @Test
    fun theSameFileLoadedAgainShowsFromItsNewFirstFrame() = runTest {
        val p = player(this)
        p.h.engine.busy = true
        p.h.session.retry()
        p.h.settle()
        assertEquals(2, p.h.engine.loads.size)
        p.h.engine.report { it.copy(playbackRestarts = it.playbackRestarts + 1) }
        p.h.settle()
        assertFalse(p.store.state.value.hasFirstFrame)

        p.h.engine.take()
        p.h.engine.open(duration = 3000.0)
        p.h.settle()
        assertTrue(p.store.state.value.hasFirstFrame, "the picture's size stayed as it was")
    }

    @Test
    fun aNextFileWithoutVideoPlaysWithTheLastPictureCovered() = runTest {
        val p = player(this)
        p.h.session.playNextEpisode()
        p.h.settle()
        p.h.engine.fileTracks = TRACKS.filter { it.kind == TrackKind.AUDIO }
        p.h.engine.report { it.copy(video = null) }
        p.h.engine.open(duration = 2400.0)
        p.h.settle()
        assertEquals(PlaybackStatus.PLAYING, p.store.state.value.status)
        assertFalse(p.store.state.value.hasFirstFrame)
        assertTrue(p.store.state.value.canPlayPause)
    }

    /** No stream is found for the next episode: the list opens over the player, which waits for a pick and opens nothing. */
    @Test
    fun withoutAStreamForTheNextEpisodeThePlayerWaitsPaused() = runTest {
        val p = player(this, nextStreams = "")
        p.h.session.playNextEpisode()
        p.h.settle()
        assertTrue(p.h.events.last() is SessionEvent.ChooseStream)
        val state = p.store.state.value
        assertEquals(PlaybackStatus.PAUSED, state.status)
        assertNull(state.loadingText)
        assertFalse(state.hasFirstFrame, "the last episode is left")
        assertNull(state.prompt)

        p.h.engine.busy = true
        p.h.session.retry()
        p.h.settle()
        assertEquals(PlaybackStatus.OPENING, p.store.state.value.status)
    }

    private class Player(val h: SessionHarness, val store: PlayerStore)

    /** The first episode playing, its picture up. */
    private fun player(scope: TestScope, nextStreams: String = """{"url":"https://addon.example/e2","behaviorHints":{"bingeGroup":"hq"}}"""): Player {
        val h = SessionHarness(scope)
        h.routes["addon.example"] = { request -> redirect("https://cdn.example/${request.url.segments.last()}.mkv") }
        h.serveCdn(ByteArray(200_000))
        h.routes["streams.example.com"] = { json("""{"streams":[$nextStreams]}""") }
        h.engine.fileTracks = TRACKS
        val store = PlayerStore(
            h.session.playerEngine, h.session, FakeHost(), FakePreferences(PlayerChoices()),
            PlayerConfig.defaults(InputProfile.DESKTOP, doubleClickIntervalMillis = 500), scope.backgroundScope, scope.testScheduler.timeSource,
        )
        h.start(PlayRequest(SERIES, "tt1:1:1", choice(urlStream("https://addon.example/e1", bingeGroup = "hq"))))
        h.engine.open(duration = 3000.0)
        h.engine.report { it.copy(video = WIDE) }
        h.settle()
        return Player(h, store)
    }

    private companion object {
        val WIDE = VideoInfo(width = 1920, height = 800, codec = "h264", fps = 24.0, dynamicRange = DynamicRange.SDR)
        val TALL = VideoInfo(width = 1080, height = 1920, codec = "h264", fps = 24.0, dynamicRange = DynamicRange.SDR)
        val TRACKS = listOf(TrackKind.VIDEO, TrackKind.AUDIO).map {
            Track(id = 1, kind = it, title = null, language = null, codec = null, selected = true, external = false)
        }
    }
}
