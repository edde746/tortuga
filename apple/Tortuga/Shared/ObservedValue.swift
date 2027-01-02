import Observation

/// A value SwiftUI's views read, changed before they hear of it. `@Observable` tells of a change just before it stores
/// the new value, which suits SwiftUI as long as it draws the views later, as it does as a rule. Now and then it draws
/// them within the telling: they read the old value, heard of no change after it, and kept showing it.
@MainActor
@Observable
final class ObservedValue<Value> {
    var value: Value {
        get {
            _ = changes
            return stored
        }
        set {
            stored = newValue
            changes += 1
        }
    }

    @ObservationIgnored private var stored: Value
    /// What the views hear of.
    private var changes = 0

    init(_ value: Value) {
        stored = value
    }
}
