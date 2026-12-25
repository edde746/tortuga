import SwiftUI
import TortugaKit

#if os(macOS) || os(tvOS)
import Combine
#endif

#if os(macOS)
import Carbon.HIToolbox
#endif

#if os(tvOS)
import GameController
import UIKit.UIGestureRecognizerSubclass

/// A remote button as a key press and release (tvOS reports buttons whole, without repeats).
@MainActor
enum RemotePress {
    /// Whether the store's keymap used the press.
    @discardableResult
    static func send(_ key: InputKey, to store: PlayerStore) -> Bool {
        let handled = store.onInput(event: InputEventKeyDown(key: key, modifiers: KeyModifiers.companion.NONE, repeat: false))
        _ = store.onInput(event: InputEventKeyUp(key: key))
        return handled
    }

    /// Select on the video or the timeline: on the first Siri Remote a click on the surface's left or right edge is that
    /// arrow (`SurfaceClicks`), where the video seeks. VoiceOver's Select is Select wherever the finger is.
    @discardableResult
    static func select(to store: PlayerStore) -> Bool {
        let state = store.state.value
        let key = FirstSiriRemote.shared.clicks.select(scrubbing: state.scrubbing)
        return send(state.canSeek && !UIAccessibility.isVoiceOverRunning ? key : .select, to: store)
    }

    /// Left or Right on the video or the timeline, but for the ones the first Siri Remote makes of a touch alone.
    static func arrow(_ key: InputKey, to store: PlayerStore) {
        if !FirstSiriRemote.shared.clicks.tapped() { send(key, to: store) }
    }
}

/// The first Siri Remote (the one without a ring around its touch surface), as far as its clicks need it: where the finger
/// is, which only GameController reports, goes to `clicks` from the first player on. Every other remote sends its ring's
/// arrows and its centre's Select itself, and none of it changes what UIKit gets.
@MainActor
final class FirstSiriRemote {
    static let shared = FirstSiriRemote()

    let clicks = SurfaceClicks()

    private init() {
        GCController.controllers().forEach(follow)
        _ = NotificationCenter.default.addObserver(forName: .GCControllerDidConnect, object: nil, queue: .main) { [weak self] note in
            nonisolated(unsafe) let controller = note.object as? GCController
            MainActor.assumeIsolated { if let controller { self?.follow(controller) } }
        }
    }

    private func follow(_ controller: GCController) {
        guard controller.productCategory == GCProductCategorySiriRemote1stGen, let remote = controller.microGamepad else { return }
        remote.reportsAbsoluteDpadValues = true
        remote.dpad.valueChangedHandler = { [weak self] _, x, y in
            // Called on the controllers' handler queue, the main queue.
            MainActor.assumeIsolated { self?.clicks.touched(x: x, y: y) }
        }
    }
}

/// No highlight, scale or focus lift: the layer never moves over the video.
struct VideoLayerButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View { configuration.label }
}

/// Swipes on the Siri Remote's touch surface, as the system player takes them. Horizontal: a drag along the timeline
/// once the finger has clearly travelled (`SurfaceSwipe`'s dead zone, so the roll of a finger clicking the surface
/// never scrubs), the preview following the finger from where the bar stands (a swipe across the whole surface crosses
/// the whole video), until Select or Play/Pause commits it or Back drops it, as the store's scrub does; only one that
/// begins while `scrubs`, which then runs to its end: its first step brings the controls up, and `scrubs` is false until
/// the timeline has focus. A click while the finger is down makes the rest of the touch the click's: it scrubs no more.
/// Down: the playback info (the panel's Info tab); only while `opensInfo`. Everything else stays with the focus engine.
struct RemoteSwipe: UIViewRepresentable {
    let store: PlayerStore
    let scrubs: Bool
    let opensInfo: Bool

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> SwipeHost {
        let view = SwipeHost()
        view.isUserInteractionEnabled = false
        view.recognizers = [context.coordinator.scrub, context.coordinator.info, context.coordinator.clicks]
        // From before the first click on.
        _ = FirstSiriRemote.shared
        return view
    }

    func updateUIView(_ view: SwipeHost, context: Context) {
        context.coordinator.store = store
        context.coordinator.scrubs = scrubs
        context.coordinator.opensInfo = opensInfo
    }

    static func dismantleUIView(_ view: SwipeHost, coordinator: Coordinator) {
        view.recognizers = []
    }

    /// Puts the recognizers on its window: the remote's touches go to the focused view's window, not to this view.
    final class SwipeHost: UIView {
        var recognizers: [UIGestureRecognizer] = [] {
            didSet {
                for recognizer in oldValue { recognizer.view?.removeGestureRecognizer(recognizer) }
                attach()
            }
        }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            attach()
        }

        private func attach() {
            guard let window else { return }
            for recognizer in recognizers where recognizer.view !== window {
                window.addGestureRecognizer(recognizer)
            }
        }
    }

    /// Hears the remote's clicks go down (`onClick`) and never recognizes: every press goes on to the focused view.
    final class ClickWatch: UIGestureRecognizer {
        var onClick: ((Set<UIPress>) -> Void)?

        override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent) {
            onClick?(presses)
        }

        override func pressesEnded(_ presses: Set<UIPress>, with event: UIPressesEvent) {
            state = .failed
        }

        override func pressesCancelled(_ presses: Set<UIPress>, with event: UIPressesEvent) {
            state = .failed
        }
    }

    @MainActor
    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        let scrub = UIPanGestureRecognizer()
        let info = UISwipeGestureRecognizer()
        let clicks = ClickWatch()
        var store: PlayerStore?
        /// Whether a swipe that begins now scrubs, and one down opens the info. Asked as one begins, rather than turning
        /// the recognizers off, which cancels a swipe under way.
        var scrubs = false
        var opensInfo = false
        private let swipe = SurfaceSwipe()

        override init() {
            super.init()
            let indirect = [NSNumber(value: UITouch.TouchType.indirect.rawValue)]
            scrub.allowedTouchTypes = indirect
            scrub.cancelsTouchesInView = false
            scrub.delegate = self
            scrub.addTarget(self, action: #selector(pan(_:)))
            info.direction = .down
            info.allowedTouchTypes = indirect
            info.cancelsTouchesInView = false
            info.delegate = self
            info.addTarget(self, action: #selector(swipeDown(_:)))
            // The touch surface's clicks: its centre, on the first remote all of it (Select), and the ring (the arrows).
            clicks.allowedTouchTypes = []
            clicks.allowedPressTypes = [UIPress.PressType.select, .upArrow, .downArrow, .leftArrow, .rightArrow].map { NSNumber(value: $0.rawValue) }
            clicks.cancelsTouchesInView = false
            clicks.delegate = self
            clicks.onClick = { [weak self] presses in
                self?.swipe.click()
                if presses.contains(where: { $0.type == .select }) { FirstSiriRemote.shared.clicks.clicked() }
            }
        }

        @objc private func pan(_ recognizer: UIPanGestureRecognizer) {
            guard let store, let window = recognizer.view else { return }
            switch recognizer.state {
            case .began:
                let timeline = store.timeline.value
                swipe.began(progress: Double(timeline.scrub?.progress ?? timeline.progress))
            case .changed:
                let travel = Double(recognizer.translation(in: window).x / max(window.bounds.width, 1))
                guard let fraction = swipe.moved(travel: travel) else { return }
                FirstSiriRemote.shared.clicks.swiped()
                store.dispatch(command: PlayerCommandScrubTo(fraction: fraction.doubleValue))
            default:
                swipe.ended()
            }
        }

        @objc private func swipeDown(_ recognizer: UISwipeGestureRecognizer) {
            guard let store, recognizer.state == .ended, !store.state.value.infoVisible else { return }
            store.dispatch(command: PlayerCommandToggleInfo.shared)
        }

        func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
            if gestureRecognizer === info { return opensInfo }
            guard let pan = gestureRecognizer as? UIPanGestureRecognizer else { return true }
            guard scrubs else { return false }
            let velocity = pan.velocity(in: pan.view)
            return abs(velocity.x) > abs(velocity.y)
        }

        func gestureRecognizer(
            _ gestureRecognizer: UIGestureRecognizer,
            shouldRecognizeSimultaneouslyWith otherGestureRecognizer: UIGestureRecognizer
        ) -> Bool { true }
    }
}
#endif
