package com.edde746.tortuga.desktop

import com.edde746.tortuga.log.Log
import com.edde746.tortuga.presentation.player.MediaCommand
import com.edde746.tortuga.presentation.player.MediaCommandHandler
import com.edde746.tortuga.presentation.player.MediaControlsHost
import com.edde746.tortuga.presentation.player.NowPlaying
import com.edde746.tortuga.presentation.player.NowPlayingStatus
import dev.edde746.desktop.ArtworkLoader
import dev.edde746.desktop.MediaCommand as OsCommand
import dev.edde746.desktop.MediaSession
import dev.edde746.desktop.MediaState
import dev.edde746.desktop.PlaybackStatus
import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlin.time.Duration.Companion.seconds

/**
 * The OS media controls on a desktop ([MediaControlsHost]): the platform library's [session] (SMTC on Windows, MPRIS on
 * Linux) fed from the player's [NowPlaying]. The OS's commands reach the playback's [MediaCommandHandler] on the UI
 * thread (the window's, the session's dispatcher), while the controls are up; [observe] sees each as it
 * arrives (the test report). Released when the app closes.
 */
internal class DesktopMediaControls(
    private val session: MediaSession,
    private val observe: (MediaCommand) -> Unit,
) : MediaControlsHost, AutoCloseable {
    override fun show(nowPlaying: NowPlaying, commands: MediaCommandHandler) {
        session.show(nowPlaying.toMediaState()) { command -> deliver(command, commands) }
    }

    override fun hide() = session.hide()

    override fun close() = session.close()

    /** Hands an OS command to the playback's [commands], on the event thread. */
    private fun deliver(command: OsCommand, commands: MediaCommandHandler) {
        val playerCommand = when (command) {
            OsCommand.Play -> MediaCommand.Play
            OsCommand.Pause -> MediaCommand.Pause
            OsCommand.TogglePause -> MediaCommand.TogglePause
            OsCommand.Next -> MediaCommand.Next
            OsCommand.Previous -> MediaCommand.Previous
            OsCommand.Stop -> MediaCommand.Stop
            is OsCommand.SeekTo -> MediaCommand.SeekTo(command.seconds)
            is OsCommand.SeekBy -> MediaCommand.SeekBy(command.seconds)
            // Never sent: the shown state offers no speeds (its speedRange is null).
            is OsCommand.SetSpeed -> return
        }
        observe(playerCommand)
        commands.perform(playerCommand)
    }

    private fun NowPlaying.toMediaState() = MediaState(
        title = title,
        subtitle = subtitle,
        artworkUrl = artworkUrl,
        durationSeconds = durationSeconds,
        positionSeconds = positionSeconds,
        // The OS moves the position on at this rate while the status is playing, up to the length: at a live window's
        // edge it stands still by itself. MPRIS allows no rate of 0 (Plasma shows the speed as "0x"), so only a place
        // behind the edge, which would creep, gets one.
        rate = if (status == NowPlayingStatus.PLAYING && !advances && positionSeconds < durationSeconds) 0.0 else rate,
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
        fun artwork(http: HttpClient) = ArtworkLoader { url, maxBytes -> fetchArtwork(http, url, maxBytes.toLong()) }
    }
}

/**
 * The image at [url] through the app's own client [http], or null for an answer other than 2xx, an empty one, one over
 * [maxBytes] or one that takes over 20 s (logged without the URL, which may carry a key).
 */
internal suspend fun fetchArtwork(http: HttpClient, url: String, maxBytes: Long): ByteArray? {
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

private const val TAG = "MediaControls"
