#if os(iOS) || os(tvOS)
import SwiftUI
import TortugaKit
import UIKit

/// Debug builds: puts each destination's accessibility identifier (`nav.board`) on the tab bar's item of the same title
/// (its name, or on iPad's floating bar its short name), whose button reads it, and on Apple TV on the bar's button of
/// the same name, which doesn't take its item's. A `Tab`'s `accessibilityIdentifier` reaches the bar's buttons only some
/// of the time: on iOS 27 a tab view made as the app starts often came up with buttons that had their names but no
/// identifiers, and on tvOS a bar made again (a stack's first top-level destination, a second sign-in in one process)
/// came up with none. Set from a tab's content, any tab's doing for the whole bar, again on each update and layout, as
/// the bar makes its items anew.
struct TabBarIdentifiers: UIViewControllerRepresentable {
    let destinations: [TopLevelDestination]

    func makeUIViewController(context: Context) -> Probe {
        Probe()
    }

    func updateUIViewController(_ probe: Probe, context: Context) {
        probe.ids = Dictionary(destinations.flatMap { [($0.label, $0.accessibilityId), ($0.shortLabel, $0.accessibilityId)] }) { first, _ in first }
        probe.apply()
    }

    final class Probe: UIViewController {
        /// Each destination's identifier by its name and its short name.
        var ids: [String: String] = [:]

        override func loadView() {
            view = UIView()
            view.isUserInteractionEnabled = false
        }

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            apply()
        }

        override func viewDidLayoutSubviews() {
            super.viewDidLayoutSubviews()
            apply()
        }

        func apply() {
            guard let bar = tabBarController?.tabBar else { return }
            for item in bar.items ?? [] {
                guard let title = item.title, let id = ids[title], item.accessibilityIdentifier != id else { continue }
                item.accessibilityIdentifier = id
            }
            #if os(tvOS)
            func walk(_ view: UIView) {
                if view is UIControl, let label = view.accessibilityLabel, let id = ids[label], view.accessibilityIdentifier != id {
                    view.accessibilityIdentifier = id
                }
                view.subviews.forEach(walk)
            }
            walk(bar)
            #endif
        }
    }
}
#endif
