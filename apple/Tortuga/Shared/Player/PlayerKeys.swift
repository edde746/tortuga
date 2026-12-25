import SwiftUI
import TortugaKit

#if os(macOS) || os(tvOS)
import Combine
#endif

#if os(macOS)
import Carbon.HIToolbox
#endif

#if !os(tvOS)
/// A key of a hardware keyboard (iOS) or the Mac's, or a Playback menu item's (`PlaybackCommands.press`), to the store's
/// keymap. Whether the player used it.
@MainActor
enum PlayerKeys {
    /// A key going down, or repeating while held. Escape the keymap left alone backs out of the player.
    static func down(_ key: InputKey, modifiers: KeyModifiers, repeat: Bool, to store: PlayerStore) -> Bool {
        if store.onInput(event: InputEventKeyDown(key: key, modifiers: modifiers, repeat: `repeat`)) { return true }
        guard key == .escape, !`repeat` else { return false }
        store.dispatch(command: PlayerCommandBack.shared)
        return true
    }

    static func up(_ key: InputKey, to store: PlayerStore) -> Bool {
        store.onInput(event: InputEventKeyUp(key: key))
    }
}
#endif

#if os(iOS)
extension PlayerUiState {
    /// A hardware keyboard's keys reach the store (`HardwareKeys`), and the Playback menu's items with them
    /// (`playbackCommands(_:)`): no menu, popover or sheet of the player is up.
    var takesKeys: Bool {
        menu == nil && !infoVisible
    }
}

/// A hardware keyboard's keys over the video and on the PIN pad (iOS), as they go down, repeat while held and come up:
/// a UIKit view that takes first responder once it is in a window and takes it back when a native menu, the player's
/// popover or its sheet goes. A native menu opening takes it away (`NativeMenuButton`): with any first responder under
/// it (this view, or SwiftUI's hosting view for SwiftUI's key presses), UIKit brings the software keyboard up with the
/// menu when no hardware keyboard is attached.
struct HardwareKeys: UIViewRepresentable {
    /// Nothing over the view has the keyboard: no menu, popover or sheet of the player.
    let active: Bool
    /// A key going down, or repeating while held (the last argument). Whether it was used.
    let down: @MainActor (InputKey, KeyModifiers, Bool) -> Bool
    /// A key `down` used coming up.
    let up: @MainActor (InputKey) -> Void

    func makeUIView(context: Context) -> KeyView {
        KeyView()
    }

    func updateUIView(_ view: KeyView, context: Context) {
        view.down = down
        view.up = up
        view.active = active
    }

    static func dismantleUIView(_ view: KeyView, coordinator: ()) {
        view.stopRepeating()
    }

    final class KeyView: UIView {
        var down: (@MainActor (InputKey, KeyModifiers, Bool) -> Bool)?
        var up: (@MainActor (InputKey) -> Void)?
        var active = true {
            didSet { if active, !oldValue { claim() } }
        }
        /// The keys whose press was used, by key code: their release goes the same way.
        private var taken: [UIKeyboardHIDUsage: InputKey] = [:]
        /// The last key used while it is held, repeating as the keyboard's own repeat does.
        private var held: (code: UIKeyboardHIDUsage, pressed: PressedKey)?
        private var repeater: Timer?

        override var canBecomeFirstResponder: Bool { true }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            if window != nil { claim() } else { stopRepeating() }
        }

        /// Takes first responder once the presentation that brought the view in, or took it away, has settled: after
        /// the transition under way (the player's cover coming up), whose frames becoming first responder, which reloads
        /// the keyboard's input views, would otherwise take main-thread time from.
        private func claim() {
            DispatchQueue.main.async { [weak self] in
                guard let self, window != nil, active, !isFirstResponder else { return }
                let controllers = sequence(first: self as UIResponder, next: { $0.next }).lazy.compactMap { $0 as? UIViewController }
                if let transition = controllers.compactMap(\.transitionCoordinator).first {
                    transition.animate(alongsideTransition: nil) { [weak self] _ in
                        MainActor.assumeIsolated { self?.claim() }
                    }
                    return
                }
                becomeFirstResponder()
            }
        }

        override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
            var others = Set<UIPress>()
            for press in presses {
                guard let uiKey = press.key, let pressed = PressedKey(uiKey), down?(pressed.key, pressed.modifiers, false) == true else {
                    others.insert(press)
                    continue
                }
                taken[uiKey.keyCode] = pressed.key
                startRepeating(uiKey.keyCode, pressed)
            }
            if !others.isEmpty { super.pressesBegan(others, with: event) }
        }

        override func pressesEnded(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
            let others = release(presses)
            if !others.isEmpty { super.pressesEnded(others, with: event) }
        }

        override func pressesCancelled(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
            let others = release(presses)
            if !others.isEmpty { super.pressesCancelled(others, with: event) }
        }

        /// Sends the release of the keys used; returns the other presses.
        private func release(_ presses: Set<UIPress>) -> Set<UIPress> {
            var others = Set<UIPress>()
            for press in presses {
                guard let code = press.key?.keyCode, let key = taken.removeValue(forKey: code) else {
                    others.insert(press)
                    continue
                }
                if held?.code == code { stopRepeating() }
                up?(key)
            }
            return others
        }

        /// Repeats a held key after half a second, ten times a second, until it comes up (UIKit reports a key's
        /// press and release only); the store drops the repeats of commands that don't repeat.
        private func startRepeating(_ code: UIKeyboardHIDUsage, _ pressed: PressedKey) {
            stopRepeating()
            held = (code, pressed)
            let timer = Timer(timeInterval: 0.1, repeats: true) { [weak self] _ in
                MainActor.assumeIsolated { self?.repeatHeld() }
            }
            timer.fireDate = Date().addingTimeInterval(0.5)
            RunLoop.main.add(timer, forMode: .common)
            repeater = timer
        }

        private func repeatHeld() {
            guard let held else { return }
            _ = down?(held.pressed.key, held.pressed.modifiers, true)
        }

        func stopRepeating() {
            repeater?.invalidate()
            repeater = nil
            held = nil
        }
    }
}
#endif

#if !os(tvOS)
/// A keyboard's key press as the keymaps take it: the shared key, and the modifiers held with it.
///
/// - Arrows and editing keys go by their key, the rest by the character they type without modifiers, so shortcuts
///   follow the keyboard layout, or by their place where that character is of another script
///   (`InputKey(typed:usCharacter:)`).
/// - The number row types its digits by place where the layout has signs or accented letters there (French, Belgian,
///   Czech, Slovak, Kazakh). With Option, Control or Command the character counts, so - and + stay the zoom's and the
///   audio delay's. A letter, bracket or other digit in that row (Dvorak for one hand) is its own key.
/// - [ and ] typed with Option, alone or with Shift (German, French, Spanish, Nordic layouts), are those keys, the
///   modifiers that typed them left out.
struct PressedKey {
    let key: InputKey
    let modifiers: KeyModifiers

    /// The arrow or editing key `editing`, else the key typing `typed` with its modifiers and `plain` (lower case)
    /// without, in the place that types `usCharacter` on a US keyboard. Nil for keys the keymaps don't use.
    private init?(editing: InputKey?, typed: String?, plain: Character?, usCharacter: Character?, modifiers: KeyModifiers) {
        if let editing {
            key = editing
            self.modifiers = modifiers
            return
        }
        if modifiers.alt, !modifiers.command, typed == "[" || typed == "]" {
            key = typed == "[" ? .bracketLeft : .bracketRight
            self.modifiers = KeyModifiers.companion.NONE
            return
        }
        let typedKey = plain.flatMap { InputKey(typed: $0, usCharacter: usCharacter) }
        let typesSign = typedKey.map { [InputKey.minus, .plus, .comma, .period].contains($0) } ?? true
        if typesSign, !modifiers.alt, !modifiers.command,
           let usCharacter, ("0"..."9").contains(usCharacter), let digit = InputKey(typing: usCharacter) {
            key = digit
        } else if let typedKey {
            key = typedKey
        } else {
            return nil
        }
        self.modifiers = modifiers
    }

    #if os(macOS)
    init?(_ press: KeyPress) {
        let modifiers = KeyModifiers(
            shift: press.modifiers.contains(.shift),
            ctrl: press.modifiers.contains(.control),
            alt: press.modifiers.contains(.option),
            meta: press.modifiers.contains(.command)
        )
        // The event being handled tells the key's place and what it types with the modifiers.
        let event = NSApp.currentEvent.flatMap { $0.type == .keyDown || $0.type == .keyUp ? $0 : nil }
        self.init(
            editing: InputKey(press.key),
            typed: event?.characters,
            plain: press.characters.lowercased().first ?? press.key.character.lowercased().first,
            usCharacter: event.flatMap { InputKey.usCharacters[Int($0.keyCode)] },
            modifiers: modifiers
        )
    }
    #else
    init?(_ key: UIKey) {
        let modifiers = KeyModifiers(
            shift: key.modifierFlags.contains(.shift),
            ctrl: key.modifierFlags.contains(.control),
            alt: key.modifierFlags.contains(.alternate),
            meta: key.modifierFlags.contains(.command)
        )
        self.init(
            editing: InputKey(key.keyCode),
            typed: key.characters,
            plain: key.charactersIgnoringModifiers.lowercased().first,
            usCharacter: InputKey.usCharacters[key.keyCode],
            modifiers: modifiers
        )
    }
    #endif
}

extension InputKey {
    #if os(macOS)
    /// The shared key for an arrow or an editing key; nil for the others. A keyboard's Backspace types U+007F, where
    /// SwiftUI's `.delete` is U+0008, and the numeric keypad's Enter U+0003.
    fileprivate init?(_ key: KeyEquivalent) {
        switch key {
        case .upArrow: self = .up
        case .downArrow: self = .down
        case .leftArrow: self = .left
        case .rightArrow: self = .right
        case .return, KeyEquivalent("\u{3}"): self = .select
        case .escape: self = .escape
        case .space: self = .space
        case .delete, KeyEquivalent("\u{7F}"): self = .backspace
        case .tab: self = .tab
        case .home: self = .home
        case .end: self = .end
        case .pageUp: self = .pageUp
        case .pageDown: self = .pageDown
        default: return nil
        }
    }

    /// What the keys the keymaps use type on a US keyboard, by the Mac's key code for their place.
    fileprivate static let usCharacters: [Int: Character] = [
        kVK_ANSI_A: "a", kVK_ANSI_B: "b", kVK_ANSI_C: "c", kVK_ANSI_D: "d", kVK_ANSI_E: "e", kVK_ANSI_F: "f",
        kVK_ANSI_G: "g", kVK_ANSI_H: "h", kVK_ANSI_I: "i", kVK_ANSI_J: "j", kVK_ANSI_K: "k", kVK_ANSI_L: "l",
        kVK_ANSI_M: "m", kVK_ANSI_N: "n", kVK_ANSI_O: "o", kVK_ANSI_P: "p", kVK_ANSI_Q: "q", kVK_ANSI_R: "r",
        kVK_ANSI_S: "s", kVK_ANSI_T: "t", kVK_ANSI_U: "u", kVK_ANSI_V: "v", kVK_ANSI_W: "w", kVK_ANSI_X: "x",
        kVK_ANSI_Y: "y", kVK_ANSI_Z: "z",
        kVK_ANSI_0: "0", kVK_ANSI_1: "1", kVK_ANSI_2: "2", kVK_ANSI_3: "3", kVK_ANSI_4: "4",
        kVK_ANSI_5: "5", kVK_ANSI_6: "6", kVK_ANSI_7: "7", kVK_ANSI_8: "8", kVK_ANSI_9: "9",
        kVK_ANSI_Minus: "-", kVK_ANSI_Equal: "=", kVK_ANSI_LeftBracket: "[", kVK_ANSI_RightBracket: "]",
        kVK_ANSI_Comma: ",", kVK_ANSI_Period: ".",
    ]
    #else
    /// The shared key for an arrow or an editing key; nil for the others.
    fileprivate init?(_ code: UIKeyboardHIDUsage) {
        switch code {
        case .keyboardUpArrow: self = .up
        case .keyboardDownArrow: self = .down
        case .keyboardLeftArrow: self = .left
        case .keyboardRightArrow: self = .right
        case .keyboardReturnOrEnter, .keypadEnter: self = .select
        case .keyboardEscape: self = .escape
        case .keyboardSpacebar: self = .space
        case .keyboardDeleteOrBackspace: self = .backspace
        case .keyboardTab: self = .tab
        case .keyboardHome: self = .home
        case .keyboardEnd: self = .end
        case .keyboardPageUp: self = .pageUp
        case .keyboardPageDown: self = .pageDown
        default: return nil
        }
    }

    /// What the keys the keymaps use type on a US keyboard, by their place (the HID usage, which numbers the letters A
    /// to Z and the digits 1 to 9 in order).
    fileprivate static let usCharacters: [UIKeyboardHIDUsage: Character] = {
        var characters: [UIKeyboardHIDUsage: Character] = [
            .keyboard0: "0", .keyboardHyphen: "-", .keyboardEqualSign: "=", .keyboardOpenBracket: "[",
            .keyboardCloseBracket: "]", .keyboardComma: ",", .keyboardPeriod: ".",
        ]
        for (offset, letter) in "abcdefghijklmnopqrstuvwxyz".enumerated() {
            if let usage = UIKeyboardHIDUsage(rawValue: UIKeyboardHIDUsage.keyboardA.rawValue + offset) { characters[usage] = letter }
        }
        for (offset, digit) in "123456789".enumerated() {
            if let usage = UIKeyboardHIDUsage(rawValue: UIKeyboardHIDUsage.keyboard1.rawValue + offset) { characters[usage] = digit }
        }
        return characters
    }()
    #endif

    /// The key a press typing `character` (lower case) means: the keymaps' key for that character; where it is a letter
    /// or digit of another script than Latin (a Russian, Greek or Arabic layout's), the key typing `usCharacter` in the
    /// same place on a US keyboard, so the player's keys work whatever the layout. A Latin layout keeps its own
    /// characters: `M` mutes on an AZERTY keyboard, where it sits beside L.
    init?(typed character: Character, usCharacter: Character?) {
        if let key = InputKey(typing: character) {
            self = key
        } else if character.isOfAnotherScript, let usCharacter, let key = InputKey(typing: usCharacter) {
            self = key
        } else {
            return nil
        }
    }

    /// The key that types `character` (lower case): a letter, a digit or one of the keymaps' punctuation keys.
    init?(typing character: Character) {
        switch character {
        case "a"..."z":
            guard let ascii = character.asciiValue else { return nil }
            self = InputKey.companion.letter(index: Int32(ascii - UInt8(ascii: "a")))
        case "0"..."9":
            guard let value = character.wholeNumberValue else { return nil }
            self = InputKey.companion.digit(value: Int32(value))
        case "-", "_": self = .minus
        case "=", "+": self = .plus
        case "[", "{": self = .bracketLeft
        case "]", "}": self = .bracketRight
        case ",", "<": self = .comma
        case ".", ">": self = .period
        default: return nil
        }
    }
}

private extension Character {
    /// A letter or digit of another script than Latin: Cyrillic, Greek, Arabic (its digits too), Hebrew, Thai, Hangul…
    /// Latin's are those up to the IPA extensions (U+036F) and Latin Extended Additional's (Vietnamese).
    var isOfAnotherScript: Bool {
        guard isLetter || isNumber, let scalar = unicodeScalars.first else { return false }
        return scalar.value > 0x036F && !(0x1E00...0x1EFF).contains(scalar.value)
    }
}
#endif
