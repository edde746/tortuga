package com.edde746.tortuga.watch.e2e

import com.edde746.tortuga.input.PlayerCommand
import com.edde746.tortuga.input.WatchCommand
import com.edde746.tortuga.playback.session.PlayPurpose
import com.edde746.tortuga.playback.session.PlayRequest
import com.edde746.tortuga.presentation.navigation.Route
import com.edde746.tortuga.presentation.player.PlayerCentre
import com.edde746.tortuga.presentation.watch.WatchText
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.strings.isolate
import com.edde746.tortuga.watch.WatchControlMode
import com.edde746.tortuga.watch.WatchFailure
import com.edde746.tortuga.watch.WatchPlayback
import kotlinx.coroutines.runBlocking
import party.openwatch.Connection
import party.openwatch.Control
import party.openwatch.EndReason
import party.openwatch.Match
import party.openwatch.MatchState
import party.openwatch.Media
import party.openwatch.MediaKind
import party.openwatch.Phase
import party.openwatch.PlayerState
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Watch together end to end on a real Open Watch Party relay (`-Ptortuga.e2e.watchRelay`): whole apps (graph, profile
 * session, player store and session, the room) on main threads of their own, fake addons whose files differ in
 * duration and size, and simulated players that play in real time ([WatchWorld]). Sam hosts with his addon's file;
 * Anna's addon has a file of the same length among others, Ben's only files of other lengths, Cleo's fails every
 * stream request, and Dana's file has the host's length but can't seek; Olly is another app.
 */
class WatchTogetherEndToEndTest {
    private val movieHost = MediaFile("host-movie.mkv", 1_000_000, 5400.0, seed = 1)
    private val movieNear = MediaFile("guest-movie-near.mkv", 1_000_500, 5430.0, seed = 2)
    private val movieMatch = MediaFile("guest-movie-match.mkv", 1_400_000, 5400.5, seed = 3)
    private val movieFar = MediaFile("guest-movie-far.mkv", 2_000_000, 5100.0, seed = 4)

    /** The host's length, in a stream without an index: it plays, but can't seek. */
    private val movieNoIndex = MediaFile("guest-movie-noindex.mkv", 1_400_100, 5400.5, seed = 5, seekable = false)

    /** Offered, but gone from its server (404): no file the world serves. */
    private val movieGone = MediaFile("guest-movie-gone.mkv", 2_500_000, 5400.0, seed = 6)

    /** The host's length, from a server that takes longer to answer than one file is waited for. */
    private val movieSlow = listOf(1_100_000, 1_200_000).mapIndexed { index, size ->
        MediaFile("guest-movie-slow-$index.mkv", size, 5400.0, seed = 11L + index, openDelay = 40.seconds)
    }

    /** A series' two episodes, as the host's and as Anna's addon have them. */
    private val hostEpisodes = listOf(MediaFile("host-e1.mkv", 800_000, 3000.0, seed = 7), MediaFile("host-e2.mkv", 810_000, 3100.0, seed = 8))
    private val annaEpisodes = listOf(MediaFile("guest-e1.mkv", 900_000, 3000.4, seed = 9), MediaFile("guest-e2.mkv", 910_000, 3100.4, seed = 10))

    private val metas = mapOf(
        MOVIE to """{"id":"$MOVIE","type":"movie","name":"$TITLE"}""",
        OTHER to """{"id":"$OTHER","type":"movie","name":"Something Else"}""",
        SHOW to """{"id":"$SHOW","type":"series","name":"The Long Show","videos":[
            {"id":"$SHOW:1:1","title":"One","season":1,"episode":1},{"id":"$SHOW:1:2","title":"Two","season":1,"episode":2}]}""",
    )

    /** The show's [episodes], in one binge group. */
    private fun episodes(episodes: List<MediaFile>) =
        episodes.withIndex().associate { (index, file) -> "$SHOW:1:${index + 1}" to listOf(Offer(file, "1080p", bingeGroup = "hd")) }

    /** The host's addon also has a live station, which can't be a room's. */
    private val hostAddon = FakeAddon(
        "host", "Host streams",
        metas + (STATION to """{"id":"$STATION","type":"movie","name":"Station","behaviorHints":{"isLive":true}}"""),
        mapOf(MOVIE to listOf(Offer(movieHost, "Host 1080p")), STATION to listOf(Offer(movieFar, "Station"))) + episodes(hostEpisodes),
    )

    /** Anna's addon: a file of the host's length among others, listed in an order the ranking overrides. */
    private val annaAddon = FakeAddon(
        "anna", "Anna streams", metas,
        mapOf(
            MOVIE to listOf(Offer(movieFar, "Anna far"), Offer(movieNear, "Anna near"), Offer(movieMatch, "Anna match")),
            OTHER to listOf(Offer(movieFar, "Something else")),
        ) + episodes(annaEpisodes),
    )

    /** Ben's addon: none of its files is within 1.5 s of the host's. */
    private val benAddon = FakeAddon("ben", "Ben streams", metas, mapOf(MOVIE to listOf(Offer(movieFar, "Ben far"), Offer(movieNear, "Ben near"))))

    /** Cleo's addon: its metas answer, every stream request fails. */
    private val cleoAddon = FakeAddon("cleo", "Cleo streams", metas, emptyMap(), streamsFail = true)

    /** Dana's addon: the host's length in a file that can't seek. */
    private val danaAddon = FakeAddon("dana", "Dana streams", metas, mapOf(MOVIE to listOf(Offer(movieNoIndex, "Dana no index"))))

    /** Finn's addon: a file of another length, then one that is gone. */
    private val finnAddon = FakeAddon("finn", "Finn streams", metas, mapOf(MOVIE to listOf(Offer(movieNear, "Finn near"), Offer(movieGone, "Finn gone"))))

    /** Ivy's addon: a file of another length, then two whose server is slow. */
    private val ivyAddon = FakeAddon(
        "ivy", "Ivy streams", metas,
        mapOf(MOVIE to listOf(Offer(movieNear, "Ivy near")) + movieSlow.map { Offer(it, "Ivy slow") }),
    )

    /** Hugo's addon: a file of another length, and a second film, each answer taking seconds. */
    private val hugoAddon = FakeAddon(
        "hugo", "Hugo streams", metas,
        mapOf(MOVIE to listOf(Offer(movieNear, "Hugo near")), OTHER to listOf(Offer(movieFar, "Something else"))),
        streamsDelay = 6.seconds,
    )

    /** Ina's addon: a file of the host's length, and the show's episodes in a binge group each, so each is picked by hand. */
    private val inaAddon = FakeAddon(
        "ina", "Ina streams", metas,
        mapOf(MOVIE to listOf(Offer(movieMatch, "Ina match"))) +
            annaEpisodes.withIndex().associate { (index, file) -> "$SHOW:1:${index + 1}" to listOf(Offer(file, "1080p", bingeGroup = "group-$index")) },
    )

    /** Jo's addon: the show's first episode only. */
    private val joAddon = FakeAddon("jo", "Jo streams", metas, mapOf("$SHOW:1:1" to listOf(Offer(annaEpisodes[0], "1080p"))))

    private fun world(test: suspend WatchWorld.() -> Unit) = runBlocking {
        WatchWorld.start(
            listOf(movieHost, movieNear, movieMatch, movieFar, movieNoIndex) + movieSlow + hostEpisodes + annaEpisodes,
            listOf(hostAddon, annaAddon, benAddon, cleoAddon, danaAddon, finnAddon, ivyAddon, hugoAddon, inaAddon, joAddon),
        ).use { it.test() }
    }

    private suspend fun WatchWorld.host(link: RelayLink? = null) = app("Sam", listOf("host"), link = link)

    /** [host] makes [next] the room's host. */
    private suspend fun WatchWorld.handOver(host: TestApp, next: TestApp) {
        val lobby = host.lobby()
        val peerId = assertNotNull(host.participant(next.name)).peerId
        host.on { lobby.makeHost(peerId) }
        until("${next.name} hosts") { next.party.isHost && !host.party.isHost }
    }

    /** [app]'s connection to the relay, which is [link], goes down. */
    private suspend fun WatchWorld.drop(link: RelayLink, app: TestApp) {
        link.cut()
        until("${app.name}'s connection down") { app.party.connection == Connection.RECONNECTING }
    }

    /** [app]'s connection comes back after [drop]. */
    private suspend fun WatchWorld.restore(link: RelayLink, app: TestApp) {
        link.mend()
        until("${app.name}'s connection back") { app.party.connection == Connection.CONNECTED }
    }

    private suspend fun WatchWorld.anna(name: String = "Anna") = app(name, listOf("anna"))

    private suspend fun WatchWorld.ben() = app("Ben", listOf("ben"))

    /**
     * The host starts a room in [mode] before playing anything, and each of [guests] joins it with the code as the
     * host's lobby shows it ("K7M-Q2X"), typed in their own lobby.
     */
    private suspend fun WatchWorld.openRoom(host: TestApp, mode: WatchControlMode, vararg guests: TestApp): String {
        host.on { host.watch.create(mode) }
        until("${host.name}'s room") { host.room != null }
        val code = host.room!!.code
        val hostLobby = host.lobby()
        until("${host.name}'s lobby shows the room") { hostLobby.state.value.room != null }
        val shown = hostLobby.state.value.room!!.code
        assertEquals(code.substring(0, 3) + "-" + code.substring(3), shown)
        for (guest in guests) {
            val guestLobby = guest.lobby()
            guest.on {
                guestLobby.setJoinText(shown.lowercase())
                guestLobby.join()
            }
            until("${guest.name} in the room") { guest.room?.code == code }
        }
        val everyone = listOf(host) + guests
        until("everyone in everyone's roster") { everyone.all { it.room?.participants?.size == everyone.size } }
        return code
    }

    /** The host plays the movie; every guest finds its file and they all play it together. */
    private suspend fun WatchWorld.playMovieTogether(host: TestApp, vararg guests: TestApp) {
        host.play("movie", MOVIE, MOVIE)
        val everyone = listOf(host) + guests
        until("everyone playing the movie together", 40.seconds) { everyone.all { it.playing() && it.attached() } && inSync(everyone) }
    }

    /** Within [TOLERANCE] of each other at one instant. */
    private fun inSync(apps: List<TestApp>) = apps.all { it.active != null } && spread(apps) <= TOLERANCE

    private fun WatchWorld.urls(vararg files: MediaFile) = files.map(::fileUrl)

    /** Plays the movie's trailer, as its page does. */
    private suspend fun TestApp.playTrailer() {
        val (meta, streams) = title("movie", MOVIE, MOVIE)
        on { session.playback.play(PlayRequest(meta, MOVIE, streams.first(), purpose = PlayPurpose.TRAILER)) }
    }

    private suspend fun TestApp.dispatch(command: PlayerCommand) = on { store.dispatch(command) }

    private suspend fun TestApp.watchCommand(command: WatchCommand) = dispatch(PlayerCommand.Watch(command))

    @Test
    fun aGuestFindsItsOwnFileByLengthAndFollowsTheHostsPlayPauseSeekAndSpeed() = world {
        val host = host()
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        val both = listOf(host, anna)
        playMovieTogether(host, anna)

        // Anna's addon: the candidate closest in size to the host's file first (30 s longer), then the one of the same
        // length; never the farthest, though it is first in her addon's list.
        assertEquals(urls(movieNear, movieMatch), anna.engine.loads, "Anna's probes")
        assertEquals(urls(movieHost), host.engine.loads)
        // The room waited for Anna's file, then started both together.
        val startSpread = both.map { it.engine.starts.first().second }.let { it.max() - it.min() }
        assertTrue(startSpread < 300_000_000, "started within 300 ms of each other: ${startSpread / 1e6} ms")

        // The descriptor: the host's file, its IMDb id, and Tortuga's own ids for a Tortuga guest.
        val media = assertNotNull(anna.party.media)
        assertEquals(MediaKind.MOVIE, media.kind)
        assertEquals(TITLE, media.title)
        assertEquals(5_400_000L, media.durationMs)
        assertEquals(MOVIE, media.ids["imdb"])
        assertEquals(movieHost.size.toLong(), media.file?.sizeBytes)
        assertEquals(movieHost.name, media.file?.name)
        assertTrue(media.ext?.containsKey("app.usetortuga") == true, "${media.ext}")
        val annaId = assertNotNull(host.participant("Anna")).peerId
        until("the host sees Anna's match") { host.participant("Anna")?.match == Match(MatchState.MATCHED, 500) }
        val hostLobby = host.lobby()
        until("the host's lobby says so") {
            hostLobby.state.value.room?.participants?.firstOrNull { it.peerId == annaId }?.status == T.watch.status.sameLength(WatchText.delta(500))
        }

        // Probing recorded nothing: Anna's trackers heard one video start (the file she plays), her stream history holds it.
        until("Anna's stream history") {
            anna.on { anna.graph.data.streamHistory.lastStream(anna.profileId, MOVIE, MOVIE) }?.stream?.behaviorHints?.filename == movieMatch.name
        }
        val heard = anna.trackerEvents()
        assertEquals(1, heard.count { it.startsWith("started") }, "Anna's trackers: $heard")

        // A guest in a host-only room can't control playback.
        assertFalse(assertNotNull(anna.store.state.value.watch).canControl)
        assertTrue(assertNotNull(host.store.state.value.watch).canControl)

        host.dispatch(PlayerCommand.Pause)
        until("Anna paused with the host") { host.paused() && anna.paused() && inSync(both) }
        until("Anna told") { anna.heard("pause", "Sam") }

        host.dispatch(PlayerCommand.Play)
        until("both playing again") { host.playing() && anna.playing() && inSync(both) }
        until("Anna told") { anna.heard("play", "Sam") }

        host.dispatch(PlayerCommand.SeekTo(1800.0))
        until("Anna at the host's new position") { anna.playing() && anna.position() in 1799.0..1815.0 && inSync(both) }
        until("Anna told") { anna.heard("seek", "Sam") }

        host.dispatch(PlayerCommand.SetSpeed(1.5))
        until("Anna at the host's speed") { anna.room?.rate == 1.5 && abs(anna.engine.state.speed - 1.5) <= 1.5 * NUDGE + 1e-6 }
        until("in sync at 1.5×") { host.playing() && anna.playing() && inSync(both) }
        until("Anna told") { anna.heard("rate", "Sam") }

        host.dispatch(PlayerCommand.SetSpeed(1.0))
        until("Anna back at 1×") { anna.room?.rate == 1.0 && abs(anna.engine.state.speed - 1.0) <= NUDGE + 1e-6 && inSync(both) }
    }

    @Test
    fun aRoomStartedOverAPausedPlayerStaysPausedUntilTheHostPlays() = world {
        val host = host()
        val anna = anna()
        host.play("movie", MOVIE, MOVIE)
        until("Sam playing alone") { host.playing() }
        host.dispatch(PlayerCommand.Pause)
        until("Sam paused") { host.paused() }
        val starts = host.engine.starts.size

        // Started from the player's options, the room shares the movie, paused where Sam left it.
        host.watchCommand(WatchCommand.Start(WatchControlMode.HOST_ONLY))
        until("the room paused on Sam's movie") { host.attached() && host.party.media != null && host.room?.phase == Phase.PAUSED }
        val code = host.room!!.code
        val annaLobby = anna.lobby()
        anna.on {
            annaLobby.setJoinText(code)
            annaLobby.join()
        }
        until("Anna paused on her file with the room", 40.seconds) { anna.attached() && anna.paused() && anna.room?.phase == Phase.PAUSED }
        assertTrue(host.paused())
        assertEquals(starts, host.engine.starts.size, "Sam's player never resumed")

        val both = listOf(host, anna)
        host.dispatch(PlayerCommand.Play)
        until("both playing together") { both.all { it.playing() } && inSync(both) }
    }

    @Test
    fun aGuestWithoutAFileOfTheSameLengthIsAskedAndPlaysTheClosestAnywayWithAnOffset() = world {
        val host = host()
        val ben = ben()
        openRoom(host, WatchControlMode.HOST_ONLY, ben)
        val both = listOf(host, ben)
        host.play("movie", MOVIE, MOVIE)

        // Neither of Ben's files is within 1.5 s of the host's: he is asked about the closest, 30 s longer.
        until("Ben asked") { ben.prompt() != null }
        val prompt = assertNotNull(ben.prompt())
        assertEquals(T.watch.player.longer(WatchText.delta(30_000), isolate("Sam")), prompt.message)
        assertEquals(listOf(WatchCommand.PlayAnyway, WatchCommand.ChooseStream, WatchCommand.DontPlay), prompt.actions.map { it.command })
        assertEquals(urls(movieNear, movieFar), ben.engine.loads, "both opened, the closer in size first")
        assertTrue(ben.engine.state.paused)
        assertFalse(ben.attached())
        // The room waits for his answer.
        val benId = assertNotNull(host.participant("Ben")).peerId
        until("the room waiting for Ben") { host.room?.phase == Phase.WAITING && host.room?.waitingOn == listOf(benId) }
        assertFalse(host.playing())

        // Play anyway: he plays the closest file with the room.
        ben.watchCommand(prompt.actions.first { it.command == WatchCommand.PlayAnyway }.command)
        until("both playing together") { host.playing() && ben.playing() && ben.plays(movieNear) && ben.attached() && inSync(both) }
        until("the prompt gone") { ben.prompt() == null }
        assertEquals(urls(movieNear, movieFar, movieNear), ben.engine.loads)
        until("the host sees Ben's mismatch") { host.participant("Ben")?.match == Match(MatchState.MISMATCHED, 30_000) }
        val hostLobby = host.lobby()
        until("the host's lobby says so") {
            hostLobby.state.value.room?.participants?.firstOrNull { it.peerId == benId }?.status == T.watch.status.longer(WatchText.delta(30_000))
        }

        // His file starts later: the offset panel moves him 5 s ahead of the room...
        until("Ben's offset panel") { ben.store.state.value.watch?.offset != null }
        val offset = assertNotNull(ben.store.state.value.watch?.offset)
        assertEquals(WatchText.signedDelta(0), offset.value)
        val ahead = offset.actions.single { it.command == WatchCommand.NudgeOffset(5_000) }
        ben.watchCommand(ahead.command)
        until("Ben 5 s ahead of the host") {
            ben.party.offsetMs == 5_000L && host.playing() && ben.playing() && abs(ben.position() - host.position() - 5.0) <= TOLERANCE
        }
        until("the host sees his offset") { host.participant("Ben")?.offsetMs == 5_000L }
        until("the host's lobby shows it") {
            hostLobby.state.value.room?.participants?.firstOrNull { it.peerId == benId }?.offset == T.watch.status.offset(WatchText.signedDelta(5_000))
        }
        until("Ben's panel shows it") { ben.store.state.value.watch?.offset?.value == WatchText.signedDelta(5_000) }

        // ...and Reset puts him back in step.
        ben.watchCommand(WatchCommand.ResetOffset)
        until("Ben back in step") { ben.party.offsetMs == 0L && host.participant("Ben")?.offsetMs == 0L && ben.playing() && inSync(both) }
    }

    @Test
    fun aGuestWhoDoesntPlayTheClosestFileDoesntHoldTheRoomAndAStreamPickedByHandBecomesItsFile() = world {
        val host = host()
        val ben = ben()
        openRoom(host, WatchControlMode.HOST_ONLY, ben)
        val both = listOf(host, ben)
        host.play("movie", MOVIE, MOVIE)

        until("Ben asked") { ben.prompt()?.actions?.any { it.command == WatchCommand.DontPlay } == true }
        ben.watchCommand(WatchCommand.DontPlay)
        until("the room playing without him") { host.playing() && host.room?.phase == Phase.PLAYING }
        until("the host sees he declined") { host.participant("Ben")?.match?.state == MatchState.UNAVAILABLE }
        until("Ben told what he declined") { ben.prompt()?.message == T.watch.player.declined(isolate(TITLE)) }
        assertEquals(listOf(WatchCommand.ChooseStream), ben.prompt()!!.actions.map { it.command })
        assertFalse(ben.attached())
        assertEquals(emptyList(), ben.trackerEvents(), "nothing of his recorded")
        val hostLobby = host.lobby()
        val benId = assertNotNull(host.participant("Ben")).peerId
        until("the host's lobby says so") { hostLobby.state.value.room?.participants?.firstOrNull { it.peerId == benId }?.status == T.watch.status.declined }

        // Choose another stream: the Streams sheet over the player, where the stream he picks (300 s shorter, which the
        // room never offered him) becomes his file.
        ben.watchCommand(WatchCommand.ChooseStream)
        assertEquals(Route.Streams("movie", MOVIE, MOVIE), ben.on { ben.session.navigator.current })
        val (meta, streams) = ben.title("movie", MOVIE, MOVIE)
        val far = streams.single { it.stream.behaviorHints.filename == movieFar.name }
        ben.on { ben.session.playback.play(PlayRequest(meta, MOVIE, far)) }
        until("Ben playing his pick with the room") { ben.plays(movieFar) && ben.playing() && ben.attached() && inSync(both) }
        assertEquals(Route.Player, ben.on { ben.session.navigator.current })
        assertEquals(urls(movieNear, movieFar, movieFar), ben.engine.loads, "the two probes, then his pick")
        assertEquals(movieFar.name, ben.party.choice?.ref?.choice?.stream?.behaviorHints?.filename)
        until("the host sees his pick") { host.participant("Ben")?.match == Match(MatchState.MISMATCHED, -300_000) }
        until("no prompt") { ben.prompt() == null }
        until("his pick recorded") { ben.trackerEvents().count { it.startsWith("started") } == 1 }
    }

    @Test
    fun aNewHostKeepsTheRoomsMediaAndTheFormerHostRejoinsWithItsOwnFile() = world {
        val host = host()
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        val both = listOf(host, anna)
        playMovieTogether(host, anna)
        val epoch = host.room!!.epoch

        val hostLobby = host.lobby()
        val annaId = assertNotNull(host.participant("Anna")).peerId
        until("Anna can be made host") { hostLobby.state.value.room?.participants?.firstOrNull { it.peerId == annaId }?.canMakeHost == true }
        host.on { hostLobby.makeHost(annaId) }
        until("Anna hosts") { anna.party.isHost && !host.party.isHost && host.room?.participants?.single { it.host }?.peerId == annaId }

        // The room's media stays: the same epoch, Anna's own file plays on, and Sam plays his as the room's media.
        assertEquals(epoch, anna.room!!.epoch)
        until("both playing on together") { host.playing() && anna.playing() && host.attached() && anna.attached() && inSync(both) }
        assertEquals(urls(movieNear, movieMatch), anna.engine.loads)
        assertEquals(urls(movieHost), host.engine.loads)
        assertEquals(movieHost.name, host.party.choice?.ref?.choice?.stream?.behaviorHints?.filename)
        assertEquals(5_400_000L, anna.party.media?.durationMs)

        // Anna controls the room now.
        until("Anna's player lets her control") { anna.store.state.value.watch?.canControl == true }
        anna.dispatch(PlayerCommand.Pause)
        until("Sam paused by Anna") { host.paused() && anna.paused() && inSync(both) }
        until("Sam told") { host.heard("pause", "Anna") }
        anna.dispatch(PlayerCommand.Play)
        until("both playing again") { host.playing() && anna.playing() && inSync(both) }

        // Sam leaves the player: the room plays on with Anna, and his lobby offers the way back.
        host.on { host.session.navigator.pop(Route.Player) }
        until("Sam out of the player") { host.active == null }
        until("the room sees him out of it") { anna.participant("Sam")?.player == PlayerState.IDLE }
        until("his lobby offers to join playback") { hostLobby.state.value.room?.joinPlayback == T.watch.room.joinPlayback }
        assertTrue(anna.playing())

        // Join playback: his own file again, with the room, nothing searched.
        host.on { hostLobby.joinPlayback() }
        until("Sam back with his file") { host.plays(movieHost) && host.playing() && host.attached() && inSync(both) }
        assertEquals(urls(movieHost), host.engine.loads)
        assertEquals(epoch, host.room!!.epoch)
        until("his lobby without the way back") { hostLobby.state.value.room?.let { it.joinPlayback == null } == true }
    }

    @Test
    fun theHostRemovesAGuest() = world {
        val host = host()
        val anna = anna()
        val ben = ben()
        openRoom(host, WatchControlMode.HOST_ONLY, anna, ben)
        val hostLobby = host.lobby()
        val annaLobby = anna.lobby()
        val benLobby = ben.lobby()
        val benId = assertNotNull(host.participant("Ben")).peerId

        // Only the host may remove someone, and not itself.
        until("the host's lobby offers to remove Anna and Ben") {
            hostLobby.state.value.room?.participants?.map { it.kick != null } == listOf(false, true, true)
        }
        until("Anna's lobby offers nothing of the kind") {
            annaLobby.state.value.room?.participants?.let { list -> list.size == 3 && list.none { it.kick != null } } == true
        }

        host.on { hostLobby.kick(benId) }
        until("Ben out of the room") { ben.room == null && ben.state.failure == WatchFailure.KICKED }
        assertEquals(EndReason.KICKED, ben.party.endReason)
        until("Ben's lobby says why") { benLobby.state.value.room == null && benLobby.state.value.failure == T.watch.failure.kicked }
        until("the room goes on without him") {
            listOf(host, anna).all { app -> app.room?.participants?.map { it.name } == listOf("Sam", "Anna") }
        }
        assertNull(host.state.failure)
        assertNull(anna.state.failure)
    }

    @Test
    fun aLeavingHostHandsTheRoomOnAndEndEndsItForEveryone() = world {
        val host = host()
        val anna = anna()
        val ben = anna("Ben")
        val code = openRoom(host, WatchControlMode.HOST_ONLY, anna)

        // Ben joins with the invite link the host shares (its relay with it).
        val hostLobby = host.lobby()
        val invite = assertNotNull(hostLobby.state.value.room).inviteUrl
        assertTrue(invite.startsWith("tortuga://watch?code=$code&relay="), invite)
        assertTrue(ben.on { ben.session.openIncomingLink(invite) })
        until("Ben in the room") { ben.room?.code == code && host.room?.participants?.size == 3 && anna.room?.participants?.size == 3 }
        playMovieTogether(host, anna, ben)
        val epoch = host.room!!.epoch

        val hostRoom = assertNotNull(hostLobby.state.value.room)
        assertEquals(T.watch.room.leave, hostRoom.leave.label)
        assertEquals(T.watch.room.end, hostRoom.end?.label)
        val annaLobby = anna.lobby()
        until("a guest's lobby has Leave only") { annaLobby.state.value.room?.let { it.end == null && it.leave.label == T.watch.room.leave } == true }

        // Leave: Sam goes, and the room goes on with Anna, next in join order, as host and its media as it was.
        host.on { hostLobby.leave() }
        until("Sam out of the room") { host.room == null && host.party.endReason == EndReason.LEFT }
        assertNull(host.state.failure)
        until("Anna hosts") {
            anna.party.isHost && ben.room?.participants?.map { it.name } == listOf("Anna", "Ben") &&
                ben.room?.participants?.single { it.host }?.name == "Anna"
        }
        assertEquals(epoch, anna.room!!.epoch)
        until("Anna and Ben play on together") { anna.playing() && ben.playing() && inSync(listOf(anna, ben)) }
        until("Anna's lobby offers End now") { annaLobby.state.value.room?.end != null }

        // End: Anna ends the room for everyone.
        anna.on { annaLobby.end() }
        until("the room over for Ben") { ben.room == null && ben.state.failure == WatchFailure.ENDED }
        until("and for Anna, who has nothing to be told") { anna.room == null && anna.party.endReason == EndReason.ENDED }
        assertNull(anna.state.failure)
        val benLobby = ben.lobby()
        until("Ben's lobby says the host ended it") { benLobby.state.value.failure == T.watch.failure.ended }

        // The relay forgot the code.
        ben.on {
            benLobby.dismissFailure()
            benLobby.setJoinText(code)
            benLobby.join()
        }
        until("no such room") { ben.state.failure == WatchFailure.ROOM_NOT_FOUND }
        until("Ben's lobby says so") { benLobby.state.value.failure == T.watch.failure.roomNotFound }
        assertEquals(code, benLobby.state.value.joinText, "the code stays to correct")
    }

    @Test
    fun aGuestFindsItsFileForAnotherAppsDescriptorWithOnlyAnImdbId() = world {
        val anna = anna()
        val olly = other("Olly", "Example/1.0")
        // Another app hosts, out of its player: the room never waits for it.
        val code = olly.on { create().also { detachPlayer() } }
        val annaLobby = anna.lobby()
        anna.on {
            annaLobby.setJoinText(code)
            annaLobby.join()
        }
        until("Anna in Olly's room") { anna.room?.code == code && olly.state.room?.participants?.size == 2 }
        assertEquals("Example/1.0", anna.participant("Olly")?.client)

        // Its descriptor: a movie's IMDb id and length, nothing else.
        olly.on { setMedia(Media(kind = MediaKind.MOVIE, title = TITLE, durationMs = 5_400_000, ids = mapOf("imdb" to MOVIE)), "olly's file") }
        until("Anna playing her file of it", 40.seconds) { anna.plays(movieMatch) && anna.playing() && anna.attached() }
        // No host file to compare sizes with: her own order, until the one of the same length.
        assertEquals(urls(movieFar, movieNear, movieMatch), anna.engine.loads, "Anna's probes")
        assertEquals("movie", anna.state.media?.type)
        assertEquals(MOVIE, anna.state.media?.metaId)
        until("Anna in step with the room") { abs(anna.position() - olly.roomPosition()) <= TOLERANCE }
        until("Olly sees Anna's match") { olly.participant("Anna")?.match == Match(MatchState.MATCHED, 500) }
        until("Anna's lobby names the title") { annaLobby.state.value.room?.nowPlaying == T.watch.room.nowPlaying(isolate(TITLE)) }

        // The other app's controls move her too.
        olly.on { pause() }
        until("Anna paused with the room") {
            anna.paused() && olly.state.room?.phase == Phase.PAUSED && abs(anna.position() - olly.roomPosition()) <= TOLERANCE
        }
        until("Anna told") { anna.heard("pause", "Olly") }
        olly.on {
            seek(1_200_000)
            play()
        }
        until("Anna playing from the room's new position") {
            anna.playing() && anna.position() in 1199.0..1215.0 && abs(anna.position() - olly.roomPosition()) <= TOLERANCE
        }
    }

    /**
     * A guest's call (the system's pause) pauses her device alone: her player leaves the room's playback, which plays on
     * without waiting for her. Each reason to stay out of it holds on its own: back in sight during the call she stays
     * out, and with the call over (the system's resume) while the app is out of sight she stays out until it is in
     * sight, then catches up with the room. After another stop (headphones gone) her own Play catches her up.
     */
    @Test
    fun aGuestsCallPausesHerAloneUntilBothTheCallAndTheAppComeBack() = world {
        val host = host()
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        val both = listOf(host, anna)
        playMovieTogether(host, anna)
        anna.on { anna.graph.setWindowVisible(true) }
        fun away() = anna.watch.playback.away.value
        // 3 s on: past the 2 s behind which the SDK seeks a player to the room rather than nudging its speed.
        suspend fun roomPlaysOn(what: String) {
            val from = host.position()
            until(what) { host.playing() && host.room?.phase == Phase.PLAYING && host.position() > from + 3 }
        }

        anna.dispatch(PlayerCommand.SystemPause)
        until("Anna paused alone, out of the room's playback") { anna.paused() && !anna.attached() }
        val pausedAt = anna.position()
        roomPlaysOn("the room playing on without her")
        assertTrue(anna.paused() && !anna.attached() && anna.position() == pausedAt, "Anna stays paused where she was")
        assertEquals(T.watch.player.pausedHere, anna.store.state.value.watch?.pausedHere)
        assertTrue(host.heard("pause", "Anna").not(), "the room heard no pause of hers")

        anna.on { anna.graph.setWindowVisible(false) }
        until("Anna out of sight") { WatchPlayback.Away.OUT_OF_SIGHT in away() }
        anna.on { anna.graph.setWindowVisible(true) }
        until("Anna in sight again") { WatchPlayback.Away.OUT_OF_SIGHT !in away() }
        roomPlaysOn("the room on further")
        assertTrue(anna.paused() && !anna.attached(), "in sight during the call, Anna stays out of the room's playback")

        anna.on { anna.graph.setWindowVisible(false) }
        until("Anna out of sight") { WatchPlayback.Away.OUT_OF_SIGHT in away() }
        anna.dispatch(PlayerCommand.SystemResume)
        until("the call over") { WatchPlayback.Away.STOPPED !in away() }
        roomPlaysOn("the room on further")
        assertTrue(anna.paused() && !anna.attached(), "the call over out of sight, Anna stays out of the room's playback")
        anna.on { anna.graph.setWindowVisible(true) }
        until("Anna caught up with the room") { anna.attached() && anna.playing() && inSync(both) }

        anna.dispatch(PlayerCommand.SystemPause)
        until("Anna paused alone again") { anna.paused() && !anna.attached() }
        roomPlaysOn("the room playing on without her")
        anna.dispatch(PlayerCommand.TogglePause)
        until("her Play caught her up") { anna.attached() && anna.playing() && inSync(both) }

        // Join playback, from the room, is her Play too.
        anna.dispatch(PlayerCommand.SystemPause)
        until("Anna paused alone once more") { anna.paused() && !anna.attached() }
        val annaLobby = anna.lobby()
        anna.on { annaLobby.joinPlayback() }
        until("Join playback caught her up") { anna.attached() && anna.playing() && inSync(both) }
        assertTrue(host.heard("pause", "Anna").not() && host.heard("play", "Anna").not(), "the room heard nothing of hers")
    }

    /**
     * The host's phone locks while the film plays (Android's engine pauses for its lost Surface), and its headphones go
     * meanwhile: the system's pause as the app comes back, before the room has the player again, pauses the host's device
     * alone. It stays paused in sight while the room plays on; the host's Play catches it up.
     */
    @Test
    fun aStopOutOfSightKeepsTheHostPausedOnceBackInSight() = world {
        val host = host()
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        val both = listOf(host, anna)
        playMovieTogether(host, anna)
        host.on { host.graph.setWindowVisible(true) }
        host.on {
            host.graph.setWindowVisible(false)
            host.engine.setPaused(true)
        }
        until("the host out of the room's playback") { !host.attached() && host.paused() }

        host.on {
            host.graph.setWindowVisible(true)
            host.store.dispatch(PlayerCommand.SystemPause)
        }
        until("the host in sight again") { WatchPlayback.Away.OUT_OF_SIGHT !in host.watch.playback.away.value }
        val from = anna.position()
        until("the room playing on without the host") { anna.playing() && anna.room?.phase == Phase.PLAYING && anna.position() > from + 3 }
        assertTrue(host.paused() && !host.attached(), "the host stays paused")
        assertEquals(T.watch.player.pausedHere, host.store.state.value.watch?.pausedHere)
        assertFalse(anna.heard("pause", "Sam"), "the room heard no pause of the host's")

        host.dispatch(PlayerCommand.TogglePause)
        until("the host's Play caught it up") { host.attached() && host.playing() && inSync(both) }
    }

    /**
     * The host paused the room before leaving the app, and the headphones went meanwhile: nothing plays on without the
     * host, so the system's pause as the app comes back leaves the host in the room, whose next seek and Play are
     * everyone's.
     */
    @Test
    fun aStopOutOfSightLeavesTheHostInARoomThatIsPaused() = world {
        val host = host()
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        val both = listOf(host, anna)
        playMovieTogether(host, anna)
        host.on { host.graph.setWindowVisible(true) }
        host.dispatch(PlayerCommand.Pause)
        until("the room paused") { both.all { it.paused() && it.room?.phase == Phase.PAUSED } }
        host.on { host.graph.setWindowVisible(false) }
        until("the host out of the room's playback") { !host.attached() }

        host.on {
            host.graph.setWindowVisible(true)
            host.store.dispatch(PlayerCommand.SystemPause)
        }
        until("the host back in the room's playback") { host.attached() }
        assertTrue(host.paused(), "the host stays paused")
        assertNull(host.store.state.value.watch?.pausedHere)

        host.dispatch(PlayerCommand.SeekTo(600.0))
        until("Anna at the host's new position") { both.all { it.paused() && it.position() in 599.0..601.0 } }
        host.dispatch(PlayerCommand.TogglePause)
        until("both playing from there") { both.all { it.playing() && it.position() in 599.0..615.0 } && inSync(both) }
    }

    /**
     * The host's sound goes on while the app is out of sight (an iPhone locked), and a call or the headphones going stop
     * it there: the call's end, or one Play, plays the host's device again at once, out of the room's playback, which
     * catches it up in sight.
     */
    @Test
    fun aStopOutOfSightEndsThereForTheHost() = world {
        val host = host()
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        playMovieTogether(host, anna)
        host.on { host.graph.setWindowVisible(true) }
        host.on { host.graph.setWindowVisible(false) }
        until("the host out of the room's playback, playing") { !host.attached() && host.playing() }

        for (resume in listOf(PlayerCommand.SystemResume, PlayerCommand.TogglePause)) {
            host.dispatch(PlayerCommand.SystemPause)
            until("the host paused") { host.paused() }
            host.dispatch(resume)
            until("the host playing again after $resume") { host.playing() }
            assertFalse(host.attached(), "still out of sight")
        }
        assertFalse(anna.heard("pause", "Sam"), "the room heard no pause of the host's")

        host.on { host.graph.setWindowVisible(true) }
        until("the host caught up with the room") { host.attached() && host.playing() && inSync(listOf(host, anna)) }
    }

    /**
     * A host's live stream is never the room's, so nothing plays on without it: stopped out of sight it is only paused,
     * with no word of a room to catch up with, and its Play plays it.
     */
    @Test
    fun aHostsLiveStreamStoppedOutOfSightIsOnlyPaused() = world {
        val host = host()
        openRoom(host, WatchControlMode.HOST_ONLY)
        host.play("movie", STATION, STATION)
        until("the station playing", 40.seconds) { host.playing() && host.state.failure == WatchFailure.LIVE }
        host.on { host.graph.setWindowVisible(true) }
        host.on { host.graph.setWindowVisible(false) }
        until("the host out of sight") { WatchPlayback.Away.OUT_OF_SIGHT in host.watch.playback.away.value }

        host.dispatch(PlayerCommand.SystemPause)
        until("the station paused") { host.paused() }
        host.on { host.graph.setWindowVisible(true) }
        until("nothing keeping the host out of the room's playback") { host.watch.playback.away.value.isEmpty() }
        assertNull(host.store.state.value.watch?.pausedHere)
        host.dispatch(PlayerCommand.TogglePause)
        until("the station playing again") { host.playing() }
    }

    /**
     * A guest whose file fails for good leaves the room's playback: the room plays on without holding anyone for her, and
     * Join playback brings her back with the room.
     */
    @Test
    fun aGuestWhoseFileFailsLeavesTheRoomsPlaybackAndJoinsAgain() = world {
        val host = host()
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        val both = listOf(host, anna)
        playMovieTogether(host, anna)
        val annaId = assertNotNull(host.participant("Anna")).peerId

        anna.on { anna.engine.fail() }
        until("Anna's failed file out of the room's playback") { !anna.attached() }
        until("the room sees her out of it") { host.participant("Anna")?.player == PlayerState.IDLE }

        // A pause and a play hold the room for every attached player: not for her.
        host.dispatch(PlayerCommand.Pause)
        until("the room paused") { host.paused() && host.room?.phase == Phase.PAUSED }
        host.dispatch(PlayerCommand.Play)
        until("the room playing again at once", 5.seconds) { host.playing() && host.room?.phase == Phase.PLAYING }
        assertFalse(annaId in host.room!!.waitingOn)

        val annaLobby = anna.lobby()
        until("her lobby offers to join playback") { annaLobby.state.value.room?.joinPlayback == T.watch.room.joinPlayback }
        anna.on { annaLobby.joinPlayback() }
        until("Anna back with the room", 40.seconds) { anna.plays(movieMatch) && anna.attached() && anna.playing() && inSync(both) }
    }

    /**
     * A player whose file failed, stopped here by the system's pause as the app comes back in sight (its headphones went
     * meanwhile), is back with the room once the viewer has a file open here again: the host's and the guest's retry,
     * the guest's Join playback, and a stream the host picks in the sheet over its player.
     */
    @Test
    fun aFileOpenedAfterAFailureAndAStopIsBackWithTheRoom() = world {
        val host = host()
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        val both = listOf(host, anna)
        playMovieTogether(host, anna)
        both.forEach { app -> app.on { app.graph.setWindowVisible(true) } }
        suspend fun failsAndStops(app: TestApp) {
            fun away() = app.watch.playback.away.value
            app.on { app.engine.fail() }
            until("${app.name}'s file failed") { WatchPlayback.Away.FAILED in away() }
            app.on { app.graph.setWindowVisible(false) }
            until("${app.name} out of sight") { WatchPlayback.Away.OUT_OF_SIGHT in away() }
            app.on {
                app.graph.setWindowVisible(true)
                app.store.dispatch(PlayerCommand.SystemPause)
            }
            until("${app.name} stopped here, in sight") { away() == setOf(WatchPlayback.Away.FAILED, WatchPlayback.Away.STOPPED) }
        }
        suspend fun backWithTheRoom(app: TestApp, how: String) {
            until("${app.name} back with the room by $how", 40.seconds) { both.all { it.attached() && it.playing() } && inSync(both) }
            assertNull(app.store.state.value.watch?.pausedHere, how)
        }

        for (app in both) {
            failsAndStops(app)
            app.dispatch(PlayerCommand.Retry)
            backWithTheRoom(app, "Retry")
        }

        failsAndStops(anna)
        anna.watchCommand(WatchCommand.JoinPlayback)
        backWithTheRoom(anna, "Join playback")

        failsAndStops(host)
        val playback = host.active
        host.on { playback!!.session.chooseStream() }
        until("the sheet over the host's player") { host.session.navigator.current is Route.Streams }
        host.play("movie", MOVIE, MOVIE)
        assertSame(playback, host.active, "the pick plays in the same player")
        backWithTheRoom(host, "a stream picked")

        host.dispatch(PlayerCommand.TogglePause)
        until("the host's Pause is the room's") { both.all { it.paused() } }
    }

    /**
     * A recent room the relay forgot (everyone left) is made again under its code, with this device as host in the
     * control mode it had and its open file as the room's media; a guest then joins it by that code.
     */
    @Test
    fun anEndedRecentRoomIsMadeAgainUnderItsCode() = world {
        val host = host()
        val anna = anna()
        host.play("movie", MOVIE, MOVIE)
        until("Sam playing alone") { host.playing() }
        host.watchCommand(WatchCommand.Start(WatchControlMode.ANYONE))
        until("Sam's room") { host.room != null && host.party.media != null }
        val code = host.room!!.code
        until("the room remembered with its control mode") {
            host.watch.recentRooms.value.firstOrNull()?.let { it.code == code && it.anyoneControls } == true
        }

        val hostLobby = host.lobby()
        host.on { hostLobby.leave() }
        until("Sam out of the room") { host.room == null }
        val recent = host.watch.recentRooms.value.first { it.code == code }
        host.on { host.watch.enter(recent) }
        until("the room made again under its code") { host.room?.code == code && host.party.isHost }
        assertNull(host.state.failure)
        until("in its control mode, sharing Sam's movie") {
            host.room?.control == Control.EVERYONE && host.party.media?.title == TITLE && host.attached()
        }

        val annaLobby = anna.lobby()
        anna.on {
            annaLobby.setJoinText(code)
            annaLobby.join()
        }
        until("Anna on her file in the room made again", 40.seconds) { anna.room?.code == code && anna.attached() }
        host.dispatch(PlayerCommand.Play)
        until("both playing together") { host.playing() && anna.playing() && inSync(listOf(host, anna)) }
    }

    /** A guest whose addons failed is told the search failed, not that none of them has a stream. */
    @Test
    fun aGuestWhoseAddonsFailedIsToldTheSearchFailed() = world {
        val host = host()
        val cleo = app("Cleo", listOf("cleo"))
        openRoom(host, WatchControlMode.HOST_ONLY, cleo)
        host.play("movie", MOVIE, MOVIE)

        until("Cleo found nothing", 40.seconds) { cleo.party.match?.state == MatchState.UNAVAILABLE && cleo.prompt() != null }
        val message = assertNotNull(cleo.prompt()).message
        assertTrue(TITLE in message, message)
        assertNotEquals(T.watch.player.noStream(isolate(TITLE)), message)
        val cleoLobby = cleo.lobby()
        until("her row in the room") { cleoLobby.state.value.room?.participants?.single { it.isYou }?.status != null }
        assertNotEquals(T.watch.status.noStream, cleoLobby.state.value.room!!.participants.single { it.isYou }.status)
    }

    /**
     * A guest's file that plays but can't seek follows the room by its speed alone: the room's seeks don't reach it,
     * and it speeds up to catch up instead.
     */
    @Test
    fun aFileThatCantSeekFollowsTheRoomBySpeedAlone() = world {
        val host = host()
        val dana = app("Dana", listOf("dana"))
        openRoom(host, WatchControlMode.HOST_ONLY, dana)
        playMovieTogether(host, dana)
        assertTrue(dana.plays(movieNoIndex))
        val seeks = dana.engine.seeks.size

        host.dispatch(PlayerCommand.SeekTo(60.0))
        until("Dana catching up by speed") { dana.attached() && dana.playing() && dana.engine.state.speed > 1.0 + NUDGE / 2 }
        assertEquals(seeks, dana.engine.seeks.size, "no seek asked of a file that can't seek")
    }

    /** The host's next episode starts at its own start for everyone, not where the last one was left. */
    @Test
    fun theHostsNextEpisodeStartsAtItsStartForEveryone() = world {
        val host = host()
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        val both = listOf(host, anna)
        host.play("series", SHOW, "$SHOW:1:1")
        until("both on the first episode", 40.seconds) { both.all { it.playing() && it.attached() } && anna.plays(annaEpisodes[0]) && inSync(both) }
        host.dispatch(PlayerCommand.SeekTo(1800.0))
        until("both half an hour in") { both.all { it.playing() && it.position() > 1799 } && inSync(both) }

        host.dispatch(PlayerCommand.NextEpisode)
        until("both on the second episode", 40.seconds) {
            host.plays(hostEpisodes[1]) && anna.plays(annaEpisodes[1]) && both.all { it.playing() && it.attached() } && inSync(both)
        }
        assertEquals("$SHOW:1:2", anna.state.media?.videoId)
        assertTrue(host.position() < 60, "the second episode at ${host.position()} s")
    }

    /**
     * A guest without a file who becomes host keeps the room's film, which plays on for the others; the stream it picks
     * then plays with them.
     */
    @Test
    fun aHostWithoutAFileKeepsTheRoomsFilmAndPicksItsOwnFile() = world {
        val host = host()
        val anna = anna()
        val ben = ben()
        openRoom(host, WatchControlMode.HOST_ONLY, anna, ben)
        host.play("movie", MOVIE, MOVIE)
        until("Ben asked", 40.seconds) { ben.prompt()?.actions?.any { it.command == WatchCommand.DontPlay } == true }
        ben.watchCommand(WatchCommand.DontPlay)
        until("the others playing") { host.playing() && anna.playing() && anna.attached() }
        val epoch = host.room!!.epoch

        handOver(host, ben)
        val from = host.position()
        until("the others playing on") { host.playing() && anna.playing() && host.position() > from + 3 }
        assertEquals(epoch, ben.room!!.epoch)
        assertFalse(ben.attached())
        assertEquals(listOf(WatchCommand.ChooseStream), ben.prompt()?.actions?.map { it.command })

        val (meta, streams) = ben.title("movie", MOVIE, MOVIE)
        ben.on { ben.session.playback.play(PlayRequest(meta, MOVIE, streams.single { it.stream.behaviorHints.filename == movieFar.name })) }
        until("Ben playing his pick with the room") { ben.plays(movieFar) && ben.playing() && ben.attached() && inSync(listOf(host, anna, ben)) }
        assertEquals(epoch, anna.room!!.epoch, "the room's film is still Sam's")
    }

    /**
     * A guest made host while its search for the room's film runs opens another film: the search leaves it alone, no
     * question about the room's film covers it, and it becomes the room's.
     */
    @Test
    fun aFilmANewHostOpensDuringItsSearchStaysAndBecomesTheRooms() = world {
        val host = host()
        val hugo = app("Hugo", listOf("hugo"))
        openRoom(host, WatchControlMode.HOST_ONLY, hugo)
        val (meta, streams) = hugo.title("movie", OTHER, OTHER)
        host.play("movie", MOVIE, MOVIE)
        until("Hugo searching") { hugo.party.match?.state == MatchState.SEARCHING && hugo.active != null }

        handOver(host, hugo)
        hugo.leavePlayer()
        hugo.openDelay = 12.seconds
        hugo.on { hugo.session.playback.play(PlayRequest(meta, OTHER, streams.single())) }
        until("his film shared", 30.seconds) {
            val watch = hugo.active?.store?.state?.value?.watch
            assertNull(watch?.prompt)
            assertNull(watch?.matching)
            host.party.media?.title == "Something Else"
        }
        until("his film in the room") { hugo.attached() }
        assertEquals(urls(movieFar), hugo.engine.loads)
    }

    /** What a guest plays beside the room stays its own when it becomes host. */
    @Test
    fun aPrivatePlaybackIsNotSharedByBecomingHost() = world {
        val host = host()
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        playMovieTogether(host, anna)
        val epoch = host.room!!.epoch
        anna.leavePlayer()
        anna.play("movie", OTHER, OTHER)
        until("Anna watching something else") { anna.playing() && !anna.attached() }

        handOver(host, anna)
        val from = host.position()
        until("Sam playing on") { host.playing() && host.position() > from + 3 }
        anna.leavePlayer()
        until("Sam playing on still") { host.playing() && host.position() > from + 5 }
        assertEquals(epoch, host.room!!.epoch)
        assertEquals(TITLE, host.party.media?.title)
    }

    /** What a new host out of the room's player opens and closes again, a trailer or a film that never opened, doesn't end the room's film. */
    @Test
    fun whatANewHostClosesBesideTheRoomLeavesTheRoomsFilm() = world {
        val host = host()
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        playMovieTogether(host, anna)
        val epoch = host.room!!.epoch
        anna.leavePlayer()
        handOver(host, anna)

        suspend fun samPlaysOn(what: String) {
            val from = host.position()
            until("Sam playing on after $what") { host.playing() && host.position() > from + 3 }
            assertEquals(epoch, host.room!!.epoch)
            assertEquals(TITLE, host.party.media?.title)
        }
        anna.playTrailer()
        until("Anna's trailer playing") { anna.playing() }
        anna.leavePlayer()
        samPlaysOn("her trailer")

        anna.openDelay = 30.seconds
        anna.play("movie", OTHER, OTHER)
        until("Anna's film loading") { anna.plays(movieFar) }
        anna.leavePlayer()
        samPlaysOn("her film that never opened")
    }

    /**
     * A new host's trailer beside the room's film, stopped by the system out of sight, is only paused: there is no room to
     * catch up with, and its seek and Play are its own.
     */
    @Test
    fun aNewHostsTrailerStoppedOutOfSightIsOnlyPaused() = world {
        val host = host()
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        playMovieTogether(host, anna)
        anna.leavePlayer()
        handOver(host, anna)
        anna.playTrailer()
        until("Anna's trailer playing") { anna.playing() }
        anna.on { anna.graph.setWindowVisible(true) }
        anna.on { anna.graph.setWindowVisible(false) }
        until("Anna out of sight") { WatchPlayback.Away.OUT_OF_SIGHT in anna.watch.playback.away.value }

        anna.dispatch(PlayerCommand.SystemPause)
        until("the trailer paused") { anna.paused() }
        anna.on { anna.graph.setWindowVisible(true) }
        until("Anna in sight again") { anna.watch.playback.away.value.isEmpty() }
        assertNull(anna.store.state.value.watch?.pausedHere)
        anna.dispatch(PlayerCommand.SeekTo(600.0))
        until("the trailer ten minutes in") { anna.position() >= 600 }
        anna.dispatch(PlayerCommand.Play)
        until("the trailer playing again") { anna.playing() }
        assertTrue(host.playing(), "Sam plays on")
    }

    /**
     * The host who shared the film gives the role away, leaves the player and is made host again: what it opens and closes
     * out of the room's playback doesn't end its film for the others, and leaving the room's player does.
     */
    @Test
    fun aHostBackInItsRoleOutsideThePlayerLeavesItsFilmToTheOthers() = world {
        val host = host()
        val anna = anna()
        val ada = anna("Ada")
        openRoom(host, WatchControlMode.HOST_ONLY, anna, ada)
        playMovieTogether(host, anna, ada)
        val epoch = host.room!!.epoch
        handOver(host, anna)
        host.leavePlayer()
        handOver(anna, host)

        suspend fun theOthersPlayOn(what: String) {
            val from = ada.position()
            until("Anna and Ada playing on after $what") { listOf(anna, ada).all { it.playing() } && ada.position() > from + 3 }
            assertEquals(epoch, ada.room!!.epoch)
        }
        host.playTrailer()
        until("Sam's trailer playing") { host.playing() }
        host.leavePlayer()
        theOthersPlayOn("his trailer")

        host.openDelay = 30.seconds
        host.play("series", SHOW, "$SHOW:1:1")
        until("Sam's episode loading") { host.plays(hostEpisodes[0]) }
        host.leavePlayer()
        theOthersPlayOn("his episode that never opened")

        host.openDelay = 300.milliseconds
        host.on { host.watch.playback.joinPlayback() }
        until("Sam back with the others") { host.attached() && host.playing() && inSync(listOf(host, anna, ada)) }
        host.leavePlayer()
        until("the film over for everyone") { listOf(anna, ada).all { it.party.media == null && it.active == null } }
    }

    /** The trailer a new host plays beside the room stays when she gives the role back. */
    @Test
    fun aNewHostsTrailerStaysWhenTheRoleGoesBack() = world {
        val host = host()
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        playMovieTogether(host, anna)
        anna.leavePlayer()
        handOver(host, anna)
        anna.playTrailer()
        until("Anna's trailer playing") { anna.playing() }

        handOver(anna, host)
        val from = anna.position()
        until("her trailer playing on") { anna.playing() && anna.position() > from + 3 }
        assertEquals(1, anna.engine.loads.size)
        assertFalse(anna.attached())
    }

    /** A new host with a file of the last episode but none of this one closes its empty player: the others play on. */
    @Test
    fun aNewHostWithoutAFileOfTheNextEpisodeLeavesItToTheOthers() = world {
        val host = host()
        val anna = anna()
        val jo = app("Jo", listOf("jo"))
        openRoom(host, WatchControlMode.HOST_ONLY, anna, jo)
        val all = listOf(host, anna, jo)
        host.play("series", SHOW, "$SHOW:1:1")
        until("all on the first episode", 40.seconds) { all.all { it.playing() && it.attached() } && inSync(all) }

        host.dispatch(PlayerCommand.NextEpisode)
        until("Jo without a stream of the second", 40.seconds) { jo.party.match?.state == MatchState.UNAVAILABLE && jo.prompt() != null }
        until("the others on it", 40.seconds) { anna.plays(annaEpisodes[1]) && listOf(host, anna).all { it.playing() && it.attached() } }
        val epoch = host.room!!.epoch
        handOver(host, jo)
        jo.leavePlayer()
        val from = anna.position()
        until("the others playing on") { host.playing() && anna.playing() && anna.position() > from + 3 }
        assertEquals(epoch, anna.room!!.epoch)
    }

    /** The next stream a new host goes on to when its file of the room's film fails is another file of it, not a new film. */
    @Test
    fun aNewHostsNextStreamKeepsTheRoomsFilm() = world {
        val host = host()
        val ben = ben()
        openRoom(host, WatchControlMode.HOST_ONLY, ben)
        host.play("movie", MOVIE, MOVIE)
        until("Ben asked", 40.seconds) { ben.prompt()?.actions?.any { it.command == WatchCommand.DontPlay } == true }
        val (meta, streams) = ben.title("movie", MOVIE, MOVIE)
        val far = streams.single { it.stream.behaviorHints.filename == movieFar.name }
        ben.on { ben.session.playback.play(PlayRequest(meta, MOVIE, far, alternatives = streams - far)) }
        until("Ben playing his pick with the room") { ben.plays(movieFar) && ben.playing() && ben.attached() }
        val epoch = host.room!!.epoch

        handOver(host, ben)
        ben.on { ben.engine.fail() }
        until("Ben's failed file out of the room's playback") { !ben.attached() }
        ben.dispatch(PlayerCommand.NextStream)
        until("Ben's next stream with the room") { ben.plays(movieNear) && ben.attached() && listOf(host, ben).let { both -> both.all { it.playing() } && inSync(both) } }
        assertEquals(epoch, host.room!!.epoch)
        assertTrue(host.plays(movieHost))
    }

    /** The next episode a new host picks for the series it watches beside the room plays by itself, as the last one did. */
    @Test
    fun aNewHostsOwnSeriesPlaysOnBesideTheRoom() = world {
        val host = host()
        val ina = app("Ina", listOf("ina"))
        openRoom(host, WatchControlMode.HOST_ONLY, ina)
        playMovieTogether(host, ina)
        val epoch = host.room!!.epoch
        ina.leavePlayer()
        ina.play("series", SHOW, "$SHOW:1:1")
        until("Ina watching her series") { ina.plays(annaEpisodes[0]) && ina.playing() }
        handOver(host, ina)

        ina.dispatch(PlayerCommand.NextEpisode)
        until("Ina asked for a stream") { ina.on { ina.session.navigator.layout.sheet } is Route.Streams }
        ina.play("series", SHOW, "$SHOW:1:2")
        until("Ina's next episode playing") { ina.plays(annaEpisodes[1]) && ina.playing() }
        assertFalse(ina.attached())
        assertEquals(epoch, host.room!!.epoch)
        assertEquals(TITLE, host.party.media?.title)
    }

    /** A guest made host while its app is out of sight is back in the playback once in sight. */
    @Test
    fun aGuestMadeHostOutOfSightRejoinsInSight() = world {
        val host = host()
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        playMovieTogether(host, anna)
        val loads = anna.engine.loads.size
        anna.on { anna.graph.setWindowVisible(true) }
        anna.on { anna.graph.setWindowVisible(false) }
        until("Anna out of the room's playback") { !anna.attached() }

        handOver(host, anna)
        anna.on { anna.graph.setWindowVisible(true) }
        until("Anna back with the room") { anna.attached() && anna.playing() && inSync(listOf(host, anna)) }
        assertEquals(loads, anna.engine.loads.size, "her file was open all along")
    }

    /** The last file tried being gone leaves the question about the closest one, not its error; the room's end closes the player. */
    @Test
    fun aGoneLastFileStillAsksAboutTheClosestAndTheRoomsEndClosesThePlayer() = world {
        val host = host()
        val finn = app("Finn", listOf("finn"))
        val gwen = app("Gwen", listOf("finn"))
        openRoom(host, WatchControlMode.HOST_ONLY, finn, gwen)
        host.play("movie", MOVIE, MOVIE)

        for (guest in listOf(finn, gwen)) {
            until("${guest.name} asked", 40.seconds) { (guest.active?.store?.state?.value?.centre as? PlayerCentre.Prompt)?.prompt?.actions?.size == 3 }
        }
        finn.watchCommand(WatchCommand.PlayAnyway)
        gwen.watchCommand(WatchCommand.DontPlay)
        until("Finn playing with the room") { finn.plays(movieNear) && finn.playing() && finn.attached() && inSync(listOf(host, finn)) }
        assertNotNull(gwen.active)

        val lobby = host.lobby()
        host.on { lobby.end() }
        until("the room over") { finn.room == null && gwen.room == null }
        until("Gwen's empty player closed") { gwen.active == null }
        assertNotNull(finn.active, "Finn's film stays")
    }

    /**
     * The search's time running out on the last file tried leaves the question about the closest one; that file opening
     * later isn't taken as the guest's.
     */
    @Test
    fun aFileThatOpensAfterTheSearchIsNotTaken() = world {
        val host = host()
        val ivy = app("Ivy", listOf("ivy"))
        openRoom(host, WatchControlMode.HOST_ONLY, ivy)
        host.play("movie", MOVIE, MOVIE)
        fun asked() = (ivy.active?.store?.state?.value?.centre as? PlayerCentre.Prompt)?.prompt?.actions?.size == 3
        until("Ivy asked once the search's time is up", 80.seconds) { asked() }
        assertEquals(urls(movieNear, *movieSlow.toTypedArray()), ivy.engine.loads)

        val end = System.nanoTime() + 15.seconds.inWholeNanoseconds
        until("the last file's server answering") {
            assertTrue(asked() && ivy.party.choice == null && !ivy.attached(), "Ivy is still asked")
            System.nanoTime() > end
        }
    }

    /** A pause on the host's device alone is over with the video it was given for: its next episode plays for it too. */
    @Test
    fun aHostPausedAloneStartsItsNextEpisodeWithEveryone() = world {
        val link = link()
        val host = host(link)
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        val both = listOf(host, anna)
        host.play("series", SHOW, "$SHOW:1:1")
        until("both on the first episode", 40.seconds) { both.all { it.playing() && it.attached() } && inSync(both) }

        drop(link, host)
        until("Sam told") { host.store.state.value.watch?.pill == T.watch.room.reconnecting }
        host.dispatch(PlayerCommand.Pause)
        until("Sam paused alone") { host.paused() && !host.attached() }
        restore(link, host)
        host.dispatch(PlayerCommand.NextEpisode)
        until("both on the second episode", 40.seconds) {
            host.plays(hostEpisodes[1]) && anna.plays(annaEpisodes[1]) && both.all { it.playing() && it.attached() } && inSync(both)
        }
    }

    /**
     * While the host's connection is down its pause is its device's alone, the room playing on, until its Play catches it
     * up; and what it opens or leaves meanwhile reaches the room once the connection is back.
     */
    @Test
    fun aHostWhoseConnectionDropsPausesAloneAndSharesOnceBack() = world {
        val link = link()
        val host = host(link)
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        val both = listOf(host, anna)

        drop(link, host)
        host.play("movie", MOVIE, MOVIE)
        until("Sam's film open") { host.engine.state.loaded }
        restore(link, host)
        until("both playing it", 40.seconds) { both.all { it.playing() && it.attached() } && inSync(both) }
        assertNull(host.state.failure)

        drop(link, host)
        until("Sam told") { host.store.state.value.watch?.pill == T.watch.room.reconnecting }
        host.dispatch(PlayerCommand.Pause)
        until("Sam paused alone") { host.paused() && host.store.state.value.watch?.pausedHere == T.watch.player.pausedHere }
        val pausedAt = host.position()
        host.dispatch(PlayerCommand.SeekTo(3000.0))
        restore(link, host)
        val from = anna.position()
        until("Anna playing on") { anna.playing() && anna.position() > from + 3 }
        assertTrue(host.paused() && host.position() == pausedAt, "Sam stays paused where he was")
        host.dispatch(PlayerCommand.Play)
        until("his Play caught him up") { host.attached() && both.all { it.playing() } && inSync(both) }

        drop(link, host)
        host.leavePlayer()
        restore(link, host)
        until("the film over for Anna") { anna.party.media == null && anna.active == null }
    }

    /** Another title the host opens while its connection is down is the room's once it is back, as its first one is. */
    @Test
    fun aHostsSecondTitleOpenedWhileTheConnectionIsDownIsSharedOnceBack() = world {
        val link = link()
        val host = host(link)
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        val both = listOf(host, anna)
        playMovieTogether(host, anna)

        drop(link, host)
        host.play("series", SHOW, "$SHOW:1:1")
        until("Sam's episode open") { host.plays(hostEpisodes[0]) && host.engine.state.loaded }
        restore(link, host)
        until("both playing it", 40.seconds) { anna.plays(annaEpisodes[0]) && both.all { it.playing() && it.attached() } && inSync(both) }
    }

    /**
     * A host whose next episode opened while its connection was down so long that another became host is back in the room's
     * episode; stopped here meanwhile (a call), its player waits there for its Play.
     */
    @Test
    fun aHostReplacedWhileTheConnectionIsDownIsBackInTheRoomsEpisode() = world {
        val rooms = listOf("Sam" to "Anna", "Sid" to "Ada").map { (hostName, guestName) ->
            val link = link()
            val host = app(hostName, listOf("host"), link = link)
            val guest = anna(guestName)
            openRoom(host, WatchControlMode.HOST_ONLY, guest)
            host.play("series", SHOW, "$SHOW:1:1")
            Triple(link, host, guest)
        }
        for ((link, host, guest) in rooms) {
            until("${host.name} and ${guest.name} on the first episode", 40.seconds) { listOf(host, guest).let { both -> both.all { it.playing() && it.attached() } && inSync(both) } }
            drop(link, host)
            host.dispatch(PlayerCommand.NextEpisode)
            until("${host.name}'s next episode open") { host.plays(hostEpisodes[1]) && host.engine.state.loaded }
        }
        val (_, sid, ada) = rooms[1]
        for ((link, host, guest) in rooms) {
            until("${guest.name} hosts", 60.seconds) { guest.party.isHost }
            if (host === sid) sid.dispatch(PlayerCommand.SystemPause)
            restore(link, host)
            until("${host.name} on the room's episode") { host.plays(hostEpisodes[0]) && host.engine.state.loaded }
        }

        val (_, sam, anna) = rooms[0]
        until("Sam playing with Anna") { sam.attached() && sam.playing() && anna.playing() && inSync(listOf(sam, anna)) }
        assertTrue(sid.paused() && !sid.attached(), "Sid stays paused")
        sid.dispatch(PlayerCommand.Play)
        until("Sid caught up with Ada") { sid.attached() && sid.playing() && ada.playing() && inSync(listOf(sid, ada)) }
        assertTrue(anna.plays(annaEpisodes[0]) && ada.plays(annaEpisodes[0]))
    }

    /** The episode a host opened while its connection was down stays its own when another became host and the room plays nothing. */
    @Test
    fun aReplacedHostsUnsharedEpisodeStaysOnceTheRoomPlaysNothing() = world {
        val link = link()
        val host = host(link)
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        val both = listOf(host, anna)
        host.play("series", SHOW, "$SHOW:1:1")
        until("both on the first episode", 40.seconds) { both.all { it.playing() && it.attached() } && inSync(both) }

        drop(link, host)
        host.dispatch(PlayerCommand.NextEpisode)
        until("Sam's next episode open") { host.plays(hostEpisodes[1]) && host.engine.state.loaded }
        until("Anna hosts", 60.seconds) { anna.party.isHost }
        anna.leavePlayer()
        until("the room playing nothing") { anna.party.media == null }
        restore(link, host)
        until("Sam a guest of a room that plays nothing") { !host.party.isHost && host.party.media == null }

        host.dispatch(PlayerCommand.Play)
        until("Sam's episode playing by itself") { host.plays(hostEpisodes[1]) && host.playing() && host.position() > 3 }
        assertFalse(host.attached())
    }

    /**
     * A next episode shared into a connection already dead never reached the room: once another became host, the former host
     * is back in the room's episode, or keeps its own while the room plays nothing.
     */
    @Test
    fun aReplacedHostsEpisodeLostOnTheWayGivesWayToTheRooms() = world {
        val rooms = listOf("Sam" to "Anna", "Sid" to "Ada").map { (hostName, guestName) ->
            val link = link()
            val host = app(hostName, listOf("host"), link = link)
            val guest = anna(guestName)
            openRoom(host, WatchControlMode.HOST_ONLY, guest)
            host.play("series", SHOW, "$SHOW:1:1")
            Triple(link, host, guest)
        }
        for ((link, host, guest) in rooms) {
            until("${host.name} and ${guest.name} on the first episode", 40.seconds) { listOf(host, guest).let { both -> both.all { it.playing() && it.attached() } && inSync(both) } }
            link.stall()
            host.dispatch(PlayerCommand.NextEpisode)
            until("${host.name}'s next episode sent") { host.plays(hostEpisodes[1]) && host.engine.state.loaded && host.attached() }
            assertEquals("$SHOW:1:1", host.state.media?.videoId)
            drop(link, host)
        }
        for ((_, _, guest) in rooms) until("${guest.name} hosts", 60.seconds) { guest.party.isHost }

        val (samsLink, sam, anna) = rooms[0]
        restore(samsLink, sam)
        until("Sam playing the first episode with Anna") {
            sam.plays(hostEpisodes[0]) && listOf(sam, anna).let { both -> both.all { it.playing() && it.attached() } && inSync(both) }
        }
        assertTrue(anna.plays(annaEpisodes[0]))

        val (sidsLink, sid, ada) = rooms[1]
        ada.leavePlayer()
        until("Ada's room playing nothing") { ada.party.media == null }
        restore(sidsLink, sid)
        until("Sid a guest of a room that plays nothing") { !sid.party.isHost && sid.party.media == null }
        sid.dispatch(PlayerCommand.Play)
        until("Sid's episode playing by itself") { sid.plays(hostEpisodes[1]) && sid.playing() && sid.position() > 3 }
        assertFalse(sid.attached())
    }

    /** A guest whose connection comes back once the host shared the next episode and left is host, and on that episode. */
    @Test
    fun aGuestBackAsHostOfTheNextEpisodeFindsItsFile() = world {
        val link = link()
        val host = host()
        val anna = app("Anna", listOf("anna"), link = link)
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        val both = listOf(host, anna)
        host.play("series", SHOW, "$SHOW:1:1")
        until("both on the first episode", 40.seconds) { both.all { it.playing() && it.attached() } && inSync(both) }

        drop(link, anna)
        host.dispatch(PlayerCommand.NextEpisode)
        until("Sam's next episode shared") { host.plays(hostEpisodes[1]) && host.attached() && host.state.media?.videoId == "$SHOW:1:2" }
        val lobby = host.lobby()
        host.on { lobby.leave() }
        until("Sam out of the room") { host.room == null }
        restore(link, anna)
        until("Anna hosts") { anna.party.isHost }
        until("Anna on the room's episode", 40.seconds) { anna.plays(annaEpisodes[1]) && anna.attached() }
        assertEquals("$SHOW:1:2", anna.state.media?.videoId)
    }

    /** A former host whose film the new host opens again, with the very same file, plays it with the room. */
    @Test
    fun aFilmTheFormerHostHadPlaysForItOnceTheNewHostOpensItAgain() = world {
        val host = host()
        val sue = app("Sue", listOf("host"))
        openRoom(host, WatchControlMode.HOST_ONLY, sue)
        playMovieTogether(host, sue)
        host.leavePlayer()
        until("the film over for both") { sue.party.media == null && sue.active == null && host.active == null }

        handOver(host, sue)
        playMovieTogether(sue, host)
        assertTrue(host.plays(movieHost))
    }

    /** A film the host left while its connection was down ends for everyone once it is back, also under a trailer. */
    @Test
    fun aTrailerDoesntKeepTheFilmItsHostLeftWhileTheConnectionWasDown() = world {
        val link = link()
        val host = host(link)
        val anna = anna()
        openRoom(host, WatchControlMode.HOST_ONLY, anna)
        playMovieTogether(host, anna)

        drop(link, host)
        host.leavePlayer()
        host.playTrailer()
        until("Sam's trailer playing") { host.playing() }
        restore(link, host)
        until("the film over for Anna") { anna.party.media == null && anna.active == null }
        assertTrue(host.playing(), "Sam's trailer plays on")
    }

    /** A trailer is never the room's: its controls work while the host's connection is down. */
    @Test
    fun aHostsTrailerObeysItWhileTheConnectionIsDown() = world {
        val link = link()
        val host = host(link)
        openRoom(host, WatchControlMode.HOST_ONLY)
        host.playTrailer()
        until("Sam's trailer playing") { host.playing() }

        drop(link, host)
        host.dispatch(PlayerCommand.Pause)
        until("the trailer paused") { host.paused() }
        host.dispatch(PlayerCommand.Play)
        until("the trailer playing again") { host.playing() }
        host.dispatch(PlayerCommand.SeekTo(600.0))
        until("the trailer ten minutes in") { host.position() >= 600 }
        assertEquals(Connection.RECONNECTING, host.party.connection)
    }

    private companion object {
        const val MOVIE = "tt9000001"
        const val OTHER = "tt9000002"
        const val SHOW = "tt9000003"
        const val STATION = "tt9000004"
        const val TITLE = "The Long Night"

        /** How far apart two players following one room may be at one instant, in seconds. */
        const val TOLERANCE = 0.75

        /** How far the SDK moves a player's rate to catch up (Open Watch Party's NUDGE_FACTOR). */
        const val NUDGE = 0.04
    }
}
