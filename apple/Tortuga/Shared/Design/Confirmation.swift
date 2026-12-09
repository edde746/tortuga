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
    /// one, then confirm (`onConfirm`) and Cancel. Dismissing it (Cancel, the remote's Menu, Escape) is `onCancel`. Each
    /// showing is answered once: a button's answer is never followed by a cancel. The Mac's alert draws a destructive
    /// button's red label on a red tint, which doesn't read in the dark appearance, and makes it the default button:
    /// there the confirm stays plain and a destructive question's default is Cancel, so Return keeps what it would
    /// remove.
    func confirmation(
        _ confirmation: Confirmation?,
        onConfirm: @escaping () -> Void,
        onAlternative: @escaping () -> Void = {},
        onCancel: @escaping () -> Void
    ) -> some View {
        modifier(ConfirmationAlert(confirmation: confirmation, onConfirm: onConfirm, onAlternative: onAlternative, onCancel: onCancel))
    }
}

private struct ConfirmationAlert: ViewModifier {
    let confirmation: Confirmation?
    let onConfirm: () -> Void
    let onAlternative: () -> Void
    let onCancel: () -> Void

    /// The question showing (its `id`), and whether it has been answered: by a button, or a closing taken as Cancel.
    @State private var showing: String?
    @State private var answered = false

    func body(content: Content) -> some View {
        let id = confirmation?.id
        return content.alert(
            confirmation?.title ?? "",
            isPresented: Binding(get: { confirmation != nil }, set: { shown in
                guard !shown else { return }
                // The alert reports its closing on every answer, before or after it runs the button's action, and may
                // report it twice: once those have run, a closing of this question that no button answered is a cancel.
                Task { @MainActor in
                    if showing == id { answer(onCancel) }
                }
            }),
            presenting: confirmation
        ) { confirmation in
            if let alternative = confirmation.alternative {
                Button(alternative.label) { answer(onAlternative) }
                    .accessibilityIdentifier(alternative.id)
            }
            #if os(macOS)
            let role: ButtonRole? = nil
            #else
            let role: ButtonRole? = confirmation.destructive ? .destructive : nil
            #endif
            Button(confirmation.confirmLabel, role: role) { answer(onConfirm) }
                .accessibilityIdentifier(confirmation.confirmId)
            Button(confirmation.cancelLabel, role: .cancel) { answer(onCancel) }
                #if os(macOS)
                .keyboardShortcut(confirmation.destructive ? .defaultAction : nil)
                #endif
                .accessibilityIdentifier(confirmation.cancelId)
        } message: { confirmation in
            if !confirmation.message.isEmpty { Text(confirmation.message) }
        }
        .onChange(of: id, initial: true) { _, id in
            showing = id
            answered = false
        }
    }

    private func answer(_ action: () -> Void) {
        guard !answered else { return }
        answered = true
        action()
    }
}
