import AVFoundation
import Foundation
import Observation
import OSLog
import SwiftUI
import TortugaKit
#if os(macOS)
import CoreMedia
#endif

private let log = Logger(subsystem: "com.edde746.tortuga", category: "mpv")

/// Debug builds: the engine's side of the UI tests' probes (`PlayerProbes`), held by `MpvPlayerEngine.debug`: the
/// readings it hands what mpv reports, and the `-mpvMute` launch argument. The engine calls it on its queue, which its
/// own state is confined to, as the engine's is; the readings are the main actor's.
final class EngineDebug: @unchecked Sendable {
    /// The UI tests' view of the engine's loads, position and audio output (`EngineReading`).
    let engineReading: EngineReading
    /// `engineReading`'s summary as last handed over.
    private var engineSummary = ""
    /// Its fields from the last publish (`reportEngine`), and the audio output's as mpv last reported them
    /// (`audioChanged`).
    private var engineFields = "loads=0"
    private var audioOutput = "none"
    private var spdif = "none"
    private var outputFormat = "none"
    /// mpv's `avsync` as last reported, to a tenth of a second (`avSyncChanged`).
    private var avSync = "none"
    #if !os(macOS)
    /// Whether the audio session mixes with other apps' audio as the audio output mpv last reported left it (`mixes`,
    /// `solo`): a mixable session gets no Now Playing and no remote media controls.
    private var audioSession = "none"
    #endif
    #if os(iOS)
    /// The UI tests' view of where mpv holds the subtitles (`SubtitlePlacement`).
    let subtitlePlacement: SubtitlePlacement
    /// `sub-pos` as mpv last reported it.
    private var reportedSubtitlePosition: Double?
    #endif
    #if os(macOS)
    /// The UI tests' view of the AVFoundation output's display layer clock (`DisplayClockReading`).
    let displayClock: DisplayClockReading

    @MainActor
    init(displayLayer: AVSampleBufferDisplayLayer) {
        engineReading = EngineReading()
        displayClock = DisplayClockReading(layer: displayLayer)
    }
    #else
    @MainActor
    init() {
        engineReading = EngineReading()
        #if os(iOS)
        subtitlePlacement = SubtitlePlacement()
        #endif
    }
    #endif

    #if os(macOS)
    /// The engine's mpv handle started or went (`VideoTeardownLog.handles`).
    func handleCreated() {
        DispatchQueue.main.async { MainActor.assumeIsolated { VideoTeardownLog.shared.handles += 1 } }
    }

    func handleDestroyed() {
        DispatchQueue.main.async { MainActor.assumeIsolated { VideoTeardownLog.shared.handles -= 1 } }
    }
    #endif

    /// mpv's startup options from the launch arguments (UserDefaults' argument domain), in the order they are set:
    /// - `-mpvMute YES`: UI-test runs on a Mac someone works at (the harness run locally) start mpv muted, so the test
    ///   media's tones stay silent while the audio output, its format and the info panel's rows stay as they are;
    /// - `-mpvOption <name>=<value>`: one more startup option, for EngineFailureTests' option mpv rejects.
    static var startupOptions: [(name: String, value: String)] {
        var options: [(name: String, value: String)] = []
        if UserDefaults.standard.bool(forKey: "mpvMute") {
            log.notice("mpv starts muted by launch argument (-mpvMute)")
            options.append(("mute", "yes"))
        }
        if let option = UserDefaults.standard.string(forKey: "mpvOption"), let equals = option.firstIndex(of: "=") {
            let name = String(option[..<equals])
            log.notice("mpv option \(name, privacy: .public) by launch argument (-mpvOption)")
            options.append((name, String(option[option.index(after: equals)...])))
        }
        return options
    }

    /// Hands `engineReading` the loads so far (the state's load id: the engine's loads count from 1), the position,
    /// where what mpv holds read around it starts, the video track it decodes and its speed (after each publish).
    func reportEngine(state: EngineState) {
        engineFields = "loads=\(state.loadId) position=\(String(format: "%.1f", state.positionSeconds)) "
            + "cacheStart=\(state.cacheStartSeconds.map { String(format: "%.1f", $0.doubleValue) } ?? "none") "
            + "video=\(state.tracks.first { $0.kind == .video && $0.selected }.map { String($0.id) } ?? "no") "
            + "speed=\(String(format: "%.2f", state.speed))"
        handOverEngine()
    }

    /// mpv reported one of the audio output's properties: `current-ao`, `audio-spdif` or `audio-out-params/format`. An
    /// output sets the audio session's category as it opens, before mpv reports it.
    func audioChanged(_ name: String, _ value: String?) {
        let shown = value.flatMap { $0.isEmpty ? nil : $0 } ?? "none"
        switch name {
        case "current-ao":
            audioOutput = shown
            #if !os(macOS)
            audioSession = AVAudioSession.sharedInstance().categoryOptions.contains(.mixWithOthers) ? "mixes" : "solo"
            #endif
        case "audio-spdif": spdif = shown
        default: outputFormat = shown
        }
        handOverEngine()
    }

    /// mpv reported `avsync`: the audio clock less the video's, seconds.
    func avSyncChanged(_ value: Double?) {
        avSync = value.map { String(format: "%.1f", $0) } ?? "none"
        handOverEngine()
    }

    private func handOverEngine() {
        var summary = "\(engineFields) ao=\(audioOutput) spdif=\(spdif) format=\(outputFormat) avsync=\(avSync)"
        #if !os(macOS)
        summary += " session=\(audioSession)"
        #endif
        guard summary != engineSummary else { return }
        engineSummary = summary
        DispatchQueue.main.async { [engineReading] in
            MainActor.assumeIsolated { engineReading.summary = summary }
        }
    }

    #if os(iOS)
    /// mpv reported `sub-pos`: hands it to `subtitlePlacement` with the frame and the controls' lift as they are now.
    func subtitlePositionChanged(_ position: Double?, frame: SubtitleFrame, controlsLift: Double) {
        reportedSubtitlePosition = position
        reportSubtitles(frame: frame, controlsLift: controlsLift)
    }

    /// Hands `subtitlePlacement` mpv's `sub-pos`, the frame and the controls' lift as they are now.
    func reportSubtitles(frame: SubtitleFrame, controlsLift: Double) {
        let summary = String(
            format: "sub-pos=%.2f; frame=%.0f,%.0f,%.0f; controls=%.3f",
            reportedSubtitlePosition ?? -1, frame.height, frame.top, frame.bottom, controlsLift
        )
        DispatchQueue.main.async { [subtitlePlacement] in
            MainActor.assumeIsolated { subtitlePlacement.summary = summary }
        }
    }
    #endif
}

#if os(iOS)
/// Debug builds: where mpv holds the subtitles, for the UI tests' probe `player.subtitlePosition` (`PlayerProbes`):
/// `sub-pos=<mpv's sub-pos>; frame=<h>,<mt>,<mb>; controls=<lift>`, the frame the engine placed them in (the output's
/// height and the bands above and below the picture, in pixels; `1,0,0`, the whole surface, until mpv has an output)
/// and the controls' share of the surface it was given. mpv draws the subtitles into the video, out of XCUITest's reach.
@MainActor
@Observable
final class SubtitlePlacement {
    var summary = "sub-pos=none"
}
#endif

#if os(macOS)
/// Debug builds: how often the AVFoundation output's display layer clock jumped since the playback began (the layer's
/// `controlTimebase`, which vo_avfoundation sets: its `CMTimebase.timeJumped`), for the UI tests' probe
/// `player.displayClock` (`jumps=<n>`, `PlayerProbes`). On mpv's host clock no seek moves it; on media time each one does.
@MainActor
@Observable
final class DisplayClockReading {
    private(set) var jumps = 0
    @ObservationIgnored private weak var layer: AVSampleBufferDisplayLayer?
    @ObservationIgnored nonisolated(unsafe) private var observer: (any NSObjectProtocol)?

    init(layer: AVSampleBufferDisplayLayer) {
        self.layer = layer
        observer = NotificationCenter.default.addObserver(forName: CMTimebase.timeJumped, object: nil, queue: .main) {
            [weak self] note in
            let timebase = (note.object as AnyObject?).map(ObjectIdentifier.init)
            MainActor.assumeIsolated { self?.jumped(timebase) }
        }
    }

    deinit {
        if let observer { NotificationCenter.default.removeObserver(observer) }
    }

    private func jumped(_ timebase: ObjectIdentifier?) {
        guard let clock = layer?.controlTimebase, timebase == ObjectIdentifier(clock) else { return }
        jumps += 1
    }
}

/// Debug builds: for the UI tests' probe `app.videoTeardown` (`VideoTeardownProbe`), each time a playback's display
/// layer (the AVFoundation output's) left the window: `hidden` or `visible`, and whether an mpv handle was still alive
/// (`mpv=alive`) or every one was gone (`mpv=gone`), one line per playback.
@MainActor
@Observable
final class VideoTeardownLog {
    static let shared = VideoTeardownLog()

    private(set) var lines: [String] = []
    /// mpv handles alive (`EngineDebug.handleCreated`, `handleDestroyed`).
    @ObservationIgnored var handles = 0

    func displayLayerLeft(hidden: Bool) {
        lines.append("\(hidden ? "hidden" : "visible") mpv=\(handles > 0 ? "alive" : "gone")")
    }
}

/// Debug builds: `VideoTeardownLog`'s lines (`none` before the first), as the label of an element the UI tests read
/// (`app.videoTeardown`) once the player is gone.
struct VideoTeardownProbe: View {
    var body: some View {
        let lines = VideoTeardownLog.shared.lines
        Color.clear
            .frame(width: 1, height: 1)
            .accessibilityElement()
            .accessibilityLabel(Text(verbatim: lines.isEmpty ? "none" : lines.joined(separator: "\n")))
            .accessibilityIdentifier("app.videoTeardown")
            .allowsHitTesting(false)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomLeading)
    }
}
#endif

/// Debug builds: the playbacks' engines (`MpvPlayerEngine`) and video surfaces (`VideoSurface`) alive, for the UI tests'
/// probe `app.playbackObjects` (`PlaybackObjectsProbe`): a closed playback lets go of both. Each one made and gone counts
/// on the main actor, whichever thread its last reference went on.
@MainActor
@Observable
final class PlaybackObjects {
    static let shared = PlaybackObjects()

    private(set) var engines = 0
    private(set) var surfaces = 0

    nonisolated static func engine(_ change: Int) {
        DispatchQueue.main.async { MainActor.assumeIsolated { shared.engines += change } }
    }

    nonisolated static func surface(_ change: Int) {
        DispatchQueue.main.async { MainActor.assumeIsolated { shared.surfaces += change } }
    }
}

/// Debug builds: `PlaybackObjects` as `engines=<n> surfaces=<n>`, the label of an element the UI tests read
/// (`app.playbackObjects`) with the player closed.
struct PlaybackObjectsProbe: View {
    var body: some View {
        let objects = PlaybackObjects.shared
        Color.clear
            .frame(width: 1, height: 1)
            .accessibilityElement()
            .accessibilityLabel(Text(verbatim: "engines=\(objects.engines) surfaces=\(objects.surfaces)"))
            .accessibilityIdentifier("app.playbackObjects")
            .allowsHitTesting(false)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomLeading)
    }
}

/// Debug builds: the engine's loads, position, speed and audio output, for the UI tests' probe `player.engine`
/// (`PlayerProbes`):
/// `loads=<n> position=<s> cacheStart=<s|none> video=<id|no> speed=<x> ao=<name|none> spdif=<codecs|none>
/// format=<format|none> avsync=<s|none>` and on iOS and tvOS `session=<mixes|solo|none>`, the loads of this playback so
/// far (a live rewind's reopen is one), mpv's position in the open file, where what it holds read around the position
/// starts (`EngineState.cacheStartSeconds`), which the live tests tell a seek within what mpv holds from a reopen by,
/// the video track mpv decodes (`no` while none, as in the background on iOS: `setVideoSuspended`), mpv's `speed`,
/// mpv's `current-ao`, `audio-spdif` and `audio-out-params/format` (`spdif-eac3` while passthrough is in effect), which
/// the passthrough tests read, and whether the audio session mixes with other apps' audio once that output opened.
@MainActor
@Observable
final class EngineReading {
    var summary = "loads=0"
}
