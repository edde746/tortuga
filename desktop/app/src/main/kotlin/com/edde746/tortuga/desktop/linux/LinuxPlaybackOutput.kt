package com.edde746.tortuga.desktop.linux

import com.edde746.tortuga.playback.output.DisplayInfo
import com.edde746.tortuga.playback.output.OutputPlan
import com.edde746.tortuga.playback.output.PlaybackOutputHost
import dev.edde746.mpv.engine.jvm.MpvPlayerEngine
import dev.edde746.mpv.engine.jvm.WaylandSession

/**
 * A playback's output on Linux: the audio passthrough ([MpvPlayerEngine.setAudioPassthrough]), in the formats the
 * output takes undecoded ([PipeWirePassthrough]), and whether the video plane may present HDR
 * ([MpvPlayerEngine.setHdrOutput]; off, mpv tone-maps HDR video to SDR). Linux switches neither the display's mode nor
 * its HDR state: the compositor shows an HDR plane in HDR where its output is in HDR mode, so the display reads as
 * HDR-capable and HDR-enabled where the compositor can show an HDR plane at all
 * ([WaylandSession.compositorDescribesHdr]), and there is nothing to restore.
 */
internal class LinuxPlaybackOutput(private val engine: MpvPlayerEngine) : PlaybackOutputHost {
    override suspend fun display(): DisplayInfo {
        val hdr = WaylandSession.compositorDescribesHdr
        return DisplayInfo(modes = emptyList(), current = null, hdrSupported = hdr, hdrEnabled = hdr)
    }

    /** The compositor moves the plane with the window and shows it as each output can. */
    override fun onDisplayChanged(listener: (() -> Unit)?) = Unit

    override fun apply(plan: OutputPlan) {
        engine.setAudioPassthrough(plan.audioPassthrough)
        engine.setHdrOutput(plan.hdrOutput)
    }

    override fun restore() = Unit
}
