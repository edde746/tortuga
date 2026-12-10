#if os(tvOS)
import AVFoundation
import AVKit
import CoreMedia
import MpvEngine
import OSLog
import TortugaKit

private let log = Logger(subsystem: "com.edde746.tortuga", category: "display")

/// What `DisplayCriteria` asks of the display: the window's `AVDisplayManager`, or in debug builds the simulated one
/// (`SimulatedMatchContent`), since AVKit lets an app neither make nor subclass a display manager.
protocol DisplayManaging: AnyObject {
    var isDisplayCriteriaMatchingEnabled: Bool { get }
    var isDisplayModeSwitchInProgress: Bool { get }
    var preferredDisplayCriteria: AVDisplayCriteria? { get set }
}

extension AVDisplayManager: DisplayManaging {}

/// tvOS display-mode matching: asks the TV, through `AVDisplayManager`, for a dynamic range (SDR, HDR10,
/// HLG, Dolby Vision) and a refresh rate, both as the shared `OutputPolicy` decided them for the video (the surface
/// passes them in). tvOS honours them only when the user has turned on Match Content (Settings → Video and Audio); a
/// change blanks the HDMI link for a few seconds, so `apply` completes once the display has settled: any switch it
/// started, or one still under way, has ended. One for the app (`VideoSurface`): the TV has one mode, so the criteria
/// stay between files and from a playback to the one that replaces it, and are cleared when the playback ends.
///
/// The tvOS simulator's display manager reports matching off, so there `apply` only clears and completes; the
/// criteria written, the mode switch and the wait for it run on an Apple TV, and in debug builds on the simulated one
/// (`SimulatedMatchContent`).
@MainActor
final class DisplayCriteria {
    /// What was last asked of the display; the same request is not written twice.
    private struct Mode: Equatable {
        var range: DynamicRange
        var refreshRate: Float
        var width: Int
        var height: Int
        var doviProfile: Int?
        var doviLevel: Int?
    }

    private var active: Mode?
    /// The display manager the criteria went to, which `clear` hands the TV's own mode back through.
    private weak var manager: (any DisplayManaging)?
    private var waiter: ModeSwitchWaiter?

    /// The dynamic range and refresh rate the TV was last asked for; nil while no criteria are out.
    var requested: (range: DynamicRange, refreshRate: Double)? {
        active.map { ($0.range, Double($0.refreshRate)) }
    }

    /// Logs the system's own account of the display beside the criteria written, cleared and waited for: each mode
    /// switch's start and end, and Match Content turned on or off, each with the manager's
    /// `isDisplayCriteriaMatchingEnabled` and `isDisplayModeSwitchInProgress` then. On an Apple TV the log then shows
    /// how often the TV switched for a playback, and that its file started after the switch.
    init() {
        for (name, event) in [
            (Notification.Name.AVDisplayManagerModeSwitchStart, "mode switch started"),
            (.AVDisplayManagerModeSwitchEnd, "mode switch ended"),
            (.AVDisplayManagerModeSwitchSettingsChanged, "Match Content settings changed"),
        ] {
            _ = NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { note in
                let manager = note.object as? any DisplayManaging
                let matching = manager.map { String($0.isDisplayCriteriaMatchingEnabled) } ?? "unknown"
                let switching = manager.map { String($0.isDisplayModeSwitchInProgress) } ?? "unknown"
                log.notice(
                    """
                    display \(event, privacy: .public) (matching \(matching, privacy: .public), \
                    switch in progress \(switching, privacy: .public))
                    """
                )
            }
        }
    }

    /// Asks for `range` at `refreshRate` Hz, with `format`'s size and Dolby Vision configuration, and calls
    /// `completion` once the display has settled for it. A request doesn't end the wait of one before it: asking for
    /// the same mode, it waits with it (a switch that mode started may not show as in progress yet); asking for
    /// another, the earlier callers wait for the new switch too. So nobody starts during either switch.
    func apply(
        _ format: MpvDisplayFormat,
        range requested: DynamicRange,
        refreshRate rate: Double,
        manager: any DisplayManaging,
        completion: @escaping @Sendable () -> Void
    ) {
        self.manager = manager
        guard manager.isDisplayCriteriaMatchingEnabled else {
            log.notice("Match Content is off (isDisplayCriteriaMatchingEnabled false): the display mode stays as it is")
            clear(reason: "matching disabled")
            return completion()
        }
        var range = requested
        var description = format.formatDescription(range: MpvDynamicRange(range))
        if description == nil, range == .dolbyVision {
            // Profile 8 and converted profile 7 have an HDR10 base layer; profile 5's base is not viewable, but HDR10
            // is still the closest mode.
            range = .hdr10
            description = format.formatDescription(range: MpvDynamicRange(range))
        }
        guard let description else {
            clear(reason: "format description failed")
            return completion()
        }
        let refreshRate = Float(rate)
        let mode = Mode(
            range: range,
            refreshRate: refreshRate,
            width: format.width,
            height: format.height,
            doviProfile: format.doviProfile,
            doviLevel: format.doviLevel
        )
        if mode == active, manager.preferredDisplayCriteria != nil {
            if let waiter, waiter.join(completion) { return }
            let waiter = ModeSwitchWaiter(manager: manager, completions: [completion])
            self.waiter = waiter
            waiter.start(afterWrite: false)
            return
        }
        manager.preferredDisplayCriteria = AVDisplayCriteria(refreshRate: refreshRate, formatDescription: description)
        active = mode
        #if DEBUG
        DisplaySwitchReading.shared.rate = Int((Double(refreshRate) * 1000).rounded())
        #endif
        let source = DynamicRange.of(format.dynamicRange)
        log.notice(
            """
            preferredDisplayCriteria \(range.name, privacy: .public) (source \(source.name, privacy: .public)) \
            \(refreshRate) Hz \(format.width)x\(format.height) dovi=\(format.doviProfile ?? 0).\(format.doviLevel ?? 0)
            """
        )
        let waiter = ModeSwitchWaiter(manager: manager, completions: (self.waiter?.handOver() ?? []) + [completion])
        self.waiter = waiter
        waiter.start(afterWrite: true)
    }

    /// Gives the TV its own mode back (the playback ended, or matching is off or impossible); whoever waits for the
    /// display is completed at once.
    func clear(reason: String) {
        waiter?.cancel()
        waiter = nil
        guard active != nil || manager?.preferredDisplayCriteria != nil else { return }
        manager?.preferredDisplayCriteria = nil
        active = nil
        log.notice("preferredDisplayCriteria cleared (\(reason, privacy: .public))")
    }
}

/// Completes its callers once a display mode switch that may follow a criteria write has ended, plus a short settle; at
/// once when none is coming. `isDisplayModeSwitchInProgress` lags the start notification (measured 26 ms on tvOS
/// 26), so after a write the waiter listens for the start for a short window before trusting the flag, and a watchdog
/// ends any wait. Callers join it until it completes them, settle included, or until it hands them on to the wait for a
/// newer write; cancelled, it completes them at once. Each caller completes exactly once.
@MainActor
private final class ModeSwitchWaiter {
    private static let startWindow: DispatchTimeInterval = .milliseconds(500)
    private static let watchdog: DispatchTimeInterval = .seconds(8)
    private static let settle: DispatchTimeInterval = .milliseconds(200)

    private weak var manager: (any DisplayManaging)?
    /// Who waits for the display; empty once they are completed or handed on.
    private var completions: [@Sendable () -> Void]
    private var observers: [NSObjectProtocol] = []
    private var timers: [DispatchWorkItem] = []

    init(manager: any DisplayManaging, completions: [@Sendable () -> Void]) {
        self.manager = manager
        self.completions = completions
    }

    func start(afterWrite: Bool) {
        if manager?.isDisplayModeSwitchInProgress == true { return waitForEnd(reason: "already switching") }
        guard afterWrite else { return finish(waited: false, reason: "no switch") }
        observe(.AVDisplayManagerModeSwitchStart) { $0.waitForEnd(reason: "start notification") }
        schedule(after: Self.startWindow) { waiter in
            if waiter.manager?.isDisplayModeSwitchInProgress == true {
                waiter.waitForEnd(reason: "in progress")
            } else {
                waiter.finish(waited: false, reason: "no switch started")
            }
        }
    }

    /// `completion` waits with the callers waiting already; false once they are completed or handed on.
    func join(_ completion: @escaping @Sendable () -> Void) -> Bool {
        guard !completions.isEmpty else { return false }
        completions.append(completion)
        return true
    }

    /// Stops waiting without completing anyone: the callers wait for a newer write's switch instead.
    func handOver() -> [@Sendable () -> Void] {
        stopListening()
        defer { completions = [] }
        return completions
    }

    func cancel() {
        finish(waited: false, reason: "cleared")
    }

    private func waitForEnd(reason: String) {
        guard !completions.isEmpty else { return }
        stopListening()
        log.notice("display mode switch: waiting for its end (\(reason, privacy: .public))")
        observe(.AVDisplayManagerModeSwitchEnd) { $0.finish(waited: true, reason: "end notification") }
        schedule(after: Self.startWindow) { waiter in
            if waiter.manager?.isDisplayModeSwitchInProgress != true { waiter.finish(waited: true, reason: "ended") }
        }
        schedule(after: Self.watchdog) { $0.finish(waited: true, reason: "watchdog") }
    }

    private func finish(waited: Bool, reason: String) {
        guard !completions.isEmpty else { return }
        stopListening()
        log.notice("display mode switch wait done (\(reason, privacy: .public))")
        guard waited else { return complete() }
        schedule(after: Self.settle) { $0.complete() }
    }

    private func complete() {
        let completions = self.completions
        self.completions = []
        for completion in completions { completion() }
    }

    private func observe(_ name: Notification.Name, _ action: @escaping @MainActor (ModeSwitchWaiter) -> Void) {
        let observer = NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self else { return }
                action(self)
            }
        }
        observers.append(observer)
    }

    private func schedule(after delay: DispatchTimeInterval, _ action: @escaping @MainActor (ModeSwitchWaiter) -> Void) {
        let item = DispatchWorkItem { [weak self] in
            MainActor.assumeIsolated {
                guard let self else { return }
                action(self)
            }
        }
        timers.append(item)
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: item)
    }

    private func stopListening() {
        for observer in observers { NotificationCenter.default.removeObserver(observer) }
        observers = []
        timers.forEach { $0.cancel() }
        timers = []
    }
}
#endif
