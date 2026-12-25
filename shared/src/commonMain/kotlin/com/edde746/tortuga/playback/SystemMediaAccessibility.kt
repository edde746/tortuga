package com.edde746.tortuga.playback

import com.edde746.tortuga.log.Log
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine

/**
 * The system's media accessibility settings that the track choice follows (`TrackChooser`).
 * @param captions captions whenever there is speech: Apple's Closed Captions + SDH, Android's captions switch.
 * @param audioDescriptions an audio description of the picture: Apple's Audio Descriptions, Android 13+'s Audio
 *   description.
 */
internal data class MediaAccessibilityPreferences(val captions: Boolean = false, val audioDescriptions: Boolean = false)

/** The edge the system's caption style draws around the letters. */
enum class CaptionEdge {
    NONE,

    /** An outline all round (Apple's Uniform). */
    OUTLINE,

    /** A shadow: drop shadow, raised or depressed, which mpv draws alike. */
    SHADOW,
}

/**
 * The caption style the user set in the system (Android's Caption size and style, Apple's Subtitles & Captioning
 * style), which subtitles follow while the system's captions are on ([SubtitleStyle.of]). Each null is a part the
 * style leaves to the app.
 *
 * @param textScale the text's size relative to the app's own: Android's font scale, Apple's relative character size.
 * @param textColor / [backgroundColor] / [edgeColor] ARGB, alpha in the top byte; a [backgroundColor] of alpha 0
 *   draws no box.
 */
data class SystemCaptionStyle(
    val textScale: Double = 1.0,
    val textColor: Int? = null,
    val backgroundColor: Int? = null,
    val edge: CaptionEdge? = null,
    val edgeColor: Int? = null,
)

/**
 * The system's [MediaAccessibilityPreferences] and caption style ([captionStyle]) in this process. The platform reports
 * them as it starts ([com.edde746.tortuga.app.SystemInputs.report], [reportCaptionStyle]) and again whenever the system
 * says they changed ([report], [reportCaptionStyle]); the switches are off and the style null where the system has no
 * such setting (Windows, Linux). A playback follows a change at once, on the file playing too.
 */
object SystemMediaAccessibility {
    private val mutablePreferences = MutableStateFlow(MediaAccessibilityPreferences())
    internal val preferences: StateFlow<MediaAccessibilityPreferences> = mutablePreferences.asStateFlow()
    private val mutableCaptionStyle = MutableStateFlow<SystemCaptionStyle?>(null)
    internal val captionStyle: StateFlow<SystemCaptionStyle?> = mutableCaptionStyle.asStateFlow()

    /**
     * [captionStyle] while the system's captions are on, the switch Android's and Apple's own players follow it by; null
     * otherwise.
     */
    internal val captionStyleInUse: Flow<SystemCaptionStyle?> = combine(preferences, captionStyle) { media, style -> style.takeIf { media.captions } }

    fun report(captions: Boolean, audioDescriptions: Boolean) {
        val reported = MediaAccessibilityPreferences(captions, audioDescriptions)
        if (reported == mutablePreferences.value) return
        mutablePreferences.value = reported
        Log.i("SystemMediaAccessibility") { "system captions $captions, audio descriptions $audioDescriptions" }
    }

    fun reportCaptionStyle(style: SystemCaptionStyle?) {
        if (style == mutableCaptionStyle.value) return
        mutableCaptionStyle.value = style
        Log.i("SystemMediaAccessibility") { "system caption style $style" }
    }
}
