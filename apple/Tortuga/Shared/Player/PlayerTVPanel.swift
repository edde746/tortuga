import SwiftUI
import TortugaKit

#if os(tvOS)
/// The Apple TV's panels, where the system player (AVKit) puts their equivalents. A menu (Subtitles, Audio, Playback
/// speed, Options) opens as AVKit's transport-bar menus do: a glass card above its button, its trailing edge on the
/// button's (`PlayerOverlay` places it), the menu's name at its top, then its rows (a check on the current one), and in
/// the track menus More subtitles and the delay after a divider. A track or speed takes effect and closes the menu, as
/// a pick from a menu does; a held Select on a subtitle row shows that track as the second subtitle, or removes it, and
/// the menu stays open, the second's row carrying the "2" badge (`PlayerMenuContent.Entry.hold`). More subtitles opens
/// its languages in place, a language its subtitles (a pick adds the subtitle, selects it and closes the menu; Menu goes
/// back a page); a delay opens in place, and Menu goes back to the tracks. The Options menu lists the playback info and
/// the player's options: an option with a page opens its choices in place (a pick closes the menu, Menu goes back to
/// the options), a switch flips where it is; watch together's row opens the room panel in place (`PlayerTVWatchPanel`;
/// Menu closes the menu from there). The playback info opens as AVKit's info panel: its Info tab over a glass card
/// across the bottom, the playback info's sections in three columns in it, the transport bar out of the way
/// (`TVControls` hides); Up from the tab or Menu closes it. Menu closes a menu (the store's Back). Focus
/// stays inside while either is open (`TVControls` steps aside), and goes back to what opened it as it closes, as AVKit's
/// does: the menu's button, the options button for the playback info opened from the options, the timeline for the
/// playback info opened from it (`PlayerFocus.panelOpener`).
struct PlayerTVPanel: View {
    let tab: PlayerPanelTab
    let state: PlayerUiState
    let store: PlayerStore
    let focus: FocusState<PlayerFocus?>.Binding

    /// AVKit's menus are 450 pt across; the options' rows hold a symbol, a label and a value, so a little wider.
    private static let menuWidth: CGFloat = 520
    /// The room panel's: its QR code with the room's lines beside it, whose words 520 pt broke, and the offset's steps.
    private static let roomWidth: CGFloat = 840
    /// The card's rows' height, as they last measured (`PanelRows`).
    @State private var rowsHeight: CGFloat?

    var body: some View {
        if tab == .info {
            let shape = RoundedRectangle(cornerRadius: 40, style: .continuous)
            VStack(alignment: .leading, spacing: 28) {
                Button(T.shared.player.info.tab) {}
                    .buttonStyle(PanelTabStyle(selected: true))
                    .focused(focus, equals: .infoPanelTab)
                    .onMoveCommand { if $0 == .up { store.dispatch(command: PlayerCommandToggleInfo.shared) } }
                    .accessibilityAddTraits(.isSelected)
                    .accessibilityIdentifier("player.panel.info")
                PlayerInfoColumns(sections: state.info, columns: 3)
                    .padding(.horizontal, PlayerMetrics.infoPanelPadding)
                    .padding(.vertical, 32)
                    .frame(width: PlayerMetrics.infoPanelWidth)
                    // Its small text reads over a darker glass, whatever the video under it shows.
                    .background(Color.black.opacity(0.45), in: shape)
                    .playerGlass(in: shape)
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("player.info.panel")
            }
        } else {
            // The first row's focus lift keeps clear of the title.
            VStack(alignment: .leading, spacing: 16) {
                Text(state.menu.map { state.menuTitle(menu: $0) } ?? "")
                    .font(.callout.weight(.semibold))
                    .foregroundStyle(Palette.onVideoSecondary)
                    .lineLimit(1)
                    .padding(.horizontal, 32)
                content
            }
            .padding(.vertical, 24)
            .frame(width: state.menu == .watchTogether ? Self.roomWidth : Self.menuWidth)
            .playerGlass(in: RoundedRectangle(cornerRadius: 40, style: .continuous))
            .focusSection()
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("player.menu")
        }
    }

    @ViewBuilder
    private var content: some View {
        switch state.menu {
        case .subtitleDelay:
            DelayControl(delay: state.subtitleDelay, store: store, focus: focus)
        case .audioDelay:
            DelayControl(delay: state.audioDelay, store: store, focus: focus)
        case .options:
            PanelRows(height: $rowsHeight) {
                PanelRow(label: T.shared.player.info.title, detail: nil, symbol: "info.circle", selected: false) {
                    // The info shows before the options go, so the panel never closes on the way; focus stays on
                    // the panel, on its Info tab.
                    if !state.infoVisible { store.dispatch(command: PlayerCommandToggleInfo.shared) }
                    store.dispatch(command: PlayerCommandCloseMenu.shared)
                    focus.wrappedValue = .infoPanelTab
                }
                .focused(focus, equals: .optionInfo)
                .accessibilityIdentifier("player.more.info")
                Divider().padding(.vertical, 8)
                ForEach(Array(state.options.enumerated()), id: \.offset) { _, option in
                    PanelRow(
                        label: option.label,
                        detail: nil,
                        value: option.value,
                        symbol: option.id.systemImage,
                        chevron: option.page != nil,
                        selected: false
                    ) {
                        if let page = option.page {
                            store.dispatch(command: PlayerCommandOpenMenu(menu: page))
                        } else if let toggle = option.toggle {
                            store.dispatch(command: toggle)
                        }
                    }
                    .focused(focus, equals: .option(option.id))
                    .accessibilityIdentifier(option.id.identifier)
                }
            }
        case .watchTogether:
            if let watch = state.watch {
                PlayerTVWatchPanel(watch: watch, store: store, focus: focus, rowsHeight: $rowsHeight)
            }
        case .some(let menu):
            let content = PlayerMenuContent(menu, state: state, store: store)
            PanelRows(height: $rowsHeight) {
                ForEach(Array(content.entries.enumerated()), id: \.offset) { index, entry in
                    PanelRow(
                        label: entry.label,
                        detail: entry.detail,
                        value: entry.value,
                        selected: entry.selected,
                        second: entry.second,
                        hold: entry.hold,
                        action: entry.perform
                    )
                    .focused(focus, equals: .menuItem(index))
                    .accessibilityIdentifier("player.menu.item.\(index)")
                }
                if content.more != nil || content.delay != nil {
                    Divider().padding(.vertical, 8)
                }
                if let more = content.more {
                    PanelRow(label: T.shared.player.menu.moreSubtitles, detail: nil, value: more, symbol: "plus.bubble", selected: false) {
                        store.dispatch(command: PlayerCommandOpenMenu(menu: .moreSubtitles))
                    }
                    .focused(focus, equals: .moreSubtitles)
                    .accessibilityIdentifier("player.menu.more")
                }
                if let delay = content.delay {
                    PanelRow(label: delay.title, detail: nil, value: delay.label, symbol: "timer", selected: false) {
                        store.dispatch(command: PlayerCommandOpenMenu(menu: delay.menu))
                    }
                    .focused(focus, equals: .delayEntry)
                    .accessibilityIdentifier("player.menu.delay")
                }
            }
            // Each page's rows are its own: a page opens scrolled to its top, and focus set on its row lands on a new
            // row (a row kept from the page before, relabelled, looked focused while no element reported focus).
            .id(menu)
        case nil:
            // The playback info: the info panel (`body`).
            EmptyView()
        }
    }
}

/// A card's rows, in from its edges as AVKit's menus have them: the card as tall as its rows, scrolling only past
/// `maxHeight`. A scroll view takes all the height it is offered: an audio menu of three tracks stood 600 pt tall, mostly
/// empty. `height` is the card's, so a page opening in it starts from the last one's. Rows scrolled past the top or the
/// bottom fade out there (`PanelEdges`); at either end of the list nothing fades.
struct PanelRows<Rows: View>: View {
    @Binding var height: CGFloat?
    @ViewBuilder let rows: () -> Rows

    @State private var edges = PanelEdges()

    /// The most a card's rows take before they scroll.
    private let maxHeight: CGFloat = 600

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 4) { rows() }
                .padding(.horizontal, 12)
                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height = $0 }
                .onGeometryChange(for: PanelEdges.self) { PanelEdges($0) } action: { edges = $0 }
        }
        .frame(height: min(height ?? maxHeight, maxHeight))
        .mask { edges.mask }
    }
}

/// How far the rows of a card's list fade out at its top and its bottom: three times as far as rows lie scrolled past
/// that edge, up to `above` and `below`, so the fade is there before a row's text, 12 pt in, comes to the edge.
private struct PanelEdges: Equatable {
    var top: CGFloat = 0
    var bottom: CGFloat = 0

    private static let above: CGFloat = 36
    /// Longer than `above`: the last row in view fades plainly, the sign that more follow.
    private static let below: CGFloat = 72

    init() {}

    /// Of the list laid out as `rows` in its scroll view.
    init(_ rows: GeometryProxy) {
        guard let shown = rows.bounds(of: .scrollView) else { return }
        top = min(max(3 * shown.minY, 0), Self.above)
        bottom = min(max(3 * (rows.size.height - shown.maxY), 0), Self.below)
    }

    /// The outer 12 pt of a whole fade show nothing, so no line cut by the edge shows there.
    var mask: some View {
        VStack(spacing: 0) {
            fade(top, from: .top, to: .bottom)
            Color.black
            fade(bottom, from: .bottom, to: .top)
        }
    }

    private func fade(_ length: CGFloat, from edge: UnitPoint, to inside: UnitPoint) -> some View {
        let clear = min(12 / max(length, 1), 1 / 3)
        return LinearGradient(stops: [.init(color: .clear, location: clear), .init(color: .black, location: 1)], startPoint: edge, endPoint: inside)
            .frame(height: length)
    }
}

/// The info panel's tab, as AVKit's: a pill of the player's glass tint with the tab's name, white under focus,
/// shrinking a little while clicked (`tvPressed`).
struct PanelTabStyle: ButtonStyle {
    let selected: Bool

    func makeBody(configuration: Configuration) -> some View {
        Face(configuration: configuration, selected: selected)
    }

    private struct Face: View {
        let configuration: Configuration
        let selected: Bool
        @Environment(\.isFocused) private var focused

        var body: some View {
            configuration.label
                .font(.callout.weight(.medium))
                .foregroundStyle(focused ? Color.black : Palette.onVideo)
                .padding(.horizontal, 34)
                .padding(.vertical, 17)
                .background(Capsule().fill(focused ? Palette.onVideo : Palette.onVideo.opacity(selected ? 0.3 : 0.16)))
                .animation(.easeOut(duration: 0.15), value: focused)
                .tvPressed(configuration.isPressed)
        }
    }
}

/// A row of the panel: a check on the current choice (the "2" badge on the second subtitle's), the label and its detail
/// line; or a row's own `symbol` with a value, and a chevron for a row that opens more. A value too long to sit beside
/// the label goes under it, so neither is cut short; the detail wraps. Under focus it turns white with
/// black text, as the system player's rows do; a click shrinks it a little (`tvPressed`). A row with a `hold` runs it on
/// a held Select (`PanelRowStyle`), the click that ends the press doing nothing, and offers it to VoiceOver by its name.
struct PanelRow: View {
    let label: String
    let detail: String?
    var value: String?
    /// The row's own symbol, shown always (the delay's timer, an option's); without one, a check on the selected row.
    var symbol: String?
    var chevron = true
    let selected: Bool
    /// The subtitle track showing as the second subtitle: its badge where the check goes, named for VoiceOver.
    var second = false
    var hold: PlayerMenuContent.Hold?
    let action: () -> Void
    @State private var press = HeldPress()

    var body: some View {
        Button {
            if press.held { press.held = false } else { action() }
        } label: {
            HStack(spacing: 16) {
                Image(systemName: second ? PlayerMenuContent.secondBadgeSymbol : symbol ?? "checkmark")
                    .font(.body.weight(.semibold))
                    .opacity(selected || second || symbol != nil ? 1 : 0)
                    .frame(width: 36)
                // The value beside the label where both fit whole, the detail taking the width left of it; else the value
                // under the label.
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 48) {
                        VStack(alignment: .leading, spacing: 2) {
                            labelText.fixedSize()
                            // Its own width doesn't count for the fit: it wraps.
                            detailText.frame(idealWidth: 0, maxWidth: .infinity, alignment: .leading)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        if let value { valueText(value).fixedSize() }
                    }
                    VStack(alignment: .leading, spacing: 2) {
                        labelText
                        if let value { valueText(value) }
                        detailText
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                if value != nil, chevron {
                    Image(systemName: "chevron.forward").font(.body.weight(.semibold)).opacity(0.7)
                }
            }
            .padding(.horizontal, 20)
            .padding(.vertical, 12)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .buttonStyle(PanelRowStyle(hold: hold.map { (press: press, action: $0.perform) }))
        .accessibilityLabel(label)
        .accessibilityValue(accessibilityValue)
        .accessibilityAddTraits(selected ? .isSelected : [])
        .accessibilityActions {
            if let hold, let name = hold.name { Button(name, action: hold.perform) }
        }
    }

    private var labelText: some View { Text(label).font(.body).lineLimit(1) }

    @ViewBuilder private var detailText: some View {
        if let detail {
            Text(detail).font(.caption).opacity(0.7).lineLimit(3).fixedSize(horizontal: false, vertical: true)
        }
    }

    private func valueText(_ value: String) -> some View {
        Text(value).font(.body.monospacedDigit()).opacity(0.7).lineLimit(1)
    }

    /// The value, the badge's name and the detail. Both value and detail: the Make host row's value is the action, its
    /// detail the participant's status. A detail after either is isolated: it can start with a track's or a device's
    /// name.
    private var accessibilityValue: String {
        let lead = [value, second ? T.shared.player.track.second : nil].compactMap { $0 }
        let tail = detail.map { lead.isEmpty ? $0 : IsolateKt.isolate(text: $0) }
        return (lead + [tail].compactMap { $0 }).joined(separator: T.shared.detail.listSeparator)
    }
}

/// One press of a row's Select (`PanelRow`): whether it ran the row's hold, so the click that ends it does nothing.
@MainActor
final class HeldPress {
    var held = false
}

/// A panel row's look, and its `hold`: Select down for half a second, as long as the system's long press takes, runs
/// the action and marks the press held.
struct PanelRowStyle: ButtonStyle {
    var hold: (press: HeldPress, action: () -> Void)?

    func makeBody(configuration: Configuration) -> some View {
        Face(configuration: configuration, hold: hold)
    }

    private struct Face: View {
        let configuration: Configuration
        let hold: (press: HeldPress, action: () -> Void)?
        @Environment(\.isFocused) private var focused

        var body: some View {
            configuration.label
                .foregroundStyle(focused ? Color.black : Palette.onVideo)
                .environment(\.onFocusedSurface, focused)
                .background(Capsule().fill(focused ? Palette.onVideo : .clear))
                .animation(.easeOut(duration: 0.15), value: focused)
                .tvPressed(configuration.isPressed)
                .task(id: configuration.isPressed) {
                    guard configuration.isPressed, let hold else { return }
                    hold.press.held = false
                    // Let go before: a click.
                    do { try await Task.sleep(for: .milliseconds(500)) } catch { return }
                    hold.press.held = true
                    hold.action()
                }
        }
    }
}

/// A delay: − value + (disabled at the ends of the range; VoiceOver names them by the way they move the delay,
/// "Subtitle delay: earlier") and Reset, disabled at zero, under the card's title, the delay's name. Each line is a focus
/// section across the card: Down from − or + reaches Reset, which lies between them, and Up from Reset comes back. The
/// value stays on one line, smaller where the language needs it, so a step moves none of the buttons.
private struct DelayControl: View {
    let delay: DelayState
    let store: PlayerStore
    let focus: FocusState<PlayerFocus?>.Binding

    var body: some View {
        VStack(spacing: 20) {
            HStack(spacing: 20) {
                PlayerIconButton(systemImage: "minus", label: delay.decreaseLabel, value: delay.label, id: "player.delay.decrease") {
                    store.dispatch(command: delay.decrease)
                }
                .disabled(!delay.canDecrease)
                .focused(focus, equals: .delayDecrease)
                Text(delay.label)
                    .font(.title3.monospacedDigit())
                    .lineLimit(1)
                    .minimumScaleFactor(0.5)
                    .frame(maxWidth: .infinity)
                PlayerIconButton(systemImage: "plus", label: delay.increaseLabel, value: delay.label, id: "player.delay.increase") {
                    store.dispatch(command: delay.increase)
                }
                .disabled(!delay.canIncrease)
            }
            // Room for a focused button's lift.
            .padding(.horizontal, 24)
            .focusSection()
            Button(T.shared.player.menu.reset) { store.dispatch(command: delay.reset) }
                .playerActionStyle()
                .disabled(!delay.canReset)
                .accessibilityIdentifier("player.delay.reset")
                .frame(maxWidth: .infinity)
                .focusSection()
        }
        // A focused button, lifted, as far under the title as a menu's focused first row (`PanelRows`).
        .padding(.top, 4)
        .padding(.bottom, 12)
        .frame(maxWidth: .infinity)
    }
}
#endif
