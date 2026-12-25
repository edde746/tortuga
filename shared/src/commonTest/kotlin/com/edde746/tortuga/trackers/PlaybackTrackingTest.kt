package com.edde746.tortuga.trackers

import com.edde746.tortuga.data.library.librarySnapshot
import com.edde746.tortuga.model.MetaItemBehaviorHints
import com.edde746.tortuga.playback.resolve.lcgBytes
import com.edde746.tortuga.playback.resolve.redirect
import com.edde746.tortuga.playback.session.MOVIE
import com.edde746.tortuga.playback.session.PlayRequest
import com.edde746.tortuga.playback.session.PlaybackPosition
import com.edde746.tortuga.playback.session.SessionHarness
import com.edde746.tortuga.playback.session.choice
import com.edde746.tortuga.playback.session.urlStream
import com.edde746.tortuga.trackers.ids.FixtureMappings
import com.edde746.tortuga.trackers.ids.StremioTrackerIdResolver
import dev.edde746.trackers.TrackerService.SIMKL
import dev.edde746.trackers.TrackerService.TRAKT
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A real playback session feeding the coordinator: what the player does is what the trackers hear. */
class PlaybackTrackingTest {
    private fun SessionHarness.hostedLinks() {
        serveCdn(lcgBytes(300_000))
        routes["addon.example"] = { request -> redirect("https://cdn.example/${request.url.segments.last()}.mkv") }
    }

    @Test
    fun theSessionsLifecycleReachesTheTrackersAndTheirFailuresNeverReachPlayback() = runTest {
        val h = SessionHarness(this)
        h.hostedLinks()
        val f = TrackerFixture(this)
        try {
            f.connect(TRAKT)
            f.connect(SIMKL)
            f.coordinator.follow(h.session)
            // Simkl fails everything, with an error no tracker should throw.
            repeat(10) { f.tracker(SIMKL).failNext("scrobble", IllegalStateException("broken tracker")) }

            h.start(PlayRequest(MOVIE, MOVIE.id, choice(urlStream("https://addon.example/movie"))))
            h.engine.open(duration = 1000.0)
            h.settle()
            h.playTo(10.0)
            // The player seeks (the store tells the session, then the engine), and the engine gets there.
            h.session.onSeek(500.0)
            h.engine.seek(500.0, exact = false)
            h.advance(1.seconds)
            h.playTo(505.0)
            h.engine.setPaused(true)
            h.advance(2.seconds)
            h.session.close()
            h.advance(30.seconds)

            assertEquals(listOf("scrobble START 0", "scrobble SEEK 50", "scrobble PAUSE 50", "scrobble STOP 50"), f.calls(TRAKT))
            // Simkl's start failed, so it has no session to pause or stop.
            assertEquals(listOf("scrobble START 0"), f.calls(SIMKL))
            // Playback went on as if no tracker existed: progress saved, engine released.
            assertEquals(505_000L, h.item(MOVIE.id)?.state?.timeOffset)
            assertTrue(h.engine.released)
        } finally {
            f.close()
        }
    }

    /** An addon that keeps TMDB's id for a movie names IMDb's as its video (`behaviorHints.defaultVideoId`). */
    @Test
    fun aMoviePlayedByAnotherIdThanItsOwnReachesTheTrackers() = runTest {
        val h = SessionHarness(this)
        h.hostedLinks()
        val f = TrackerFixture(this, idResolver = StremioTrackerIdResolver(FixtureMappings()))
        val movie = MOVIE.copy(preview = MOVIE.preview.copy(id = "tmdb:278", behaviorHints = MetaItemBehaviorHints(defaultVideoId = MOVIE.id)))
        try {
            f.connect(TRAKT)
            f.coordinator.follow(h.session)
            h.start(PlayRequest(movie, MOVIE.id, choice(urlStream("https://addon.example/movie"))))
            h.engine.open(duration = 1000.0)
            h.settle()
            h.playTo(10.0)
            h.session.close()
            h.advance(30.seconds)
            assertEquals(listOf("scrobble START 0", "scrobble STOP 1"), f.calls(TRAKT))
        } finally {
            f.close()
        }
    }

    @Test
    fun aNewerPlaybackStopsTheOpenOneAndTheOlderOnesEventsNoLongerCount() = runTest {
        val first = SessionHarness(this)
        val second = SessionHarness(this)
        first.hostedLinks()
        second.hostedLinks()
        val f = TrackerFixture(this)
        try {
            f.connect(TRAKT)
            f.coordinator.follow(first.session)
            f.coordinator.follow(second.session)

            first.start(PlayRequest(MOVIE, MOVIE.id, choice(urlStream("https://addon.example/movie"))))
            first.engine.open(duration = 1000.0)
            first.settle()
            first.playTo(10.0)

            // Another player starts: the first playback stops for the trackers where it was.
            second.start(PlayRequest(MOVIE, MOVIE.id, choice(urlStream("https://addon.example/movie"))))
            second.engine.open(duration = 1000.0)
            second.settle()
            second.playTo(100.0)

            // The first player goes on, seeks and closes: none of it moves the second playback's scrobble.
            first.session.onSeek(500.0)
            first.engine.seek(500.0, exact = false)
            first.advance(1.seconds)
            first.playTo(505.0)
            first.session.close()
            first.advance(2.seconds)
            second.session.close()
            second.advance(30.seconds)

            assertEquals(listOf("scrobble START 0", "scrobble STOP 1", "scrobble START 0", "scrobble STOP 10"), f.calls(TRAKT))
        } finally {
            f.close()
        }
    }

    /**
     * A quit mid-film: once the session's last writes are made and the trackers settled, the progress is saved and the
     * stop, with the history write behind it, went out, though the service answers slowly; the app's scope may end.
     */
    @Test
    fun aQuitSavesTheProgressAndSendsTheStopBeforeTheAppGoes() = runTest {
        val h = SessionHarness(this)
        h.hostedLinks()
        val f = TrackerFixture(this)
        try {
            f.connect(TRAKT)
            f.coordinator.follow(h.session)
            h.start(PlayRequest(MOVIE, MOVIE.id, choice(urlStream("https://addon.example/movie"))))
            h.engine.open(duration = 1000.0)
            h.settle()
            h.playTo(750.0)
            f.tracker(TRAKT).latency = 1.seconds

            h.session.close()
            h.session.awaitClosed()
            f.hub.settle()

            assertEquals(750_000L, h.item(MOVIE.id)?.state?.timeOffset)
            // 75 % is short of Trakt's own 80 %: the profile's 70 % counts it, so a history write follows the stop.
            assertEquals(listOf("scrobble START 0", "scrobble STOP 75", "reconcile 75"), f.calls(TRAKT))
        } finally {
            f.close()
        }
    }

    /** Stopped where the film counted and finished later: one viewing, so one watch; a rewatch from the start is another. */
    @Test
    fun aFilmResumedPastWhereItCountedIsNotFiledAsARewatch() = runTest {
        val h = SessionHarness(this)
        h.hostedLinks()
        val f = TrackerFixture(this)
        try {
            f.connect(TRAKT)
            f.coordinator.follow(h.session)
            h.data.library.upsertFromMeta(h.profileId, MOVIE.librarySnapshot())
            h.data.library.recordProgress(h.profileId, MOVIE.id, MOVIE.id, 750_000, 1_000_000, watched = true)
            h.start(PlayRequest(MOVIE, MOVIE.id, choice(urlStream("https://addon.example/movie"))))
            h.engine.open(duration = 1000.0)
            h.settle()
            h.playTo(850.0)
            h.session.close()
            h.advance(30.seconds)
            assertEquals(850_000L, h.item(MOVIE.id)?.state?.timeOffset)
            assertEquals(emptyList(), f.calls(TRAKT))

            val observer = f.coordinator.observer()
            observer.onVideoStarted(MOVIE, MOVIE.id, PlaybackPosition(0, 1_000_000), playing = true, watched = true)
            observer.onVideoStopped(PlaybackPosition(990_000, 1_000_000))
            f.drain()
            assertEquals(listOf("scrobble START 0", "scrobble STOP 99", "reconcile 99"), f.calls(TRAKT))
        } finally {
            f.close()
        }
    }

    /**
     * Apple TV left with the TV button, which pauses the video, in a film's credits: the watch is recorded at once, since
     * the system may end the app, and once, though the viewer comes back and plays the credits to their end.
     */
    @Test
    fun leavingTheScreenPastTheWatchedMarkRecordsTheWatchOnce() = leavingAt(900.0) { h, f ->
        assertEquals(listOf("scrobble START 0", "scrobble PAUSE 90", "scrobble STOP 90", "reconcile 90"), f.calls(TRAKT))
        val left = f.calls(TRAKT)
        h.engine.setPaused(false)
        h.playTo(990.0)
        h.session.close()
        h.advance(30.seconds)
        assertEquals(left, f.calls(TRAKT))
    }

    /** Left before the watched mark, the video keeps its one session, paused, and goes on in it. */
    @Test
    fun leavingTheScreenBeforeTheWatchedMarkPausesTheSession() = leavingAt(300.0) { h, f ->
        assertEquals(listOf("scrobble START 0", "scrobble PAUSE 30"), f.calls(TRAKT))
        h.engine.setPaused(false)
        h.advance(40.seconds)
        h.session.close()
        h.advance(30.seconds)
        assertEquals(listOf("scrobble START 0", "scrobble PAUSE 30", "scrobble START 30", "scrobble STOP 30"), f.calls(TRAKT))
    }

    /** A film played to [position] of 1000 s and paused as the app leaves the screen, once what it owes went out. */
    private fun leavingAt(position: Double, then: suspend (SessionHarness, TrackerFixture) -> Unit) = runTest {
        val h = SessionHarness(this)
        h.hostedLinks()
        val f = TrackerFixture(this)
        try {
            f.connect(TRAKT)
            f.coordinator.follow(h.session)
            h.start(PlayRequest(MOVIE, MOVIE.id, choice(urlStream("https://addon.example/movie"))))
            h.engine.open(duration = 1000.0)
            h.settle()
            h.playTo(position)
            h.advance(2.seconds)

            h.engine.setPaused(true)
            h.session.awaitPaused()
            assertEquals((position * 1000).toLong(), h.item(MOVIE.id)?.state?.timeOffset)
            f.hub.settleAway()
            then(h, f)
        } finally {
            f.close()
        }
    }

    /** A service that doesn't answer holds a quit no longer than the trackers' bound. */
    @Test
    fun aHungServiceHoldsTheQuitThreeSecondsAtMost() = runTest {
        val h = SessionHarness(this)
        h.hostedLinks()
        val f = TrackerFixture(this)
        try {
            f.connect(TRAKT)
            f.coordinator.follow(h.session)
            h.start(PlayRequest(MOVIE, MOVIE.id, choice(urlStream("https://addon.example/movie"))))
            h.engine.open(duration = 1000.0)
            h.settle()
            h.playTo(100.0)
            f.tracker(TRAKT).latency = 10.minutes

            h.session.close()
            val quit = currentTime
            f.hub.settle()
            assertTrue(currentTime - quit <= 3_000, "the quit waited ${currentTime - quit} ms")
        } finally {
            f.close()
        }
    }
}
