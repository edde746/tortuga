import SwiftUI
import TortugaKit

#if os(macOS) || os(tvOS)
import Combine
#endif

#if os(macOS)
import Carbon.HIToolbox
#endif

#if os(tvOS)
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
        var onClick: (() -> Void)?

        override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent) {
            onClick?()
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
            // The touch surface's clicks: its centre (Select) and its ring or edges (the arrows).
            clicks.allowedTouchTypes = []
            clicks.allowedPressTypes = [UIPress.PressType.select, .upArrow, .downArrow, .leftArrow, .rightArrow].map { NSNumber(value: $0.rawValue) }
            clicks.cancelsTouchesInView = false
            clicks.delegate = self
            clicks.onClick = { [weak self] in self?.swipe.click() }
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
