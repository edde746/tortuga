#if os(iOS)
import AVFoundation
import MediaPlayer
import OSLog
import SwiftUI
import TortugaKit

private let log = Logger(subsystem: "com.edde746.tortuga", category: "player")

/// The screen's brightness and the system's volume, which swipes up and down the video change (the shared player's
/// `DeviceLevels`): one for the process, the platform's `deviceLevels`. Main thread.
///
/// The brightness is the screen's, for the whole system: the level the app's screen (its window scene's: an iPhone Duo's
/// inner or cover display) had before the first swipe comes back to that screen as the player closes (the shared
/// playback's end), as the app resigns active (Control Center, Notification Center, the app switcher, a call; VLC for
/// iOS gives it back there too) and as picture in picture starts (`PlayerScreen`), and the next swipe starts from the
/// screen's own level again. A swipe after the app moved to another screen first gives the screen it left its own level
/// back, then starts from the new screen's. Between those the swipes go on from the level they set, which the
/// simulator's screen doesn't read back.
///
/// The volume is the system's, set as VLC for iOS 3.7.3 sets it, iOS offering apps no other way: through the slider of
/// an `MPVolumeView` among the player's views (`SystemVolumeControl`), nearly transparent, which also keeps the system's
/// volume panel away while it is there; the slider's value set a moment later, the audio session active. It is there
/// only while a swipe changes the volume and 2 seconds after, so the volume buttons show the system's panel.
@MainActor
final class TouchLevels: NSObject, @preconcurrency DeviceLevels {
    static let shared = TouchLevels()

    /// The system's volume control, in `volumeHost` while a swipe changes the volume (`showVolumeView`).
    private let volumeView: MPVolumeView
    /// The player's place for it (`SystemVolumeControl`).
    fileprivate weak var volumeHost: UIView?
    /// When `volumeView` was last put there.
    private var volumeViewCame = ContinuousClock.now
    /// Takes `volumeView` out again.
    private var volumeViewLeaves: Task<Void, Never>?

    /// The screen the swipes since the last restore set, its level before the first of them, and the level they set.
    private var brightness: (screen: UIScreen, before: CGFloat, level: CGFloat)?
    /// The volume the last swipe set, and when. The system reports a volume set through the slider a moment later, so
    /// the moves of one swipe go on from the level the last one set, and a swipe after `volumeSettles` from what the
    /// system reports (the volume buttons may have moved it).
    private var volume: (level: Float, at: ContinuousClock.Instant)?
    private static let volumeSettles = Duration.seconds(1)

    override private init() {
        volumeView = MPVolumeView(frame: CGRect(x: 0, y: 0, width: 1, height: 1))
        // Not hidden, which would bring the system's volume panel back: transparent to the eye alone.
        volumeView.alpha = 0.00001
        volumeView.isUserInteractionEnabled = false
        super.init()
        NotificationCenter.default.addObserver(self, selector: #selector(resignActive), name: UIApplication.willResignActiveNotification, object: nil)
    }

    func adjustBrightness(delta: Double) -> Double {
        guard let screen = ApplePlatform.windowScreen else {
            log.error("brightness: the app has no screen")
            return 0
        }
        // The app moved to another screen: the one it left gets its own level back.
        if let held = brightness, held.screen !== screen { restoreBrightness() }
        let from = brightness?.level ?? screen.brightness
        let level = min(max(from + CGFloat(delta), 0), 1)
        brightness = (screen, brightness?.before ?? screen.brightness, level)
        screen.brightness = level
        return Double(level)
    }

    func restoreBrightness() {
        guard let held = brightness else { return }
        brightness = nil
        held.screen.brightness = held.before
    }

    func adjustVolume(delta: Double) -> Double {
        let session = AVAudioSession.sharedInstance()
        let now = ContinuousClock.now
        let swiping = volume.map { now - $0.at < Self.volumeSettles } ?? false
        showVolumeView()
        guard volumeView.window != nil, let slider = volumeSlider else {
            // No volume to set where the control shows no slider (the simulators, a route without one): the level
            // stays the system's. Said once a swipe.
            if !swiping { log.error("system volume: the volume control has no slider in a window") }
            volume = (session.outputVolume, now)
            return Double(session.outputVolume)
        }
        let from: Float
        if swiping, let volume {
            from = volume.level
        } else {
            do {
                try session.setActive(true)
            } catch {
                log.error("system volume: audio session activation: \(error.localizedDescription, privacy: .public)")
            }
            from = session.outputVolume
        }
        let level = min(max(from + Float(delta), 0), 1)
        volume = (level, now)
        // A control just put there takes a moment to keep the system's panel away: no move of the swipe sets the slider
        // before that, and by then the swipe may have gone on.
        let ready = max(volumeViewCame + .milliseconds(100), .now + .milliseconds(10))
        Task { @MainActor in
            try? await Task.sleep(until: ready, clock: .continuous)
            if let latest = self.volume { slider.value = latest.level }
        }
        return Double(level)
    }

    /// Puts the volume control among the player's views until 2 seconds after the last call.
    private func showVolumeView() {
        if let volumeHost, volumeView.superview !== volumeHost {
            volumeHost.addSubview(volumeView)
            volumeViewCame = .now
        }
        volumeViewLeaves?.cancel()
        volumeViewLeaves = Task { [volumeView] in
            do { try await Task.sleep(for: .seconds(2)) } catch { return }
            volumeView.removeFromSuperview()
        }
    }

    /// The volume control's slider, which sets the system's volume.
    var volumeSlider: UISlider? {
        volumeView.subviews.lazy.compactMap { $0 as? UISlider }.first
    }

    @objc private func resignActive() {
        restoreBrightness()
    }
}

/// The place of the system's volume control (`TouchLevels`) among the player's views, where its slider sets the
/// system's volume and keeps the system's volume panel away. It is a container that lists no accessibility
/// elements: VoiceOver otherwise finds the control's own AirPlay button and volume label in the player's middle, behind
/// play/pause, which SwiftUI's accessibility modifiers don't hide.
struct SystemVolumeControl: UIViewRepresentable {
    func makeUIView(context: Context) -> UIView {
        let container = UIView(frame: CGRect(x: 0, y: 0, width: 1, height: 1))
        container.accessibilityElements = []
        container.accessibilityElementsHidden = true
        TouchLevels.shared.volumeHost = container
        return container
    }

    func updateUIView(_ view: UIView, context: Context) {}
}
#endif
