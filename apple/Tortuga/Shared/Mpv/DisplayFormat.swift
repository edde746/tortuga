import MpvEngine
import TortugaKit

/// The display format (`MpvDisplayFormat`, mpv-build's engine) the engine hands its `VideoSurface` once a file's first
/// frame is up, which shows it as the shared `OutputPolicy`'s plan says: EDR on iOS and the Mac, `AVDisplayManager`
/// criteria on tvOS (display-mode and HDR switching are native, not shared).
extension MpvDisplayFormat {
    /// The shown `video` (`MpvState.videoInfo`) and its track's Dolby Vision level (`MpvState.videoTracks`), which counts
    /// only for Dolby Vision. The rate is the track's `demux-fps` (`VideoInfo.fps`) snapped to the standard rate it
    /// stands for (`OutputPolicy.contentRate`), nil where it declares none; `tall` is the shared `VideoInfo.tall`
    /// (Android's rule too), which the iPhone's player follows the device for (`PlayerOrientation`).
    init(video: VideoInfo, doviLevel: Int?) {
        self.init(
            dynamicRange: MpvDynamicRange(video.dynamicRange),
            width: Int(video.width),
            height: Int(video.height),
            refreshRate: video.fps.flatMap { OutputPolicy.shared.contentRate(fps: $0.doubleValue)?.doubleValue },
            doviProfile: video.doviProfile?.intValue,
            doviLevel: doviLevel,
            tall: video.tall
        )
    }
}

extension MpvDynamicRange {
    init(_ range: DynamicRange) {
        self = switch range {
        case .sdr: .sdr
        case .hdr10: .hdr10
        case .hlg: .hlg
        case .dolbyVision: .dolbyVision
        }
    }
}

extension DynamicRange {
    /// The shared model's range for `range`.
    static func of(_ range: MpvDynamicRange) -> DynamicRange {
        switch range {
        case .sdr: .sdr
        case .hdr10: .hdr10
        case .hlg: .hlg
        case .dolbyVision: .dolbyVision
        }
    }
}

/// The screen as the platform reports it: its mode in pixels and its refresh rate (`PlaybackStats`' display fields),
/// and the dynamic range the video goes out in (`EngineState.outputDynamicRange` where mpv doesn't say); nil where
/// nothing reports it. The engine reads it from its surface (`VideoSurface.displayOutput()`) with each stats reading,
/// and on iOS and tvOS whenever the surface's range may have changed (`onOutputRangeChange`): vo_avfoundation doesn't
/// tell mpv the display's mode, so mpv's `display-width`, `display-height` and `display-fps` stay unavailable.
struct DisplayOutput: Equatable, Sendable {
    var width: Int?
    var height: Int?
    var refreshRate: Double?
    var dynamicRange: DynamicRange?
}
