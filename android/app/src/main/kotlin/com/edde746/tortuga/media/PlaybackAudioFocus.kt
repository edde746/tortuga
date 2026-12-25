package com.edde746.tortuga.media

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.edde746.tortuga.presentation.player.MediaCommand

/**
 * The playback's audio focus and its reaction to audio becoming noisy.
 *
 * - Playing (or about to) holds focus; a refused request (a call is up) pauses. A playback that plays again after a
 *   pause asks for focus again (a guest's Play after a loss, which the room's playback catches up): Android 12+ keeps
 *   a player that lost focus to another app muted until it asks.
 * - A permanent loss pauses and lets go. A transient loss (a call, navigation prompt) pauses and resumes on the gain if
 *   the playback was playing; the viewer's Pause meanwhile ([userPaused]) cancels that and lets focus go. Where the
 *   viewer left the app ([onScreen]) while the playback was paused for the loss, a gain resumes it once the app is
 *   back, so nothing starts unseen; one that played off the screen already (the notification's Play, a headset's)
 *   plays on there.
 * - A loss that allows ducking is ducked by the system (API 26+): a film's dialogue stays audible under a navigation
 *   prompt, so nothing pauses for it ([AudioFocusRequest.willPauseWhenDucked] false, as Media3's ExoPlayer does for
 *   `CONTENT_TYPE_MOVIE`).
 * - The user pausing lets focus go, unless a transient loss is waiting to resume.
 * - [AudioManager.ACTION_AUDIO_BECOMING_NOISY] (headphones unplugged, Bluetooth gone) pauses while playing, except
 *   while the display switches mode for the playback ([displaySwitching]): HDMI renegotiates and its audio route drops
 *   for a moment, which is the switch's, not the viewer's, so the playback plays on once the display has settled. While
 *   a transient loss waits to resume, it ends the wait instead: the playback stays paused until the viewer's Play.
 * - Off the screen the engine pauses for its lost Surface and plays on by itself with the next one. Nothing holds focus
 *   then, and Android need not say that headphones went: back on screen ([onForeground]) without the ones there were at
 *   the pause, the playback is paused for good first.
 *
 * Each of these pauses is the system's, not the viewer's: it goes through [perform] as [MediaCommand.SystemPause], and
 * a resume on the gain as [MediaCommand.SystemResume], so that in a watch-together room a guest's device, or anyone's
 * back on screen, pauses alone while the room plays on. Main thread.
 */
internal class PlaybackAudioFocus(
    private val context: Context,
    private val displaySwitching: () -> Boolean,
    private val perform: (MediaCommand) -> Unit,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
        .setWillPauseWhenDucked(false)
        .setOnAudioFocusChangeListener(::onFocusChange, Handler(Looper.getMainLooper()))
        .build()

    /** A request is outstanding with the system (it may be lost for now, transiently). */
    private var requested = false
    private var focused = false
    private var playing = false
    private var resumeOnGain = false

    /** The playback waiting to resume played off the screen, and the app hasn't shown since: it may resume there. */
    private var resumeOffScreen = false
    private var noisyRegistered = false

    /** Headphones were connected as the playback last paused. */
    private var pausedWithHeadphones = false

    /** The app shows, picture-in-picture included: a resume its absence held back happens as it comes back. */
    var onScreen = false
        set(value) {
            field = value
            if (value) resumeOffScreen = false
            resume()
        }

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            if (displaySwitching()) {
                Log.i(TAG, "Audio becoming noisy during a display switch: the switch's, not the viewer's; playing on")
                return
            }
            Log.i(TAG, if (playing) "Audio becoming noisy: pausing" else "Audio becoming noisy: not resuming")
            resumeOnGain = false
            if (playing) perform(MediaCommand.SystemPause) else letGo()
        }
    }

    /** The playback now plays (or waits for data to play) or not. */
    fun update(playing: Boolean) {
        if (playing == this.playing) return
        this.playing = playing
        if (playing) {
            resumeOnGain = false
            if (!focused) {
                focused = audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                requested = true
                if (!focused) {
                    Log.i(TAG, "Audio focus refused: pausing")
                    perform(MediaCommand.SystemPause)
                }
            }
            registerNoisy()
        } else {
            pausedWithHeadphones = headphonesConnected()
            if (!resumeOnGain) letGo()
        }
    }

    /**
     * The app is back on screen, before the video's Surface is: a playback that paused with headphones connected, and
     * comes back without any, stays paused rather than play on through the speaker.
     */
    fun onForeground() {
        if (playing || !pausedWithHeadphones || headphonesConnected()) return
        Log.i(TAG, "The headphones went while paused: not resuming")
        pausedWithHeadphones = false
        resumeOnGain = false
        letGo()
        perform(MediaCommand.SystemPause)
    }

    /**
     * The viewer asked to pause (the player's own controls and keys, the session's Pause, a media button, the
     * notification's action), whether or not the playback still plays: a transient loss waiting to resume no longer
     * does, and focus goes once paused.
     */
    fun userPaused() {
        if (!resumeOnGain) return
        resumeOnGain = false
        if (!playing) letGo()
    }

    /** The playback ended. */
    fun release() {
        playing = false
        resumeOnGain = false
        pausedWithHeadphones = false
        letGo()
    }

    private fun onFocusChange(change: Int) {
        Log.i(TAG, "Audio focus change $change (playing $playing)")
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                focused = true
                resume()
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnGain = false
                letGo()
                if (playing) perform(MediaCommand.SystemPause)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                focused = false
                if (playing) {
                    resumeOnGain = true
                    resumeOffScreen = !onScreen
                    perform(MediaCommand.SystemPause)
                }
            }
            // AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK: the system ducks.
        }
    }

    /** Plays on after a transient loss, once focus is back and, unless it played off the screen, the app is too. */
    private fun resume() {
        if (!resumeOnGain || !focused || !(onScreen || resumeOffScreen)) return
        resumeOnGain = false
        perform(MediaCommand.SystemResume)
    }

    /** Nothing plays or waits to resume any more. */
    private fun letGo() {
        unregisterNoisy()
        if (!requested) return
        audio.abandonAudioFocusRequest(request)
        requested = false
        focused = false
    }

    private fun registerNoisy() {
        if (noisyRegistered) return
        ContextCompat.registerReceiver(context, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        noisyRegistered = true
    }

    private fun unregisterNoisy() {
        if (!noisyRegistered) return
        context.unregisterReceiver(noisy)
        noisyRegistered = false
    }

    /** An output on the viewer's ears is connected (or one Android can't tell from it: a Bluetooth or USB speaker). */
    private fun headphonesConnected(): Boolean =
        audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in HEADPHONES }

    private companion object {
        const val TAG = "AudioFocus"

        /** The outputs whose loss Android calls noisy, without HDMI's, which goes and comes with a TV's mode and power. */
        val HEADPHONES = buildSet {
            add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
            add(AudioDeviceInfo.TYPE_USB_HEADSET)
            add(AudioDeviceInfo.TYPE_USB_DEVICE)
            add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) add(AudioDeviceInfo.TYPE_HEARING_AID)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(AudioDeviceInfo.TYPE_BLE_HEADSET)
                add(AudioDeviceInfo.TYPE_BLE_SPEAKER)
            }
        }
    }
}
