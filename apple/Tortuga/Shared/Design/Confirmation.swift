import SwiftUI

/// A question the store words before a change it can't undo (removing an addon, signing out, ending a room), with the
/// identifiers of its answers: confirm and cancel, and where the question offers one, an `alternative` before confirm
/// that is never destructive (Keep synced's Keep downloads beside Delete downloads). An empty `message` shows the title
/// alone.
struct Confirmation: Identifiable {
    let title: String
    let message: String
    let confirmLabel: String
    let cancelLabel: String
    var destructive = true
    let confirmId: String
    let cancelId: String
    var alternative: (label: String, id: String)?

    var id: String { "\(confirmId)\u{0}\(title)" }
}

extension View {
    /// Asks `confirmation` while it is set, in the system alert: its `alternative` (`onAlternative`) first where it has
    /// one, then confirm (`onConfirm`) and Cancel. Dismissing it (Cancel, the remote's Menu, Escape) is `onCancel`. The
    /// Mac's alert draws a destructive button's red label on a red tint, which doesn't read in the dark appearance, and
    /// makes it the default button: there the confirm stays plain and a destructive question's default is Cancel, so
    /// Return keeps what it would remove.
    func confirmation(
        _ confirmation: Confirmation?,
        onConfirm: @escaping () -> Void,
        onAlternative: @escaping () -> Void = {},
        onCancel: @escaping () -> Void
    ) -> some View {
        alert(
            confirmation?.title ?? "",
            isPresented: Binding(get: { confirmation != nil }, set: { if !$0 { onCancel() } }),
            presenting: confirmation
        ) { confirmation in
            if let alternative = confirmation.alternative {
                Button(alternative.label, action: onAlternative)
                    .accessibilityIdentifier(alternative.id)
            }
            #if os(macOS)
            let role: ButtonRole? = nil
            #else
            let role: ButtonRole? = confirmation.destructive ? .destructive : nil
            #endif
            Button(confirmation.confirmLabel, role: role, action: onConfirm)
                .accessibilityIdentifier(confirmation.confirmId)
            Button(confirmation.cancelLabel, role: .cancel, action: onCancel)
                #if os(macOS)
                .keyboardShortcut(confirmation.destructive ? .defaultAction : nil)
                #endif
                .accessibilityIdentifier(confirmation.cancelId)
        } message: { confirmation in
            if !confirmation.message.isEmpty { Text(confirmation.message) }
        }
    }
}
