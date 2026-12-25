import Foundation
import MpvEngine
import os
import OSLog
import QuartzCore
import TortugaKit

private let log = Logger(subsystem: "com.edde746.tortuga", category: "mpv")

/// The shared `PlayerEngine` on mpv-build's `MpvCore`: what the player asks of mpv (the shared `MpvLifecycle` and
/// `MpvState` rules, the start gate, the display, the audio and subtitle options) over the core's handle, requests
/// and events. The surface mpv renders into is a [VideoSurface]: an `AVSampleBufferDisplayLayer` (`vo=avfoundation`)
/// on every platform.
///
/// Threading: the core (`mpv`) is confined to `queue`, its serial queue, and never runs on the main thread
/// (`MpvCore`'s threading). The public methods only enqueue, nothing ever waits for `queue`, and every value the
/// engine reports comes from observed properties or, for the playback info, async reads, so `queue` does not park
/// behind the VO. `onState` fires on `queue`.
/// Each engine owns its core, so one engine's teardown cannot touch another's.
/// `release()` is the only teardown: it ends the handle on `queue` while the surface is still alive, which
/// a `deinit` on an arbitrary thread could not guarantee.
///
/// macOS teardown: vo_avfoundation's `dispatch_sync`s to the main thread go through, as the main thread never waits
/// for `queue`. The video's layers, hidden at the end of the playback, stay in the window until the handle is gone and
/// their hidden frame is on screen (`VideoSurface.removeEndedLayers`, `layerRetireDelay`).
///
/// HDR and display modes: each load starts paused behind a [StartGate]. Once the first frame is up and mpv has
/// reported the video's format, the engine hands a [DisplayFormat] to the surface, which sets the screen up as the
/// shared output policy's plan says (EDR on iOS and the Mac, `AVDisplayManager` criteria on
/// tvOS), and plays when the surface reports the display ready, so a tvOS HDMI mode switch does not eat the start of
/// the file. Later format changes in the same file go to the surface without pausing. Between files the display keeps
/// its format: the next file changes it only if it needs another one. The playback's output host hands the display back
/// when the playback ends.
///
/// Not an NSObject subclass: NSObject's (ARC-unavailable) `-release` would make the protocol's `release()` ambiguous.
final class MpvPlayerEngine: PlayerEngine, @unchecked Sendable {
    /// mpv's log lines and errors come out of the core through the app's `Redactor` too, after the core's own rules
    /// (`MpvRedactor`: credential headers): stream URLs carry API keys in their paths.
    private let mpv = MpvCore(label: "com.edde746.tortuga.mpv", qos: .userInitiated) {
        Redactor.shared.redact(text: MpvRedactor.standard.redact($0))
    }
    private var queue: DispatchQueue { mpv.queue }

    /// Keeps the layer mpv holds as `wid` alive until the handle is gone (the engine outlives `release()`'s
    /// teardown block). Let go of on the main thread (`deinit`).
    private let surface: VideoSurface

    // Confined to `queue`.
    private var listener: (any PlayerEngineListener)?
    /// Each file's lifecycle and the state mpv's properties make (the shared `MpvLifecycle`); it holds while the start
    /// gate is shut.
    private let lifecycle = MpvLifecycle(log: AppEngineLoggerKt.appEngineLog)
    /// The load in flight's start gate, until it opens.
    private var gate: StartGate?
    /// What each facet of the state read when it was last logged (`logChanges`), and what it was built from.
    private var logged: [String: String] = [:]
    private var loggedFrom: LogSource?
    private var released = false
    /// The first mpv call that failed while the handle started (`create`): the handle is gone, and every
    /// load fails with this error.
    private var startupFailure: String?
    /// Loads and START_FILE events so far: a stats reading that spans one is of the replaced file.
    private var fileStarts: UInt64 = 0
    /// Which load each playlist entry belongs to (`MpvLoadEntries`): every `loadfile`'s entry as mpv answers it
    /// (`open`), so a replaced file's late events never start, open or end the next load's file.
    private let entries = MpvLoadEntries()
    /// The load of the last START_FILE's entry: `file-loaded` and `playback-restart` name no entry, and belong to the
    /// file that started last.
    private var startedLoad: KotlinLong?
    /// The last file mpv took (`open`), which a live stream's reload opens again (`reloadLive`).
    private var openedFile: LoadFile?
    /// The load the app stopped (`stop`): its values still on their way to mpv open no file, a refusal of one is only
    /// logged, and its start gate never opens.
    private var stoppedLoad: Int64?
    /// The playback info shows (`setStatsWanted`).
    private var statsWanted = false
    /// Bumped by each change of `statsWanted`: a reading, a reply or a timer of an earlier run finds itself stale.
    private var statsRun: UInt64 = 0
    /// The stats reading under way, until every answer is in.
    private var statsReading: StatsReading?
    /// Stats readings started so far: each reading's id, which its answers carry.
    private var statsReadings: UInt64 = 0
    /// The format last handed to the surface. Kept across files, so a file in the same format changes nothing.
    private var presentedFormat: MpvDisplayFormat?
    /// mpv's `frame-drop-count` as last reported: frames the VO dropped, logged when a file ends and the handle goes.
    private var droppedFrames: Int64 = 0
    /// The latest subtitle style, the controls' lift and the frame mpv places text subtitles in, which `sub-pos`
    /// combines. On iOS that frame is the picture (`sub-use-margins=no`), from `osd-dimensions`, or the screen while the
    /// picture runs past it (`videoLayout`); tvOS and macOS keep mpv's default margins, which place text subtitles by the
    /// screen.
    private var subtitleStyle = SubtitleStyle.companion.DEFAULT
    private var controlsLift = 0.0
    private var subtitleFrame = SubtitleFrame.companion.SCREEN
    #if os(iOS)
    /// The picture's place on the surface as mpv last reported it (`osd-dimensions`).
    private var pictureFrame = SubtitleFrame.companion.SCREEN
    /// mpv's `time-pos` as last reported, read on any thread (`positionSeconds`).
    private let reportedPosition = OSAllocatedUnfairLock(initialState: 0.0)
    /// While nobody sees the video (`setVideoSuspended`): the video track it showed, and the file it showed it in.
    private var videoSuspension: (track: Int64?, fileStarts: UInt64)?
    #endif
    /// The picture's fit and zoom (`setVideoLayout`), the surface's width over its height as mpv last reported it
    /// (`osd-dimensions`; nil before mpv has an output), and the layout's mpv properties as last written.
    private var videoLayout = VideoLayout.companion.DEFAULT
    private var surfaceAspect: Double?
    private var layoutProperties: [String: String] = [:]
    /// How far the picture mpv places on the surface (`osd-dimensions` less its margins) stretches to fill the surface,
    /// across and down: the display layer's stretch for `VideoFit.FILL`.
    private var pictureStretch = (x: 1.0, y: 1.0)
    /// The audio options, the AudioPassthrough setting and the speed, applied in an order that never hands a bitstream
    /// to the filter, a fold or another speed (the shared `AudioStateReconciler`, on `queue`). Passthrough names the
    /// formats this platform's outputs take undecoded (`MpvAppleOutput.passthroughCodecs`). mpv answers the writes
    /// later (a refusal is logged: `MpvEvent.requestFailed`), so none is rolled back here.
    private lazy var audio = AudioStateReconciler(
        normalizationFilter: AudioOptionsKt.LOUDNESS_NORMALIZATION_FILTER,
        codecs: { MpvAppleOutput.passthroughCodecs.joined(separator: ",") },
        warn: { message, _ in log.error("mpv \(message, privacy: .public)") },
        // Weak, not unowned: the shared reconciler, which keeps this closure, goes only once the shared code's garbage
        // collector collects it, and an unowned reference would keep the engine's memory until then.
        writer: AudioPropertyWriter { [weak self] name, value in
            guard let self else { return }
            setProperty(name, value)
            if name == "audio-spdif" { log.notice("audio-spdif = \(value.isEmpty ? "(none)" : value, privacy: .public)") }
        }
    )
    /// mpv's `current-ao` as last reported (`setSpeed`).
    private var audioOutputDriver = ""
    /// Where the last absolute seek asked for goes, until mpv shows a frame after a seek (its `playback-restart`).
    private var seekTarget: Double?
    #if os(tvOS)
    /// Called before the playback plays, from the start or from pause.
    @MainActor var willPlay: (() -> Void)?
    #endif
    #if DEBUG
    let debug: EngineDebug
    #endif

    @MainActor
    init(surface: VideoSurface) {
        self.surface = surface
        #if DEBUG && os(macOS)
        debug = EngineDebug(displayLayer: surface.sampleBufferLayer)
        #elseif DEBUG
        debug = EngineDebug()
        #endif
        #if DEBUG
        PlaybackObjects.engine(1)
        #endif
        let layer = UncheckedBox(surface.renderLayer)
        #if !os(macOS)
        surface.onOutputRangeChange = { [weak self] in
            guard let self else { return }
            let display = self.surface.displayOutput()
            queue.async { self.surfaceRangeRead(display) }
        }
        #endif
        #if os(iOS)
        surface.pictureInPicture.onSubtitlesInPicture = { [weak self] composite in
            guard let self else { return }
            queue.async { self.setProperty("avfoundation-pip-composite-osd", composite ? "yes" : "no") }
        }
        #endif
        queue.async { [self] in create(layer: layer.value) }
    }

    /// The last reference to the engine may go anywhere: on `queue` with `release()`'s teardown block or a block that
    /// came after it. The surface (a view, with its picture in picture) goes on the main thread, as UIKit and AppKit
    /// require: the block takes it before the engine lets go of it.
    deinit {
        DispatchQueue.main.async { [surface] in withExtendedLifetime(surface) {} }
        #if DEBUG
        PlaybackObjects.engine(-1)
        #endif
    }

    // MARK: PlayerEngine

    func load(request: LoadRequest) -> Int64 {
        let id = lifecycle.nextLoadId()
        let live = request.live
        let file = LoadFile(
            url: request.url,
            decodingOptions: MpvLoad.shared.decodingOptions(options: request.options, live: live),
            // A download lives in the app's container, which mpv reads uncached (`MpvLoad.fileProperties`).
            fileProperties: MpvLoad.shared.fileProperties(
                request: request,
                streamBufferCap: MpvLoad.shared.MAX_STREAM_BUFFER_BYTES,
                uncachedRoots: [NSHomeDirectory() + "/"],
                cacheForced: false
            ),
            headerFields: MpvLoad.shared.headerFields(headers: request.headers)
        )
        queue.async { [self] in
            guard !released else { return }
            fileStarts += 1
            lifecycle.load(id: id, live: live)
            // A load means play once the gate opens; `setPaused` behind it changes that.
            gate = StartGate(load: id)
            lifecycle.hold(viewerPaused: false)
            // mpv failed to start: no file opens, and the player shows why.
            if let startupFailure { return fail(startupFailure) }
            // The file's values as mpv's properties (`MpvLoad`), so the files mpv opens from this one's playlist keep
            // them. mpv answers async requests in order: once it took the last one, it took every one before it, and the
            // file opens (`lastValueTaken`); one it refuses fails the load, and nothing opens.
            setValues(file, load: id)
            setHeaders(file) { [weak self] error in
                self?.lastValueTaken(load: id, file: file, error: error)
            }
            publish()
        }
        return id
    }

    func setPaused(paused: Bool) {
        #if os(tvOS)
        // The shared code calls the engine on the main thread.
        if !paused { MainActor.assumeIsolated { willPlay?() } }
        #endif
        queue.async { [self] in
            if gate != nil {
                // mpv stays paused behind the gate; openGate applies the latest request.
                lifecycle.hold(viewerPaused: paused)
                publish()
            } else {
                setProperty("pause", paused ? "yes" : "no")
            }
        }
    }

    func seek(seconds: Double, exact: Bool) {
        queue.async { [self] in
            seekTarget = seconds
            mpv.command(["seek", String(seconds), exact ? "absolute+exact" : "absolute+keyframes"])
        }
    }

    /// ao_avfoundation holds about four seconds of audio mpv already filtered at the old speed (mpv's buffer and what
    /// AVSampleBufferAudioRenderer reads ahead), and mpv's clock counts that audio at the new speed the moment the
    /// write lands: playback would go on (old - new) × 4 s away from where the new speed puts it, the video waiting for
    /// the clock meanwhile, and a watch-together room's guest would drift off the room. A seek back to the position
    /// before the write (or to a seek's target still on its way) drops that audio, and playback goes on at the new
    /// speed from there; a seek to where the picture is shows no buffering (`MpvLifecycle.seekInPlace`). The other
    /// outputs keep a short buffer and need no seek.
    func setSpeed(speed: Double) {
        queue.async { [self] in
            let flush = speed != audio.accepted.rate && audioOutputDriver == "avfoundation" && gate == nil && lifecycle.state.loaded
            reconcileAudio(audio.requestRate(rate: speed))
            guard flush else { return }
            let position = seekTarget ?? lifecycle.state.positionSeconds
            if seekTarget == nil { lifecycle.seekInPlace() }
            seekTarget = position
            mpv.command(["seek", String(position), "absolute+exact"])
        }
    }

    func setSubtitleDelay(seconds: Double) {
        queue.async { [self] in
            setProperty("sub-delay", seconds)
            setProperty("secondary-sub-delay", seconds)
        }
    }

    func setAudioDelay(seconds: Double) {
        queue.async { [self] in setProperty("audio-delay", seconds) }
    }

    /// The user's GLSL shaders, in order, for this file and the later ones: mpv's `glsl-shaders` list, cleared and filled
    /// one path per `change-list` so a path with spaces or the list separator stays whole. libplacebo renders them on
    /// vo_avfoundation; it skips them for Dolby Vision frames, picture in picture with composited subtitles and while the
    /// app is inactive.
    func setShaders(paths: [String]) {
        queue.async { [self] in
            mpv.command(["change-list", "glsl-shaders", "clr", ""])
            for path in paths { mpv.command(["change-list", "glsl-shaders", "append", path]) }
        }
    }

    func setSubtitleLift(fraction: Double) {
        queue.async { [self] in
            controlsLift = fraction
            applySubtitlePosition()
        }
    }

    func setSubtitleStyle(style: SubtitleStyle) {
        let box = UncheckedBox(style)
        queue.async { [self] in
            let style = box.value
            subtitleStyle = style
            for (name, value) in style.properties(engineFont: Self.subtitleFont) { setProperty(name, value) }
            applySubtitlePosition()
        }
    }

    /// `sub-pos` for the latest style, controls and frame (on `queue`). No style the app makes keeps the file's own
    /// place for styled subtitles (`SubtitleStyle.ASS_NONE`), so the shown subtitle's codec doesn't count.
    private func applySubtitlePosition() {
        setProperty("sub-pos", subtitleStyle.position(controlsLift: controlsLift, frame: subtitleFrame, codec: nil))
        #if DEBUG && os(iOS)
        debug.reportSubtitles(frame: subtitleFrame, controlsLift: controlsLift)
        #endif
    }

    func setVideoLayout(layout: VideoLayout) {
        let box = UncheckedBox(layout)
        queue.async { [self] in
            videoLayout = box.value
            // Under a crop mpv's margins don't tell the picture's shape (`osdDimensionsChanged`). A picture of another shape
            // than the surface's gets new margins as the crop goes, and so its stretch; one of the same shape gets none,
            // and would keep the stretch of a picture before it.
            if videoLayout.fit == .cover { pictureStretch = (x: 1.0, y: 1.0) }
            log.notice("video layout \(box.value.fit.name, privacy: .public) zoom=\(box.value.zoom)")
            applyVideoLayout()
        }
    }

    /// Shows the picture as `videoLayout` says on a surface of `surfaceAspect` (on `queue`): the layout's mpv
    /// properties, written where they changed. The display layer scales the picture (`VideoSurface.show`: video
    /// gravity and `setVideoZoom`, and a stretch to the surface for `FILL`), and mpv keeps `video-zoom` at 0, since
    /// vo_avfoundation doesn't apply it (a frame rendered again loses HDR and Dolby Vision), and
    /// `video-aspect-override` at `no`: the display layer showed neither its `resize` gravity nor vo_avfoundation's
    /// pixel-aspect tag for the override (the picture kept its shape on iOS 27 and tvOS 26.5), so the layer stretches by
    /// its transform, from the picture mpv places (`pictureStretch`). panscan still places mpv's subtitles and OSD over a
    /// cropped picture. On iOS, where text subtitles go by the picture, they go by the screen while the picture runs past
    /// it, so they stay on it.
    private func applyVideoLayout() {
        let layout = videoLayout
        var properties = layout.properties(surfaceAspect: surfaceAspect.map { KotlinDouble(double: $0) })
        properties["video-zoom"] = "0"
        properties["video-aspect-override"] = "no"
        let fit = layout.fit
        let zoom = layout.zoom
        let stretch = fit == .fill ? pictureStretch : (x: 1.0, y: 1.0)
        DispatchQueue.main.async { [surface] in
            MainActor.assumeIsolated { surface.show(fit: fit, zoom: zoom, stretchX: stretch.x, stretchY: stretch.y) }
        }
        #if os(iOS)
        properties["sub-use-margins"] = layout.overflows ? "yes" : "no"
        #endif
        for (name, value) in properties.sorted(by: { $0.key < $1.key }) where layoutProperties[name] != value {
            setProperty(name, value)
        }
        layoutProperties = properties
        #if os(iOS)
        updateSubtitleFrame()
        #endif
    }

    func setAudioNormalization(enabled: Bool) {
        queue.async { [self] in reconcileAudio(audio.requestNormalization(enabled: enabled)) }
    }

    func setAudioChannels(channels: AudioChannels, downmix: Downmix) {
        let box = UncheckedBox(downmix)
        queue.async { [self] in reconcileAudio(audio.requestChannels(channels: channels, downmix: box.value)) }
    }

    /// The AudioPassthrough setting, as the shared output plan has it (`ApplePlaybackOutput`): while on, `audio-spdif`
    /// names the formats this platform's outputs take undecoded (`MpvAppleOutput.passthroughCodecs`), unless the audio
    /// options need decoded audio (`AudioState.passesThrough`: normalized, stereo, another speed).
    func setAudioPassthrough(_ enabled: Bool) {
        queue.async { [self] in reconcileAudio(audio.requestPassthrough(enabled: enabled)) }
    }

    /// Applies an audio request (on `queue`). The writer never throws (mpv answers later), so only a rollback the
    /// reconciler couldn't make ends here.
    private func reconcileAudio(_ request: AudioStateReconciler.Request) {
        do {
            try audio.reconcile(request: request)
        } catch {
            log.error("mpv audio options refused: \(error.localizedDescription, privacy: .public)")
        }
    }

    func setAudioDevice(name: String) {
        #if os(macOS)
        queue.async { [self] in setProperty("audio-device", name) }
        #endif
        // iOS and tvOS route audio through the audio session; the engine reports no devices there.
    }

    #if os(iOS) || os(tvOS)
    /// Has mpv open its audio output again (`ao-reload`): a media-services reset takes the old one down with every
    /// audio object of the app (`PlaybackAudioSession`).
    func reloadAudioOutput() {
        queue.async { [self] in mpv.command(["ao-reload"]) }
    }
    #endif

    #if os(iOS)
    /// mpv's position as it last reported it, on any thread: picture in picture's timeline reads it
    /// (`PictureInPicture.readPosition`).
    var positionSeconds: Double { reportedPosition.withLock { $0 } }
    #endif

    func setStatsWanted(wanted: Bool) {
        queue.async { [self] in
            guard wanted != statsWanted else { return }
            statsWanted = wanted
            statsRun += 1
            statsReading = nil
            if wanted {
                readStats()
            } else {
                lifecycle.stats(reading: nil)
                publish()
            }
        }
    }

    func setVolume(volume: Double) {
        // mpv rejects a volume above `volume-max` instead of clamping it.
        let clamped = min(max(volume, 0), MpvOptionsKt.MPV_VOLUME_MAX)
        queue.async { [self] in setProperty("volume", clamped) }
    }

    func setMuted(muted: Bool) {
        queue.async { [self] in setProperty("mute", muted ? "yes" : "no") }
    }

    func selectTrack(kind: TrackKind, id: KotlinLong?) {
        let property = switch kind {
        case .video: "vid"
        case .audio: "aid"
        case .subtitle: "sid"
        }
        let value = id.map { String($0.int64Value) } ?? "no"
        queue.async { [self] in
            setProperty(property, value)
            #if os(macOS)
            if kind == .subtitle { redrawPausedFrame() }
            #endif
        }
    }

    func selectSecondSubtitle(id: KotlinLong?) {
        let value = id.map { String($0.int64Value) } ?? "no"
        queue.async { [self] in
            setProperty("secondary-sid", value)
            #if os(macOS)
            redrawPausedFrame()
            #endif
        }
    }

    func addSubtitle(url: String, title: String?, lang: String?) {
        // `auto` adds the track without forcing it on; choosing it is selectTrack's job.
        var args = ["sub-add", url, "auto"]
        if title != nil || lang != nil { args.append(title ?? "") }
        if let lang { args.append(lang) }
        queue.async { [self, args] in mpv.command(args) }
    }

    /// The file falls silent at once. On the Mac mpv unloads it. iOS and tvOS keep it in mpv, paused, until another load
    /// replaces it or the engine goes: mpv's `stop` closes the audio output, which ends the app's audio session, so other
    /// apps' audio would start up until the next file, and in the background that file couldn't take the session back
    /// (`AVAudioSession.ErrorCode.cannotInterruptOthers`). A shut start gate holds the file: the state reports the
    /// caller's pause, not this one, and a play asked for meanwhile doesn't start it.
    func stop() {
        queue.async { [self] in
            // First, so no reload of a live stream follows, nor the opening of a load whose values mpv hasn't answered.
            let load = lifecycle.state.loadId
            stoppedLoad = load
            lifecycle.stop()
            #if os(macOS)
            mpv.command(["stop"])
            #else
            gate = StartGate(load: load)
            lifecycle.hold(viewerPaused: lifecycle.state.paused)
            setProperty("pause", "yes")
            #endif
            publish()
        }
    }

    // What the shared engine offers beyond the common contract (`features`): the Mac lists its audio outputs. HDR
    // follows the surface's output plan, not a call; ambient lighting, screenshots, subtitle seeks and Dolby Vision
    // conversion aren't the Apple player's, so these answer as the contract's defaults do.

    var features: EngineFeatures {
        #if os(macOS)
        EngineFeatures(hdrControl: false, audioDevices: true, dolbyVisionConversion: false)
        #else
        EngineFeatures(hdrControl: false, audioDevices: false, dolbyVisionConversion: false)
        #endif
    }

    func setAmbientLighting(shaderPath: String?) {}

    func screenshot(onResult: @escaping (KotlinBoolean) -> Void) {
        onResult(false)
    }

    func subtitleSeek(forward: Bool) {}

    func setHdrOutput(enabled: Bool, onResult: @escaping (KotlinBoolean) -> Void) {
        onResult(false)
    }

    func setDolbyVisionConversion(mode: DolbyVisionConversion) {}

    func setListener(listener: (any PlayerEngineListener)?) {
        let box = UncheckedBox(listener)
        queue.async { [self] in
            self.listener = box.value
            lifecycle.republish()
            // Before the first load there is nothing to report; a listener attached later gets the current state.
            if lifecycle.state.loadId != 0 || lifecycle.state.error != nil { publish() }
        }
    }

    func release() {
        queue.async { [self] in
            guard !released else { return }
            released = true
            listener = nil
            destroy()
            #if os(macOS)
            DispatchQueue.main.asyncAfter(deadline: .now() + Self.layerRetireDelay) { [surface] in
                MainActor.assumeIsolated { surface.removeEndedLayers() }
            }
            #endif
        }
    }

    #if os(macOS)
    /// How long the video's hidden layers stay in the window once the handle is gone: vo_avfoundation's
    /// own `AVF_LAYER_RETIRE_DELAY_NS` for its subtitle layer, several refreshes even at 24 Hz, so the hidden frame is on
    /// screen before they leave.
    private static let layerRetireDelay: DispatchTimeInterval = .milliseconds(200)
    #endif

    #if os(iOS)
    /// Stops decoding video while nobody sees it (the app in the background without picture in picture showing it,
    /// `ApplePlayback`), and selects the video track it showed again once someone does: the same track in the same
    /// file, else mpv's own choice (`auto`), as for any new file. `vid=no` takes the video output down; the sound plays
    /// on. The video back, its format is presented again, so picture in picture reads the layer (`videoShown`).
    func setVideoSuspended(_ suspended: Bool) {
        queue.async { [self] in
            guard suspended != (videoSuspension != nil) else { return }
            if suspended {
                videoSuspension = (selectedVideoTrack?.id, fileStarts)
                setProperty("vid", "no")
            } else if let suspension = videoSuspension {
                videoSuspension = nil
                presentedFormat = nil
                let track = suspension.fileStarts == fileStarts ? suspension.track.map(String.init) : nil
                setProperty("vid", track ?? "auto")
            }
            log.notice("video \(suspended ? "suspended: nobody sees it" : "decoded again", privacy: .public)")
        }
    }
    #endif

    /// Ends the handle (on `queue`).
    private func destroy() {
        guard mpv.isRunning else { return }
        mpv.destroy()
        #if DEBUG && os(macOS)
        debug.handleDestroyed()
        #endif
        log.notice("mpv handle destroyed; the VO dropped \(self.droppedFrames) frames of the last file")
    }

    // MARK: Setup

    /// Starts the core (`MpvCore.start`) presenting into `layer`. Every option and observation is required: the first
    /// that fails ends the handle and is the engine's error, which the player shows instead of playing on a
    /// half-configured mpv.
    private func create(layer: CALayer) {
        // `tls-verify` is the configuration's (`MpvConfiguration.tls`).
        let common = MpvOptionsKt.COMMON_MPV_OPTIONS.compactMap { name, value -> MpvOption? in
            guard name != "tls-verify" else { return nil }
            #if os(macOS)
            return MpvOption(name, value)
            #else
            // iOS's and tvOS's libmpv has no Lua: no scripts, and none of the options that turn them off.
            return MpvOption(name, value, ifAvailable: true)
            #endif
        }
        var options = common + MpvAppleOutput.options + Self.subtitleOptions
        #if DEBUG
        options += EngineDebug.startupOptions.map { MpvOption($0.name, $0.value) }
        let logLevel = "info"
        #else
        let logLevel = "warn"
        #endif
        let configuration = MpvConfiguration(
            // Mozilla's roots and those of the servers the app reached (`trustedRootsFile`).
            tls: .verify(caFile: TrustedRootsKt.trustedRootsFile()),
            logLevel: logLevel,
            options: options,
            configDirectory: Self.subtitleFontDirectory,
            observedProperties: Self.observedProperties
        )
        // libmpv requires the C numeric locale (client.h), which the core leaves as it is. Apple processes start in
        // "C", but nothing guarantees that nobody called setlocale(LC_ALL, "") since.
        setlocale(LC_NUMERIC, "C")
        do {
            try mpv.start(configuration, layer: layer) { [weak self] event in self?.handle(event) }
        } catch {
            let message = (error as? MpvError)?.description ?? "\(error)"
            startupFailure = message
            return fail(message)
        }
        #if DEBUG && os(macOS)
        debug.handleCreated()
        #endif
    }

    /// `sub-font` while the style names none: mpv's own family, which libass's CoreText provider resolves; the config
    /// directory's font backs it (`subtitleFontDirectory`).
    private static let subtitleFont = "sans-serif"

    /// The config directory that gives libass its last-resort subtitle font (`MpvConfiguration.fallbackFontDirectory`):
    /// a link in Caches to the bundled Go Noto Current (every living script but Hangul, which CoreText's fallback
    /// covers; SIL OFL 1.1, shared with Android). Nil, logged, when the link can't be made.
    private static let subtitleFontDirectory: String? = {
        do {
            guard let font = Bundle.main.url(forResource: "go-noto-current-regular", withExtension: "ttf") else {
                throw CocoaError(.fileNoSuchFile)
            }
            var directory = try FileManager.default.url(
                for: .cachesDirectory, in: .userDomainMask, appropriateFor: nil, create: true
            )
            #if os(macOS)
            // The Mac's Caches is every app's; Caches/mpv already holds the mpv player's own files.
            directory.append(path: Bundle.main.bundleIdentifier ?? "com.edde746.tortuga", directoryHint: .isDirectory)
            #endif
            directory.append(path: "mpv", directoryHint: .isDirectory)
            return try MpvConfiguration.fallbackFontDirectory(font: font, in: directory)
        } catch {
            log.error("no subtitle fallback font: \(error.localizedDescription, privacy: .public)")
            return nil
        }
    }()

    /// The platform's subtitle options, after the ones every engine sets (`COMMON_MPV_OPTIONS`) and mpv-build's Apple
    /// outputs (`MpvAppleOutput.options`). `hwdec` comes with each file (the shared `PlaybackOptions`).
    private static let subtitleOptions: [MpvOption] = {
        #if os(iOS)
        // On an upright phone the surface is the whole screen and the video a band across it: subtitles sized and
        // placed by the video, not the screen, stay in that band instead of spreading over the player's controls.
        // `sub-scale-with-window=no` sizes them by the video as tvOS, macOS and the other platforms size them
        // on a screen of the video's shape (`sub-scale-by-window=no` would fix them at the style's size in pixels,
        // under half of that on an iPad), and `sub-use-margins=no` keeps them out of the bands above and below it.
        // `sub-pos` then moves them by shares of the picture: the controls' lift is the part of them over it
        // (`subtitleFrame`, from `osd-dimensions`).
        return [
            MpvOption("sub-scale-with-window", "no"),
            MpvOption("sub-use-margins", "no"),
        ]
        #else
        return []
        #endif
    }()

    /// `MpvLifecycle`'s properties, then this engine's own.
    private static let observedProperties: [MpvObservation] = {
        var properties = MpvLifecycle.companion.DOUBLES.map { MpvObservation($0, .double) }
            + MpvLifecycle.companion.FLAGS.map { MpvObservation($0, .flag) }
            + MpvLifecycle.companion.TEXTS.map { MpvObservation($0, .string) }
        properties += [
            // Logged only: which outputs mpv settled on, and how many frames it dropped (`destroy`, `endFile`).
            MpvObservation("current-vo", .string),
            MpvObservation("current-ao", .string),
            MpvObservation("frame-drop-count", .int64),
            // The surface's size, which a stretched picture takes the shape of, and (iOS) the picture's place on it,
            // which text subtitles are placed by: it changes with a rotation, a resize and another file's shape.
            MpvObservation("osd-dimensions", .string),
        ]
        #if os(macOS)
        // The outputs the player offers (iOS and tvOS route audio through the audio session).
        properties += MpvLifecycle.companion.AUDIO_DEVICE_TEXTS.map { MpvObservation($0, .string) }
        #endif
        #if DEBUG && os(iOS)
        properties.append(MpvObservation("sub-pos", .double))
        #endif
        #if DEBUG
        // The passthrough tests' probe (`EngineDebug.audioChanged`), with `current-ao` and `audio-out-params/format`, and
        // the audio clock's lead over the video's (`EngineDebug.avSyncChanged`).
        properties.append(MpvObservation("audio-spdif", .string))
        properties.append(MpvObservation("avsync", .double))
        #endif
        return properties
    }()

    /// How often the stats are read while the info shows (`setStatsWanted`).
    private static let statsInterval: DispatchTimeInterval = .milliseconds(Int(MpvOptionsKt.MPV_STATS_INTERVAL_MS))

    #if os(macOS)
    /// Draws the paused frame again: the surface flushed its display layer as the video came back in sight
    /// (`VideoSurface.recoverDisplayLayer`); a playing video refills it on its own.
    func redrawIfPaused() {
        queue.async { [self] in redrawPausedFrame() }
    }

    /// Decodes the paused frame again where it is, which presents it anew (on `queue`): after a flush of the display
    /// layer, and after subtitles are picked while the video is paused, which stay off the paused picture until it
    /// plays on (seen on the Mac: vo_avfoundation's redraw of the paused frame leaves its subtitle layer as it was; on
    /// `queue` after the `sid` write).
    private func redrawPausedFrame() {
        guard !released, lifecycle.state.loaded, lifecycle.state.paused else { return }
        mpv.command(["seek", "0", "relative+exact"])
    }
    #endif

    // MARK: Requests

    /// `file`'s values but its headers, which its opener sends last; `load`: the load whose error a refused one is.
    private func setValues(_ file: LoadFile, load: Int64? = nil) {
        for (name, value) in file.decodingOptions { setProperty(name, value, load: load) }
        for (name, value) in file.fileProperties { setProperty(name, value, load: load) }
        for (name, value) in lifecycle.fileProperties { setProperty(name, value, load: load) }
    }

    /// The file's HTTP headers. None is a command of its own: mpv reads an empty value as one blank header line.
    private func setHeaders(_ file: LoadFile, completion: ((MpvError?) -> Void)? = nil) {
        if file.headerFields.isEmpty {
            mpv.command(MpvLoad.shared.CLEAR_HEADERS, completion: completion)
        } else {
            mpv.setProperty("http-header-fields", file.headerFields, completion: completion)
        }
    }

    /// The load's file, once mpv took every value of it (`lastValueTaken`): its playlist entry, as mpv answers it before
    /// the file starts, is the load's (`entries`); mpv refusing it is the load's error (`loadValueFailed`). `pause`
    /// survives loadfile: the new file starts paused and openGate starts it. Written after loadfile so nothing changes
    /// for the outgoing file before it is replaced.
    private func open(load: Int64, file: LoadFile) {
        mpv.loadfile([file.url, "replace"]) { [weak self] result in
            guard let self, !released else { return }
            switch result {
            case let .success(entry):
                entries.issued(loadId: load, entry: entry)
                openedFile = file
            case let .failure(error): loadValueFailed(error, load: load)
            }
        }
        setProperty("pause", "yes")
    }

    /// The live stream ended (`MpvLifecycle.takeLiveEnd`): its file is loaded again once the reload's delay passed, or
    /// playback pauses at its end, where mpv leaves a live file playing (`MpvLifecycle.fileProperties`).
    private func liveEnded(_ end: any LiveEnd) {
        guard let reload = end as? LiveEndReload else { return setProperty("pause", "yes") }
        let box = UncheckedBox(reload)
        queue.asyncAfter(deadline: .now() + .milliseconds(Int(reload.delayMs))) { [weak self] in self?.reloadLive(box.value) }
    }

    /// Sends the live stream's file again under its load, unless a stop, another load or a seek came first
    /// (`MpvLifecycle.reload`). mpv took these values for this file before, so the file opens without waiting for its
    /// answers. No start gate: the display is set up for the stream, and `pause` stays the viewer's.
    private func reloadLive(_ reload: LiveEndReload) {
        guard !released, let file = openedFile, lifecycle.reload(reload: reload) else { return }
        let load = lifecycle.state.loadId
        setValues(file)
        setHeaders(file)
        mpv.loadfile([file.url, "replace"]) { [weak self] result in
            guard let self, !released else { return }
            switch result {
            case let .success(entry): entries.issued(loadId: load, entry: entry)
            case let .failure(error):
                guard load == lifecycle.state.loadId, load != stoppedLoad else {
                    return log.error("\(error.description, privacy: .public)")
                }
                fail(error.description, kind: MpvState.shared.errorKind(code: error.code))
            }
        }
    }

    /// `load`: the load (`MpvLifecycle.load`) whose file this value is; mpv refusing it is that load's error
    /// (`loadValueFailed`). A failure names the property, never its value (`MpvCore.setProperty`).
    private func setProperty(_ name: String, _ value: String, load: Int64? = nil) {
        mpv.setProperty(name, value, completion: completion(load: load))
    }

    private func setProperty(_ name: String, _ value: Double) {
        mpv.setProperty(name, value)
    }

    /// A load's request hears of its failure (`loadValueFailed`); any other's is logged (`MpvEvent.requestFailed`).
    /// After `release()` the core ended, and the requests it had in flight answer that it isn't running: nothing to
    /// report.
    private func completion(load: Int64?) -> ((MpvError?) -> Void)? {
        guard let load else { return nil }
        return { [weak self] error in
            guard let self, let error, !released else { return }
            loadValueFailed(error, load: load)
        }
    }

    /// mpv answered the load's last value (`load`): unless it or a value before it failed the load, the file opens.
    private func lastValueTaken(load: Int64, file: LoadFile, error: MpvError?) {
        guard !released else { return }
        if let error { return loadValueFailed(error, load: load) }
        // The load's last value is in, and mpv refused none before it: the load hasn't failed, nor was it stopped.
        guard load == lifecycle.state.loadId, lifecycle.state.error == nil, load != stoppedLoad else { return }
        open(load: load, file: file)
    }

    /// mpv refused a value or the file of `load`: when that is the current load, nothing opens, and the player shows
    /// why; then the file mpv plays on is current again (`MpvLifecycle.keepOutgoing`), as the engines of the other
    /// platforms keep it. What mpv reported of that file while the load was out applies with it: its file events, which
    /// answered nothing then, each count now as the true answer they would have been, once and in mpv's order. A stopped
    /// load's refusal is only logged: it would make the file before it current again, a reload of its live stream
    /// included.
    private func loadValueFailed(_ error: MpvError, load: Int64) {
        guard load == lifecycle.state.loadId, load != stoppedLoad else {
            return log.error("\(error.description, privacy: .public)")
        }
        fail(error.description, kind: MpvState.shared.errorKind(code: error.code))
        for event in lifecycle.keepOutgoing().events {
            switch event {
            case .firstFrame:
                // As a true `playbackRestartOf`: the current file's restart, which a seek target waits for.
                seekTarget = nil
            default:
                // `.started`, `.opened`: a true `startFileOf` or `fileLoadedOf` asks nothing more of the engine.
                break
            }
        }
        publish()
    }

    // MARK: Events

    private func handle(_ event: MpvEvent) {
        switch event {
        case let .propertyChanged(name, value):
            propertyChanged(name, value)
        case let .startFile(entry):
            fileStarts += 1
            startedLoad = entries.loadOf(entry: KotlinLong(value: entry))
            _ = lifecycle.startFileOf(load: startedLoad)
        case .fileLoaded:
            // The demuxer was this file's: a subtitle added to it opens by its own (the HLS one refuses it).
            if lifecycle.fileLoadedOf(load: startedLoad) { setProperty("demuxer-lavf-format", "") }
        case .playbackRestart:
            // A seek's target is the current load's file's: a replaced file's restart leaves it.
            if startedLoad?.int64Value == lifecycle.state.loadId { seekTarget = nil }
            _ = lifecycle.playbackRestartOf(load: startedLoad)
        case let .endFile(endFile):
            self.endFile(endFile)
        case let .logMessage(message):
            logMessage(message)
        case let .requestFailed(error):
            log.error("\(error.description, privacy: .public)")
        case .drained:
            updateDisplay()
            publish()
        default:
            // `.shutdown`: mpv quits only when told to, which the engine never does.
            break
        }
    }

    private func propertyChanged(_ name: String, _ value: MpvValue) {
        #if os(iOS)
        if name == "time-pos" { reportedPosition.withLock { $0 = value.double ?? 0 } }
        #endif
        switch name {
        case "current-vo": log.notice("current-vo = \(value.string ?? "none", privacy: .public)")
        case "current-ao":
            audioOutputDriver = value.string ?? ""
            log.notice("current-ao = \(value.string ?? "none", privacy: .public)")
            #if DEBUG
            debug.audioChanged(name, value.string)
            #endif
        case "frame-drop-count": droppedFrames = value.int64 ?? 0
        case "osd-dimensions": osdDimensionsChanged(value.string)
        #if DEBUG && os(iOS)
        case "sub-pos": debug.subtitlePositionChanged(value.double, frame: subtitleFrame, controlsLift: controlsLift)
        #endif
        #if DEBUG
        case "audio-spdif": debug.audioChanged(name, value.string)
        case "avsync": debug.avSyncChanged(value.double)
        #endif
        default:
            if let double = value.double {
                lifecycle.double(name: name, value: double)
            } else if let flag = value.flag {
                lifecycle.flag(name: name, value: flag)
            } else if let string = value.string {
                lifecycle.text(name: name, value: string)
            } else {
                lifecycle.unavailable(name: name)
            }
            #if os(macOS)
            if name == "video-params" { pictureShapeChanged(value.string) }
            #endif
            if name == "audio-out-params/format" {
                log.notice("audio-out-params/format = \(value.string ?? "none", privacy: .public)")
                #if DEBUG
                debug.audioChanged(name, value.string)
                #endif
            }
        }
    }

    #if os(macOS)
    /// The picture in picture window takes the shape the video shows in, its pixels' shape and rotation counted.
    private func pictureShapeChanged(_ videoParams: String?) {
        guard let aspect = MpvState.shared.displayAspect(videoParams: videoParams)?.doubleValue else { return }
        DispatchQueue.main.async { [surface] in
            MainActor.assumeIsolated { surface.pictureInPicture.follow(aspect: aspect) }
        }
    }
    #endif

    /// The surface or the picture on it changed (a rotation, a resize, another file's shape): a stretched picture takes
    /// the surface's new shape, and on iOS lifted subtitles follow the picture.
    private func osdDimensionsChanged(_ osdDimensions: String?) {
        let aspect = MpvState.shared.surfaceAspect(osdDimensions: osdDimensions)?.doubleValue
        var changed = aspect != surfaceAspect
        surfaceAspect = aspect
        // The picture as mpv places it without a crop (its margins are the bars): what a stretch scales to the surface.
        if videoLayout.fit != .cover, let dimensions = MpvState.shared.osdDimensions(osdDimensions: osdDimensions) {
            let pictureWidth = dimensions.width - dimensions.left - dimensions.right
            let pictureHeight = dimensions.height - dimensions.top - dimensions.bottom
            if pictureWidth > 0, pictureHeight > 0 {
                let stretch = (x: dimensions.width / pictureWidth, y: dimensions.height / pictureHeight)
                if abs(stretch.x - pictureStretch.x) > 0.001 || abs(stretch.y - pictureStretch.y) > 0.001 {
                    pictureStretch = stretch
                    changed = true
                }
            }
        }
        if changed { applyVideoLayout() }
        #if os(iOS)
        pictureFrame = MpvState.shared.subtitleFrame(osdDimensions: osdDimensions)
        updateSubtitleFrame()
        #endif
    }

    #if os(iOS)
    /// The frame text subtitles go by (`sub-use-margins`): the picture, or the screen while the picture runs past it.
    private func updateSubtitleFrame() {
        let frame = videoLayout.overflows ? SubtitleFrame.companion.SCREEN : pictureFrame
        guard frame != subtitleFrame else { return }
        subtitleFrame = frame
        applySubtitlePosition()
    }
    #endif

    private func endFile(_ endFile: MpvEndFile) {
        log.notice("file ended (reason \(endFile.reason.rawValue)); the VO dropped \(self.droppedFrames) frames")
        lifecycle.endFileOf(
            load: entries.loadOf(entry: KotlinLong(value: endFile.playlistEntryId)),
            reason: endFile.reason.rawValue,
            error: endFile.error,
            message: endFile.errorMessage
        )
    }

    /// mpv's own lines go to the unified log (kept on disk, public), redacted as the core hands them over (`mpv`'s
    /// `redact`): mpv names the URL it failed to open ("Failed to open <url>."), and stream URLs carry API keys. The
    /// lifecycle takes the line too: FFmpeg's HTTP protocol names the status only in its log ("HTTP error 404 Not
    /// Found"), and the error lines name the failure; libmpv hands over its queued events before its log lines, and
    /// `publish` runs once the drain has both.
    private func logMessage(_ message: MpvLogMessage) {
        lifecycle.logLine(text: message.text, error: message.level.isFailure, prefix: message.prefix, warning: message.level <= .warn)
        let type: OSLogType = switch message.level {
        case .fatal, .error: .error
        case .warn, .info: .default
        default: .debug
        }
        log.log(
            level: type,
            "[\(message.prefix, privacy: .public)] \(message.levelName, privacy: .public): \(message.text, privacy: .public)"
        )
    }

    // MARK: Stats

    /// Starts a stats reading (on `queue`): `MpvState`'s stats properties from mpv, the text ones as strings and the
    /// numbers as doubles, and the display from the surface on the main thread, which hands it back here (nothing waits
    /// for either). They are read rather than observed: `video-bitrate`, `audio-bitrate` and `vo-delayed-frame-count`
    /// change with every frame (mpv's per-tick group), and none of it is wanted while the info is closed.
    /// `finishStatsReading` commits the answers as one, so a reading publishes once.
    private func readStats() {
        guard mpv.isRunning, statsWanted else { return }
        statsReadings += 1
        let id = statsReadings
        let texts = MpvState.shared.STATS_TEXT_PROPERTIES
        let numbers = MpvState.shared.STATS_NUMBER_PROPERTIES
        statsReading = StatsReading(
            id: id, run: statsRun, fileStarts: fileStarts, started: .now(), awaited: texts.count + numbers.count
        )
        for name in texts {
            mpv.getProperty(name, format: .string) { [weak self] in self?.statsReplied($0, name: name, reading: id) }
        }
        for name in numbers {
            mpv.getProperty(name, format: .double) { [weak self] in self?.statsReplied($0, name: name, reading: id) }
        }
        let run = statsRun
        DispatchQueue.main.async { [weak self, surface] in
            let display = MainActor.assumeIsolated { surface.displayOutput() }
            guard let self else { return }
            queue.async { self.displayRead(display, run: run) }
        }
    }

    /// mpv's answer to a stats read; one of an earlier reading is dropped. An error (the property unavailable: no
    /// video, no cache) leaves the property without a value.
    private func statsReplied(_ result: Result<MpvValue, MpvError>, name: String, reading id: UInt64) {
        guard var reading = statsReading, reading.id == id else { return }
        reading.awaited -= 1
        if case let .success(value) = result {
            reading.texts[name] = value.string
            reading.numbers[name] = value.double
        }
        statsReading = reading
        finishStatsReading()
    }

    private func displayRead(_ display: DisplayOutput, run: UInt64) {
        guard var reading = statsReading, reading.run == run, reading.display == nil else { return }
        reading.display = display
        statsReading = reading
        finishStatsReading()
        publish()
    }

    /// The surface shows the video in another dynamic range (iOS, tvOS: `VideoSurface.onOutputRangeChange`), as its
    /// `displayOutput()` reports it: what the display gets.
    private func surfaceRangeRead(_ display: DisplayOutput) {
        lifecycle.outputRange(range: display.dynamicRange)
        publish()
    }

    /// Once every answer of the reading is in: the lifecycle takes it, with how the system renders the audio where it
    /// says (iOS, tvOS), unless a load came meanwhile (the next reading is the new file's), and the next reading starts
    /// `statsInterval` after this one started.
    private func finishStatsReading() {
        guard let reading = statsReading, reading.awaited == 0, let display = reading.display else { return }
        statsReading = nil
        if reading.fileStarts == fileStarts {
            #if os(macOS)
            let rendering: AudioRendering? = nil
            #else
            let rendering = PlaybackAudioSession.rendering
            #endif
            lifecycle.stats(reading: MpvState.shared.stats(
                text: { reading.texts[$0] },
                number: { reading.numbers[$0].map { KotlinDouble(double: $0) } },
                display: MpvState.DisplayMode(
                    width: display.width.map { KotlinInt(int: Int32(clamping: $0)) },
                    height: display.height.map { KotlinInt(int: Int32(clamping: $0)) },
                    refreshRate: display.refreshRate.map { KotlinDouble(double: $0) }
                ),
                audioRendering: rendering
            ))
        }
        let run = reading.run
        queue.asyncAfter(deadline: reading.started + Self.statsInterval) { [weak self] in
            guard let self, statsRun == run else { return }
            readStats()
        }
    }

    // MARK: Display

    /// How long the start gate waits for `video-params` after the first frame. Property changes trail events, so
    /// the format normally arrives in the same or the next drain; this only bounds a file whose video never reports
    /// one, which would otherwise never start.
    private static let videoParamsWait: DispatchTimeInterval = .seconds(2)

    /// Runs after every drain: opens the start gate once the first frame is up and the display is ready for the video's
    /// format, and keeps the display in step with the format after that.
    private func updateDisplay() {
        guard lifecycle.state.loaded, lifecycle.state.loadId != stoppedLoad else { return }
        guard var shut = gate, !shut.presenting else {
            // A format change within the file (another video track, a stream that changes resolution or range), also
            // while the gate waits for the display: the surface's wait for the display then covers the new format too,
            // so the file starts once the display has settled for the format it plays in.
            if let format = displayFormat, format != presentedFormat { present(format, then: nil) }
            return
        }
        let format = displayFormat
        if format == nil, selectedVideoTrack != nil {
            if !shut.timeoutArmed {
                shut.timeoutArmed = true
                gate = shut
                let load = shut.load
                queue.asyncAfter(deadline: .now() + Self.videoParamsWait) { [weak self] in
                    self?.videoParamsTimedOut(load)
                }
            }
            return
        }
        shut.presenting = true
        gate = shut
        let load = shut.load
        guard let format, format != presentedFormat else { return openGate(load) }
        present(format) { [weak self] in
            guard let self else { return }
            queue.async { self.openGate(load) }
        }
    }

    /// What the display should be set up for, once the video output is configured.
    private var displayFormat: MpvDisplayFormat? {
        guard let video = lifecycle.state.video else { return nil }
        return MpvDisplayFormat(video: video, doviLevel: lifecycle.videoTracks.first { $0.selected }?.doviLevel?.intValue)
    }

    private var selectedVideoTrack: Track? { lifecycle.state.tracks.first { $0.kind == .video && $0.selected } }

    private func videoParamsTimedOut(_ load: Int64) {
        guard let gate, gate.load == load, !gate.presenting else { return }
        log.error("no video format after the first frame; starting playback without one")
        openGate(load)
    }

    private func present(_ format: MpvDisplayFormat, then completion: (@Sendable () -> Void)?) {
        presentedFormat = format
        log.notice(
            """
            display format \(DynamicRange.of(format.dynamicRange).name, privacy: .public) \(format.width)x\(format.height) \
            \(format.refreshRate ?? 0, format: .fixed(precision: 3)) Hz dovi=\(format.doviProfile ?? 0).\(format.doviLevel ?? 0)
            """
        )
        DispatchQueue.main.async { [surface] in
            MainActor.assumeIsolated { surface.present(format, completion: completion ?? {}) }
        }
    }

    private func openGate(_ load: Int64) {
        guard let gate, gate.load == load, load != stoppedLoad else { return }
        self.gate = nil
        // While the gate holds, the state's pause is the caller's.
        let paused = lifecycle.state.paused
        log.notice("start gate open: the display is ready (\(paused ? "stays paused" : "plays", privacy: .public))")
        // Reported at once; mpv's own `pause` change confirms it.
        lifecycle.endHold(paused: paused)
        if !paused { setProperty("pause", "no") }
        publish()
    }

    // MARK: State

    private func publish() {
        if !released, let end = lifecycle.takeLiveEnd() { liveEnded(end) }
        guard let listener, !released, let state = lifecycle.publishable() else { return }
        logChanges(state)
        listener.onState(state: state)
        #if DEBUG
        debug.reportEngine(state: state)
        #endif
    }

    /// The unified-log record of a run: what the engine reports, one line per changed facet, each built only when what
    /// it reads changed (a publish comes with every observed property: the position, the cache, the clocks). The
    /// position line changes every second and stays at info level (memory only unless streamed); the rest change a few
    /// times per file and persist.
    private func logChanges(_ state: EngineState) {
        let now = LogSource(state: state, gate: gate != nil, transfer: lifecycle.transfer, videoTracks: lifecycle.videoTracks)
        let last = loggedFrom
        loggedFrom = now
        func changed(_ same: (LogSource, LogSource) -> Bool) -> Bool { last.map { !same($0, now) } ?? true }
        if changed(LogSource.samePlayback) { logChange("state", state.playbackSummary(gate: now.gate), .info) }
        if changed(LogSource.sameVideo) { logChange("video", state.videoSummary(transfer: now.transfer)) }
        if changed(LogSource.sameAudio) { logChange("audio", state.audioSummary) }
        if changed(LogSource.sameTracks) { logChange("tracks", state.trackSummary(videoTracks: now.videoTracks)) }
        if changed(LogSource.sameSettings) { logChange("settings", state.settingsSummary) }
    }

    private func logChange(_ name: String, _ line: String, _ level: OSLogType = .default) {
        guard logged[name] != line else { return }
        logged[name] = line
        log.log(level: level, "\(name, privacy: .public) \(line, privacy: .public)")
    }

    private func fail(_ message: String, kind: EngineErrorKind = .other) {
        log.error("\(message, privacy: .public)")
        lifecycle.fail(error: EngineError(message: message, httpStatus: nil, kind: kind))
        publish()
    }
}

/// A load's file as mpv gets it (`MpvPlayerEngine.load`): its URL and its values as mpv's properties (`MpvLoad`).
private struct LoadFile {
    let url: String
    let decodingOptions: [String: String]
    let fileProperties: [String: String]
    let headerFields: String
}

/// A stats reading under way (`MpvPlayerEngine.readStats`): the answers so far and how many it still waits for.
private struct StatsReading {
    /// Its place among the readings (`MpvPlayerEngine.statsReadings`): an answer to an earlier one is dropped.
    let id: UInt64
    /// The run of `setStatsWanted` it belongs to.
    let run: UInt64
    /// The engine's `fileStarts` when it started: a load since makes it the replaced file's.
    let fileStarts: UInt64
    let started: DispatchTime
    /// mpv's answers still to come.
    var awaited: Int
    /// mpv's answers so far: `MpvState.STATS_TEXT_PROPERTIES` as text, `STATS_NUMBER_PROPERTIES` as numbers.
    var texts: [String: String] = [:]
    var numbers: [String: Double] = [:]
    /// The display as the surface reported it; nil until it has.
    var display: DisplayOutput?
}

/// Each load starts paused and plays once its first frame is up and the display is set up for the video: on tvOS
/// that can be an HDMI mode switch that blanks the screen for seconds, and playing through it would lose the start.
/// Until it opens the lifecycle holds: the state buffers, and reports the caller's pause. A stopped load's stays shut
/// (`MpvPlayerEngine.stop`).
private struct StartGate: Equatable {
    /// The load it holds the start of (`MpvLifecycle.load`).
    let load: Int64
    /// The display format has gone to the surface; the gate opens when the surface reports the display ready.
    var presenting = false
    /// The wait for `video-params` after the first frame is bounded (`MpvPlayerEngine.videoParamsWait`).
    var timeoutArmed = false
}

/// What `logChanges` builds the log lines from: the published state and the engine's own facts each line reads. Each
/// `same…` compares the fields one facet's line reads.
private struct LogSource {
    let state: EngineState
    let gate: Bool
    let transfer: String?
    let videoTracks: [MpvState.VideoTrack]

    static func samePlayback(_ lhs: Self, _ rhs: Self) -> Bool {
        let left = lhs.state, right = rhs.state
        return Int(left.positionSeconds) == Int(right.positionSeconds) && left.durationSeconds == right.durationSeconds
            && left.paused == right.paused && lhs.gate == rhs.gate && left.buffering == right.buffering
            && left.loaded == right.loaded && left.playbackRestarts == right.playbackRestarts && left.seekable == right.seekable
            && left.eof == right.eof && left.cacheStartSeconds?.intValue == right.cacheStartSeconds?.intValue
            && left.error == right.error
    }

    static func sameVideo(_ lhs: Self, _ rhs: Self) -> Bool {
        lhs.state.video == rhs.state.video && lhs.transfer == rhs.transfer && lhs.state.hwdec == rhs.state.hwdec
    }

    static func sameAudio(_ lhs: Self, _ rhs: Self) -> Bool {
        lhs.state.audio == rhs.state.audio && lhs.state.audioPassthrough == rhs.state.audioPassthrough
    }

    static func sameTracks(_ lhs: Self, _ rhs: Self) -> Bool {
        lhs.state.tracks == rhs.state.tracks && lhs.videoTracks == rhs.videoTracks
    }

    static func sameSettings(_ lhs: Self, _ rhs: Self) -> Bool {
        let left = lhs.state, right = rhs.state
        return left.speed == right.speed && left.subtitleDelaySeconds == right.subtitleDelaySeconds
            && left.audioDelaySeconds == right.audioDelaySeconds && left.volume == right.volume && left.muted == right.muted
            && left.chapters.count == right.chapters.count && left.audioDevice == right.audioDevice
            && left.audioDevices.count == right.audioDevices.count
    }
}

/// Log lines (diagnostics, not user-visible text).
private extension EngineState {
    func playbackSummary(gate: Bool) -> String {
        let error = error.map { " error=\($0.message) http=\($0.httpStatus.map { String($0.intValue) } ?? "-")" } ?? ""
        return "position=\(Int(positionSeconds)) duration=\(String(format: "%.2f", durationSeconds)) paused=\(paused) "
            + "gate=\(gate) buffering=\(buffering) "
            + "loaded=\(loaded) restarts=\(playbackRestarts) seekable=\(seekable) eof=\(eof)"
            + " cache-start=\(cacheStartSeconds.map { String(Int($0.doubleValue)) } ?? "-")\(error)"
    }

    func videoSummary(transfer: String?) -> String {
        guard let video else { return "none hwdec=\(hwdec ?? "-")" }
        let dovi = video.dynamicRange == .dolbyVision ? " dovi=\(video.doviProfile.map { String($0.intValue) } ?? "?")" : ""
        return "\(video.width)x\(video.height) \(video.codec ?? "-") \(video.fps.map { String(format: "%.3f", $0.doubleValue) } ?? "-") fps "
            + "range=\(video.dynamicRange.name)\(dovi) gamma=\(transfer ?? "-") hwdec=\(hwdec ?? "-")"
    }

    var audioSummary: String {
        guard let audio else { return "none" }
        return "\(audio.codec ?? "-") channels=\(audio.channels.map { String($0.intValue) } ?? "-") "
            + "rate=\(audio.sampleRate.map { String($0.intValue) } ?? "-") passthrough=\(audioPassthrough)"
    }

    func trackSummary(videoTracks: [MpvState.VideoTrack]) -> String {
        tracks.map { track in
            let kind = switch track.kind {
            case .video: "video"
            case .audio: "audio"
            case .subtitle: "sub"
            }
            var flags: [String] = []
            if track.selected { flags.append("selected") }
            if track.isDefault { flags.append("default") }
            if track.forced { flags.append("forced") }
            if track.hearingImpaired { flags.append("sdh") }
            if track.visualImpaired { flags.append("ad") }
            if track.external { flags.append("external") }
            if let channels = track.channels { flags.append("\(channels.intValue)ch") }
            if let profile = videoTracks.first(where: { $0.id == track.id })?.doviProfile { flags.append("dvhe.\(profile.intValue)") }
            return "\(kind)#\(track.id) \(track.codec ?? "-") \(track.language ?? "-") [\(flags.joined(separator: ","))]"
        }.joined(separator: "; ")
    }

    var settingsSummary: String {
        "speed=\(speed) sub-delay=\(subtitleDelaySeconds) audio-delay=\(audioDelaySeconds) volume=\(volume) muted=\(muted)"
            + " chapters=\(chapters.count) audio-device=\(audioDevice) devices=\(audioDevices.count)"
    }
}

/// The engine's mpv property writes for the shared audio reconciler (`MpvPlayerEngine.audio`).
private final class AudioPropertyWriter: MpvPropertyWriter {
    private let body: (String, String) -> Void

    init(_ body: @escaping (String, String) -> Void) {
        self.body = body
    }

    func write(name: String, value: String) throws {
        body(name, value)
    }
}
