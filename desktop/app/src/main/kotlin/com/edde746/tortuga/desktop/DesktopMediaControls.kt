package com.edde746.tortuga.desktop

import com.edde746.desktop.ArtworkLoader
import com.edde746.desktop.MediaSession
import com.edde746.desktop.MediaState
import com.edde746.desktop.PlaybackStatus
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.presentation.player.MediaCommand
import com.edde746.tortuga.presentation.player.MediaCommandHandler
import com.edde746.tortuga.presentation.player.MediaControlsHost
import com.edde746.tortuga.presentation.player.NowPlaying
import com.edde746.tortuga.presentation.player.NowPlayingStatus
import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import javax.swing.SwingUtilities
import kotlin.time.Duration.Companion.seconds
import com.edde746.desktop.MediaCommand as OsCommand

/**
 * The OS media controls on a desktop ([MediaControlsHost]): the platform library's [MediaSession] (SMTC on Windows,
 * MPRIS on Linux) fed from the player's [NowPlaying]. The OS's commands reach the playback's [MediaCommandHandler] on
 * the AWT event thread (the main thread), while the controls are up; [observe] sees each as it arrives (the test
 * report). Released when the app closes.
 *
 * @param open the session, given the callback its commands go to.
 */
internal class DesktopMediaControls(
    open: (onCommand: (OsCommand) -> Unit) -> MediaSession,
    private val observe: (MediaCommand) -> Unit,
) : MediaControlsHost, AutoCloseable {
    /** The playback's handler while the controls are up; read on the event thread. */
    @Volatile private var commands: MediaCommandHandler? = null

    private val session = open(::deliver)

    override fun show(nowPlaying: NowPlaying, commands: MediaCommandHandler) {
        this.commands = commands
        session.show(nowPlaying.toMediaState())
    }

    override fun hide() {
        commands = null
        session.hide()
    }

    override fun close() = session.close()

    /** Hands an OS command to the playback on the event thread (the handler current then). */
    private fun deliver(command: OsCommand) {
        val playerCommand = when (command) {
            OsCommand.Play -> MediaCommand.Play
            OsCommand.Pause -> MediaCommand.Pause
            OsCommand.TogglePause -> MediaCommand.TogglePause
            OsCommand.Next -> MediaCommand.Next
            OsCommand.Previous -> MediaCommand.Previous
            OsCommand.Stop -> MediaCommand.Stop
            is OsCommand.SeekTo -> MediaCommand.SeekTo(command.seconds)
            is OsCommand.SeekBy -> MediaCommand.SeekBy(command.seconds)
        }
        observe(playerCommand)
        SwingUtilities.invokeLater { commands?.perform(playerCommand) }
    }

    private fun NowPlaying.toMediaState() = MediaState(
        title = title,
        subtitle = subtitle,
        artworkUrl = artworkUrl,
        durationSeconds = durationSeconds,
        positionSeconds = positionSeconds,
        rate = rate,
        status = when (status) {
            NowPlayingStatus.BUFFERING -> PlaybackStatus.BUFFERING
            NowPlayingStatus.PLAYING -> PlaybackStatus.PLAYING
            NowPlayingStatus.PAUSED -> PlaybackStatus.PAUSED
            NowPlayingStatus.STOPPED -> PlaybackStatus.STOPPED
        },
        canPlayPause = canPlayPause,
        canSeek = canSeek,
        canSkipNext = canSkipNext,
        canSkipPrevious = canSkipPrevious,
    )

    companion object {
        /**
         * The artwork through the app's own client [http] ([fetchArtwork]): neither OS gets the URL, which can carry the
         * user's key for an addon.
         */
        fun artwork(http: HttpClient) = ArtworkLoader { url -> fetchArtwork(http, url) }
    }
}

/**
 * The image at [url] through the app's own client [http], or null for an answer other than 2xx, an empty one, one over
 * [maxBytes] or one that takes over 20 s (logged without the URL, which may carry a key).
 */
internal suspend fun fetchArtwork(http: HttpClient, url: String, maxBytes: Long = ARTWORK_MAX_BYTES): ByteArray? {
    var answered = false
    val image = withTimeoutOrNull(20.seconds) {
        http.prepareGet(url).execute { response ->
            answered = true
            if (!response.status.isSuccess()) {
                Log.w(TAG) { "artwork didn't load: HTTP ${response.status.value}" }
                return@execute null
            }
            val body = response.bodyAsChannel().readBuffer(maxBytes + 1)
            if (body.size > maxBytes) {
                Log.w(TAG) { "artwork over $maxBytes bytes: dropped" }
                return@execute null
            }
            body.readByteArray()
        }
    }
    if (image == null && !answered) Log.w(TAG) { "artwork didn't load within 20 s" }
    return image?.takeIf { it.isNotEmpty() }
}

/** 8 MiB: far above any poster. */
private const val ARTWORK_MAX_BYTES = 8L shl 20
private const val TAG = "MediaControls"
