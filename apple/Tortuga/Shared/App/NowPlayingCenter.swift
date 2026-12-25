import Foundation
import MediaPlayer
import Observation
import OSLog
import TortugaKit

#if os(macOS)
import AppKit
#else
import UIKit
#endif

private let log = Logger(subsystem: "com.edde746.tortuga", category: "player")

/// The OS media controls for one playback (Now Playing is native, what it shows is shared): the shared
/// `MediaControls` publishes `NowPlaying` here, which goes to `MPNowPlayingInfoCenter` (Control Center, the lock screen,
/// the Apple TV's Now Playing, the Mac's Now Playing menu), and `MPRemoteCommandCenter`'s commands (headphones, the Siri
/// Remote from Control Center, keyboard media keys, the lock screen's scrubber) go back to it as `MediaCommand`s, which
/// the shared side turns into the store's commands. Picture in picture follows the same values (`onChange`).
///
/// The system extrapolates the position from the elapsed time and the rate, so `show` only comes on real changes. A live
/// playback (`NowPlaying.live`) shows as a live stream, without a seek bar or the skip buttons (`canSeek` is off then).
///
/// On tvOS the Siri Remote's Play/Pause reaches the app either way: as the command center's play, pause or toggle, or
/// as the press the player's screen takes (`remotePlayPause`), and one press can arrive both ways at once: a second one
/// within 0.2 s of one that changed something is the same press. Play only plays and Pause only pauses, as another remote
/// or a home automation sends them, but while the viewer picks a place on the timeline (`scrubbing`): there each is the
/// remote's press, which plays from that place (a pause while an interruption holds the playback is the viewer asking
/// Siri to pause: it stays one).
@MainActor
@Observable
final class NowPlayingCenter: @preconcurrency MediaControlsHost {
    /// What the controls show; nil before the first `show` and after `hide`.
    private(set) var current: NowPlaying?
    /// Where the OS's commands go while the controls are up.
    @ObservationIgnored private(set) var commands: (any MediaCommandHandler)?
    /// Called after every change of `current`.
    @ObservationIgnored var onChange: (() -> Void)?
    /// Called at each pause of the viewer's (`userPaused`).
    @ObservationIgnored var onUserPaused: () -> Void = {}

    /// What `MPNowPlayingInfoCenter` holds, read back after each write in debug builds: the UI tests' view of Now
    /// Playing, which XCUITest can't read from the system. Empty in release builds.
    private(set) var published = ""

    @ObservationIgnored private let seekSeconds: Double
    @ObservationIgnored private var targets: [(MPRemoteCommand, Any)] = []
    @ObservationIgnored private var artwork: (url: String, image: MPMediaItemArtwork?)?
    @ObservationIgnored private var artworkTask: Task<Void, Never>?
    #if os(tvOS)
    /// When the last play, pause or toggle that changed something was taken (`deliver`), on the system's uptime clock.
    @ObservationIgnored private var lastPlayPause: TimeInterval = -.infinity
    /// Whether the viewer is picking a place on the timeline, which the playback's store knows.
    @ObservationIgnored var scrubbing: () -> Bool = { false }
    /// Whether an interruption (Siri, an alarm) holds the playback paused.
    @ObservationIgnored var interrupted: () -> Bool = { false }
    #endif

    #if os(iOS)
    /// The time asked of iOS while the playback waits for data (`keepRunning`).
    @ObservationIgnored private var waiting = UIBackgroundTaskIdentifier.invalid
    #endif

    /// - Parameter seekSeconds: the skip buttons' step, the player's own seek step.
    init(seekSeconds: Double) {
        self.seekSeconds = seekSeconds
    }

    func show(nowPlaying: NowPlaying, commands: any MediaCommandHandler) {
        if self.commands == nil { register() }
        self.commands = commands
        current = nowPlaying
        let center = MPRemoteCommandCenter.shared()
        center.playCommand.isEnabled = nowPlaying.canPlayPause
        center.pauseCommand.isEnabled = nowPlaying.canPlayPause
        center.togglePlayPauseCommand.isEnabled = nowPlaying.canPlayPause
        center.changePlaybackPositionCommand.isEnabled = nowPlaying.canSeek
        center.skipForwardCommand.isEnabled = nowPlaying.canSeek
        center.skipBackwardCommand.isEnabled = nowPlaying.canSeek
        center.nextTrackCommand.isEnabled = nowPlaying.canSkipNext
        center.previousTrackCommand.isEnabled = nowPlaying.canSkipPrevious
        loadArtwork(nowPlaying.artworkUrl)
        publish()
        #if os(iOS)
        keepRunning(nowPlaying.status == .buffering)
        #endif
        onChange?()
    }

    func hide() {
        for (command, target) in targets { command.removeTarget(target) }
        targets = []
        commands = nil
        current = nil
        artworkTask?.cancel()
        artworkTask = nil
        artwork = nil
        let center = MPNowPlayingInfoCenter.default()
        center.nowPlayingInfo = nil
        center.playbackState = .stopped
        #if DEBUG
        published = ""
        #endif
        #if os(iOS)
        keepRunning(false)
        #endif
        onChange?()
    }

    #if os(iOS)
    /// In the background only sound keeps the app running, and there is none while the next episode's stream resolves and
    /// opens: until then, the time iOS gives a background task.
    private func keepRunning(_ needed: Bool) {
        let application = UIApplication.shared
        if needed, waiting == .invalid {
            waiting = application.beginBackgroundTask(withName: "Opening a video") { [weak self] in self?.keepRunning(false) }
        } else if !needed, waiting != .invalid {
            application.endBackgroundTask(waiting)
            waiting = .invalid
        }
    }
    #endif

    func userPaused() { onUserPaused() }

    #if os(tvOS)
    /// The Siri Remote's Play/Pause the player's screen took: a toggle, at most once per press.
    func remotePlayPause() {
        deliver(MediaCommandTogglePause.shared)
    }
    #endif

    // MARK: Commands

    private func register() {
        let center = MPRemoteCommandCenter.shared()
        add(center.playCommand) { _ in MediaCommandPlay.shared }
        add(center.pauseCommand) { _ in MediaCommandPause.shared }
        add(center.togglePlayPauseCommand) { _ in MediaCommandTogglePause.shared }
        add(center.stopCommand) { _ in MediaCommandStop.shared }
        add(center.nextTrackCommand) { _ in MediaCommandNext.shared }
        add(center.previousTrackCommand) { _ in MediaCommandPrevious.shared }
        center.skipForwardCommand.preferredIntervals = [NSNumber(value: seekSeconds)]
        center.skipBackwardCommand.preferredIntervals = [NSNumber(value: seekSeconds)]
        add(center.skipForwardCommand) { event in
            MediaCommandSeekBy(seconds: (event as? MPSkipIntervalCommandEvent)?.interval ?? 0)
        }
        add(center.skipBackwardCommand) { event in
            MediaCommandSeekBy(seconds: -((event as? MPSkipIntervalCommandEvent)?.interval ?? 0))
        }
        add(center.changePlaybackPositionCommand) { event in
            (event as? MPChangePlaybackPositionCommandEvent).map { MediaCommandSeekTo(seconds: $0.positionTime) }
        }
    }

    /// Routes `command` to the playback's handler as what `translate` makes of its event. MediaPlayer doesn't promise
    /// the thread it calls targets on: the event is read there, the handler runs on the main actor.
    private func add(_ command: MPRemoteCommand, _ translate: @escaping @Sendable (MPRemoteCommandEvent) -> (any MediaCommand)?) {
        command.isEnabled = true
        let target = command.addTarget { @Sendable [weak self] event in
            guard let mediaCommand = translate(event) else { return .commandFailed }
            let box = UncheckedBox(mediaCommand)
            Task { @MainActor [weak self] in self?.deliver(box.value) }
            return .success
        }
        targets.append((command, target))
    }

    /// Hands `command` to the playback; on tvOS a play, pause or toggle within 0.2 s of one that changed something is
    /// dropped. A play while it plays (the system may send one for a press while the video buffers, its rate 0) or a pause
    /// while paused changes nothing, so the press it may have come with still counts. During a scrub each is a toggle.
    private func deliver(_ command: any MediaCommand) {
        #if os(tvOS)
        var command = command
        if command is MediaCommandPlay || command is MediaCommandPause || command is MediaCommandTogglePause {
            let now = ProcessInfo.processInfo.systemUptime
            guard now - lastPlayPause >= 0.2 else { return }
            if scrubbing(), !(command is MediaCommandPause && interrupted()) { command = MediaCommandTogglePause.shared }
            let playing = current?.status == .playing || current?.status == .buffering
            let changesNothing = playing ? command is MediaCommandPlay : command is MediaCommandPause
            if !changesNothing { lastPlayPause = now }
        }
        #endif
        commands?.perform(command: command)
    }

    // MARK: Info

    private func publish() {
        guard let nowPlaying = current else { return }
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: nowPlaying.title,
            MPNowPlayingInfoPropertyMediaType: MPNowPlayingInfoMediaType.video.rawValue,
            MPNowPlayingInfoPropertyIsLiveStream: nowPlaying.live,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: nowPlaying.positionSeconds,
            // The rate the system advances the position at: none while paused, buffering or stopped.
            MPNowPlayingInfoPropertyPlaybackRate: nowPlaying.status == .playing ? nowPlaying.rate : 0,
            MPNowPlayingInfoPropertyDefaultPlaybackRate: 1.0,
        ]
        if let subtitle = nowPlaying.subtitle { info[MPMediaItemPropertyArtist] = subtitle }
        if nowPlaying.durationSeconds > 0 { info[MPMediaItemPropertyPlaybackDuration] = nowPlaying.durationSeconds }
        if let artwork = artwork?.image { info[MPMediaItemPropertyArtwork] = artwork }
        let center = MPNowPlayingInfoCenter.default()
        center.nowPlayingInfo = info
        center.playbackState = switch nowPlaying.status {
        case .playing, .buffering: .playing
        case .paused: .paused
        case .stopped: .stopped
        }
        #if DEBUG
        published = Self.describe(center)
        #endif
    }

    /// The most the artwork's download may hold: the URL is an addon's, and its answer may be anything (a video, an
    /// endless body), which would otherwise be read whole into memory.
    private nonisolated static let maxArtworkBytes = 8 * 1024 * 1024

    /// Loads the artwork once per URL and publishes again when it arrives.
    private func loadArtwork(_ url: String?) {
        guard artwork?.url != url else { return }
        artworkTask?.cancel()
        artworkTask = nil
        guard let url, let location = URL(string: url) else {
            artwork = nil
            return
        }
        artwork = (url, nil)
        artworkTask = Task { [weak self] in
            do {
                guard let data = try await Self.download(location), let image = Self.artwork(from: data) else { return }
                guard let self, !Task.isCancelled, artwork?.url == url else { return }
                artwork = (url, image)
                publish()
            } catch {
                log.debug("now playing artwork: \(error.localizedDescription, privacy: .public)")
            }
        }
    }

    /// The body at `location`, read as it arrives; nil for an answer other than 2xx, or one that says or turns out to
    /// be over `maxArtworkBytes`, whose download stops there.
    private nonisolated static func download(_ location: URL) async throws -> Data? {
        let (bytes, response) = try await URLSession.shared.bytes(from: location)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(status), response.expectedContentLength <= maxArtworkBytes else {
            bytes.task.cancel()
            log.debug("now playing artwork: HTTP \(status, privacy: .public), \(response.expectedContentLength, privacy: .public) bytes, not loaded")
            return nil
        }
        var data = Data()
        if response.expectedContentLength > 0 { data.reserveCapacity(Int(response.expectedContentLength)) }
        for try await byte in bytes {
            guard data.count < maxArtworkBytes else {
                bytes.task.cancel()
                log.debug("now playing artwork: over \(maxArtworkBytes, privacy: .public) bytes, not loaded")
                return nil
            }
            data.append(byte)
        }
        return data
    }

    private nonisolated static func artwork(from data: Data) -> MPMediaItemArtwork? {
        #if os(macOS)
        guard let image = NSImage(data: data) else { return nil }
        #else
        guard let image = UIImage(data: data) else { return nil }
        #endif
        let box = UncheckedBox(image)
        return MPMediaItemArtwork(boundsSize: image.size) { _ in box.value }
    }
}
