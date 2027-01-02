import Accessibility
import SwiftUI

/// Speaks `text` with VoiceOver without moving its focus: a message that shows where the user isn't (a toast, the
/// player's message, a wrong PIN, sync trouble). Debug builds also keep it for the UI tests (`AnnouncementLog`).
@MainActor
func announce(_ text: String) {
    AccessibilityNotification.Announcement(text).post()
    #if DEBUG
    AnnouncementLog.shared.texts.append(text)
    #endif
}

extension View {
    /// Announces `text` (`announce`) as the view shows it and each time it changes to another; nil says nothing.
    func announcing(_ text: String?) -> some View {
        onChange(of: text, initial: true) { _, text in
            if let text { announce(text) }
        }
    }

    /// Debug builds: the UI tests' probe of what was announced (`AnnouncementProbe`) over this view. The window's root
    /// has it, and so does each presentation that covers it (a cover takes the screens under it out of XCUITest's
    /// reach), and the probe of the playbacks' engines and surfaces alive (`PlaybackObjectsProbe`); on the Mac also the
    /// probes of the players' video teardown (`VideoTeardownProbe`) and of the keyboard's focus (`KeyboardFocusProbe`).
    /// Release builds: the view as it is.
    func announcementProbe() -> some View {
        #if DEBUG && os(macOS)
        overlay {
            AnnouncementProbe()
            PlaybackObjectsProbe()
            VideoTeardownProbe()
            KeyboardFocusProbe()
        }
        #elseif DEBUG
        overlay {
            AnnouncementProbe()
            PlaybackObjectsProbe()
        }
        #else
        self
        #endif
    }
}
