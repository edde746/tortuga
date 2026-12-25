package com.edde746.tortuga.playback.session

import dev.edde746.mpv.engine.AudioChannels
import dev.edde746.mpv.engine.DolbyVisionConversion
import dev.edde746.mpv.engine.Downmix
import dev.edde746.mpv.engine.EngineFeatures
import dev.edde746.mpv.engine.LoadRequest
import dev.edde746.mpv.engine.PlayerEngine
import dev.edde746.mpv.engine.PlayerEngineListener
import dev.edde746.mpv.engine.SubtitleStyle
import dev.edde746.mpv.engine.TrackKind
import dev.edde746.mpv.engine.VideoLayout

/**
 * The platform's engine as a [PlaybackSession] holds it: every call goes on to it until [release], which releases it
 * and lets go of it. Whatever still holds the session or its player store once the playback has ended (a view or a menu
 * the UI keeps a moment longer) then holds nothing of the platform's playback: its engine, its video surface, mpv's
 * core. A call after that does nothing, as on an engine without the feature (a screenshot or HDR output reports false).
 * Main thread, as the session.
 */
internal class SessionEngine(engine: PlayerEngine) : PlayerEngine {
    private var engine: PlayerEngine? = engine

    override val features: EngineFeatures get() = engine?.features ?: super.features

    override fun load(request: LoadRequest): Long = engine?.load(request) ?: 0L

    override fun stop() {
        engine?.stop()
    }

    /**
     * The pause last asked for ([setPaused]). Not [dev.edde746.mpv.engine.EngineState.paused], which is also true where
     * mpv paused by itself at the end of a file.
     */
    var pauseAsked = false
        private set

    override fun setPaused(paused: Boolean) {
        pauseAsked = paused
        engine?.setPaused(paused)
    }

    override fun seek(seconds: Double, exact: Boolean) {
        engine?.seek(seconds, exact)
    }

    override fun setSpeed(speed: Double) {
        engine?.setSpeed(speed)
    }

    private var subtitleDelay = 0.0
    private var audioDelay = 0.0

    override fun setSubtitleDelay(seconds: Double) {
        subtitleDelay = seconds
        engine?.setSubtitleDelay(seconds)
    }

    override fun setAudioDelay(seconds: Double) {
        audioDelay = seconds
        engine?.setAudioDelay(seconds)
    }

    /** Both delays back to 0: mpv keeps them from file to file, and they are right for one file alone. */
    fun resetDelays() {
        if (subtitleDelay != 0.0) setSubtitleDelay(0.0)
        if (audioDelay != 0.0) setAudioDelay(0.0)
    }

    override fun setSubtitleLift(fraction: Double) {
        engine?.setSubtitleLift(fraction)
    }

    override fun setSubtitleStyle(style: SubtitleStyle) {
        engine?.setSubtitleStyle(style)
    }

    override fun setVolume(volume: Double) {
        engine?.setVolume(volume)
    }

    override fun setMuted(muted: Boolean) {
        engine?.setMuted(muted)
    }

    override fun setVideoLayout(layout: VideoLayout) {
        engine?.setVideoLayout(layout)
    }

    override fun setShaders(paths: List<String>) {
        engine?.setShaders(paths)
    }

    override fun setAmbientLighting(shaderPath: String?) {
        engine?.setAmbientLighting(shaderPath)
    }

    override fun setAudioNormalization(enabled: Boolean) {
        engine?.setAudioNormalization(enabled)
    }

    override fun setAudioChannels(channels: AudioChannels, downmix: Downmix) {
        engine?.setAudioChannels(channels, downmix)
    }

    override fun setAudioDevice(name: String) {
        engine?.setAudioDevice(name)
    }

    override fun setStatsWanted(wanted: Boolean) {
        engine?.setStatsWanted(wanted)
    }

    override fun selectTrack(kind: TrackKind, id: Long?) {
        engine?.selectTrack(kind, id)
    }

    override fun selectSecondSubtitle(id: Long?) {
        engine?.selectSecondSubtitle(id)
    }

    override fun addSubtitle(url: String, title: String?, lang: String?) {
        engine?.addSubtitle(url, title, lang)
    }

    override fun screenshot(onResult: (Boolean) -> Unit) {
        engine?.screenshot(onResult) ?: super.screenshot(onResult)
    }

    override fun subtitleSeek(forward: Boolean) {
        engine?.subtitleSeek(forward)
    }

    override fun setHdrOutput(enabled: Boolean, onResult: (Boolean) -> Unit) {
        engine?.setHdrOutput(enabled, onResult) ?: super.setHdrOutput(enabled, onResult)
    }

    override fun setDolbyVisionConversion(mode: DolbyVisionConversion) {
        engine?.setDolbyVisionConversion(mode)
    }

    override fun setListener(listener: PlayerEngineListener?) {
        engine?.setListener(listener)
    }

    override fun release() {
        val released = engine ?: return
        engine = null
        released.release()
    }
}
