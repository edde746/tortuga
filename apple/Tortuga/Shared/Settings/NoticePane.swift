import SwiftUI
import TortugaKit

/// A third-party component's page over About (`NoticePage`; its title names the component, Back closes it): its licence
/// and a link to its project's page (none on a kids profile) in a group as About's own, then each of its licence files, the file's path as the
/// group's header over its paragraphs (on the page's background; on the Mac in the group's fill, as the Mac's form draws
/// its rows), nothing while they are read. The text can be selected on iOS and macOS. Apple TV has nothing to focus in
/// the text: Down scrolls it by half a screen and Up back, focus staying on the link, or without one on the licence
/// (`RemoteScroll`; the scroll view
/// gets no move command of its own, so the page handles it).
///
/// On iOS the page is a settings form, whose rows are made as they scroll in. On Apple TV and the Mac a form makes every
/// row up front, each an accessibility element, and mpv-build's texts are some 11,000 paragraphs: VoiceOver and UI
/// tests waited on the page. There the texts are a lazy stack drawn as the settings form.
///
/// Accessibility identifiers: `settings.notice.link`, `settings.notice.text` (the first licence file's header), then
/// `settings.notice.text.<file>`.
struct NoticePane: View {
    let page: NoticePage
    let store: SettingsStore

    #if os(tvOS)
    @State private var scroll = RemoteScroll()
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    #endif

    var body: some View {
        #if os(iOS)
        Form {
            Section {
                Text(page.license)
                    .font(.headline)
                if let label = page.linkLabel {
                    SettingsLinkRow(
                        title: label,
                        systemImage: "safari",
                        trailingSymbol: "arrow.up.forward",
                        id: "settings.notice.link"
                    ) {
                        store.openNotice(index: page.index)
                    }
                    .accessibilityAddTraits(.isLink)
                }
            }
            ForEach(Array((page.texts ?? []).enumerated()), id: \.offset) { file, text in
                Section {
                    ForEach(text.paragraphs.indices, id: \.self) { index in
                        Text(text.paragraphs[index])
                            .font(.body)
                            .fixedSize(horizontal: false, vertical: true)
                            .textSelection(.enabled)
                            .listRowBackground(Color.clear)
                            .listRowSeparator(.hidden)
                    }
                } header: {
                    Text(text.path)
                        .accessibilityIdentifier(file == 0 ? "settings.notice.text" : "settings.notice.text.\(file)")
                }
            }
        }
        .settingsForm()
        #else
        ScrollViewReader { proxy in
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    // Not in the lazy stack, which lets go of rows out of sight, and with the heading of the focused link.
                    heading
                        .id("top")
                    LazyVStack(alignment: .leading, spacing: 0) {
                        ForEach(Array((page.texts ?? []).enumerated()), id: \.offset) { file, text in
                            #if os(tvOS)
                            // Each row identified by its place for `scrollTo`: a lazy stack scrolls to its rows by their
                            // `ForEach` identity. The header is a row too, so a page never starts under it.
                            ForEach((-1..<text.paragraphs.count).map { NoticeRow(file: file, index: $0) }, id: \.self) { row in
                                Group {
                                    if row.index < 0 { header(file, text) } else { paragraph(text.paragraphs[row.index]) }
                                }
                                .modifier(scroll.tracking(row))
                            }
                            #else
                            header(file, text)
                            ForEach(text.paragraphs.indices, id: \.self) { index in
                                paragraph(text.paragraphs[index])
                                    .background(Self.groupFill, in: Self.rowShape(first: index == 0, last: index == text.paragraphs.count - 1))
                                    .overlay(alignment: .top) {
                                        if index > 0 { hairline }
                                    }
                            }
                            #endif
                        }
                    }
                }
                .padding(Self.margins)
            }
            #if os(tvOS)
            .scrollClipDisabled()
            #endif
            .readableColumn()
            .background(Palette.background)
            #if os(tvOS)
            .onMoveCommand { direction in
                guard let target = scroll.target(direction, in: page.texts ?? []) else { return }
                withAnimation(reduceMotion ? nil : .default) {
                    if let row = target.row { proxy.scrollTo(row, anchor: target.anchor) } else { proxy.scrollTo("top", anchor: .top) }
                }
            }
            .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { scroll.viewport = $0 }
            #endif
        }
        #endif
    }

    #if !os(iOS)
    /// A licence file's path, over its paragraphs.
    private func header(_ file: Int, _ text: NoticeText) -> some View {
        Text(text.path)
            #if os(tvOS)
            .textCase(.uppercase)
            .foregroundStyle(.tertiary)
            #else
            .font(.headline)
            #endif
            .padding(.horizontal, Self.rowInset)
            .padding(.top, Self.headerTop)
            .padding(.bottom, Self.headerBottom)
            .accessibilityAddTraits(.isHeader)
            .accessibilityIdentifier(file == 0 ? "settings.notice.text" : "settings.notice.text.\(file)")
    }

    private func paragraph(_ text: String) -> some View {
        Text(text)
            .font(.body)
            .fixedSize(horizontal: false, vertical: true)
            #if os(macOS)
            .textSelection(.enabled)
            #endif
            .padding(Self.paragraphPadding)
            .frame(maxWidth: .infinity, minHeight: Self.paragraphHeight, alignment: .leading)
    }
    #endif

    #if os(tvOS)
    /// The licence and the link as the form's rows: two platters, the focused link white.
    private var heading: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(page.license)
                .font(.headline)
                .padding(.horizontal, Self.rowInset)
                .frame(maxWidth: .infinity, minHeight: Self.rowHeight, alignment: .leading)
                .background(Palette.surfaceContainer, in: RoundedRectangle(cornerRadius: Radius.large, style: .continuous))
                .focusable(page.linkLabel == nil)
            if let label = page.linkLabel {
                Button {
                    store.openNotice(index: page.index)
                } label: {
                    HStack(spacing: 12) {
                        Image(systemName: "safari")
                            .frame(width: 48)
                            .foregroundStyle(.secondary)
                            .accessibilityHidden(true)
                        Text(label)
                            .frame(maxWidth: .infinity, alignment: .leading)
                        Image(systemName: "arrow.up.forward")
                            .font(.footnote.weight(.semibold))
                            .foregroundStyle(.tertiary)
                            .accessibilityHidden(true)
                    }
                    .padding(.horizontal, Self.rowInset)
                    .frame(minHeight: Self.rowHeight)
                }
                .buttonStyle(SurfaceButtonStyle(radius: Radius.large))
                .accessibilityIdentifier("settings.notice.link")
                .accessibilityAddTraits(.isLink)
            }
        }
    }

    /// The settings form's measures on Apple TV: the space around its groups, a row's height and its content's inset
    /// from the platter's edges, the space above and under a group's header, and a row of text's padding and least
    /// height.
    private static let margins = EdgeInsets(top: 35, leading: 0, bottom: 35, trailing: 0)
    private static let rowHeight: CGFloat = 66
    private static let rowInset: CGFloat = 20
    private static let headerTop: CGFloat = 27
    private static let headerBottom: CGFloat = 0
    private static let paragraphPadding = EdgeInsets(top: 13, leading: rowInset, bottom: 13, trailing: rowInset)
    private static let paragraphHeight: CGFloat = 70
    #else
    /// The licence and the link as the form's rows: one group, a hairline between them.
    private var heading: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(page.license)
                .font(.headline)
                .padding(.horizontal, Self.rowInset)
                .frame(maxWidth: .infinity, minHeight: Self.rowHeight, alignment: .leading)
            if let label = page.linkLabel {
                hairline
                SettingsLinkRow(
                    title: label,
                    systemImage: "safari",
                    trailingSymbol: "arrow.up.forward",
                    id: "settings.notice.link"
                ) {
                    store.openNotice(index: page.index)
                }
                .accessibilityAddTraits(.isLink)
                .padding(.horizontal, Self.rowInset)
                .frame(minHeight: Self.rowHeight)
            }
        }
        .background(Self.groupFill, in: RoundedRectangle(cornerRadius: Radius.small, style: .continuous))
    }

    /// The line between two rows of a group.
    private var hairline: some View {
        Rectangle()
            .fill(Self.separator)
            .frame(height: 1)
            .padding(.horizontal, Self.rowInset)
    }

    /// A row of a group: the group's rounded corners on its first row's top and its last row's bottom.
    private static func rowShape(first: Bool, last: Bool) -> UnevenRoundedRectangle {
        UnevenRoundedRectangle(
            topLeadingRadius: first ? Radius.small : 0,
            bottomLeadingRadius: last ? Radius.small : 0,
            bottomTrailingRadius: last ? Radius.small : 0,
            topTrailingRadius: first ? Radius.small : 0,
            style: .continuous
        )
    }

    /// The Mac's grouped form on the black page: its group's fill and hairline, the space around its groups, a row's
    /// height and its content's inset from the group's edges, the space above and under a group's header, and a row of
    /// text's padding and least height.
    private static let groupFill = Color.white.opacity(0.03)
    private static let separator = Color.white.opacity(0.05)
    private static let margins = EdgeInsets(top: 20, leading: 20, bottom: 20, trailing: 20)
    private static let rowHeight: CGFloat = 36
    private static let rowInset: CGFloat = 10
    private static let headerTop: CGFloat = 30
    private static let headerBottom: CGFloat = 10
    private static let paragraphPadding = EdgeInsets(top: 11, leading: rowInset, bottom: 10, trailing: rowInset)
    private static let paragraphHeight: CGFloat = 36
    #endif
}

#if os(tvOS)
/// A row of a notice's texts: a paragraph of a file, or the file's header (`index` -1).
struct NoticeRow: Hashable, Comparable {
    let file: Int
    let index: Int

    static func < (a: NoticeRow, b: NoticeRow) -> Bool { (a.file, a.index) < (b.file, b.index) }

    /// The row after this one in `texts`; nil after the last.
    func next(in texts: [NoticeText]) -> NoticeRow? {
        if index + 1 < texts[file].paragraphs.count { return NoticeRow(file: file, index: index + 1) }
        return file + 1 < texts.count ? NoticeRow(file: file + 1, index: -1) : nil
    }
}

/// Where the remote's Down and Up take a page whose text has nothing to focus: half a screen further down or up, to the
/// top of a row, from where each tracked row is on screen (`tracking`). No press passes text that hasn't shown: a row
/// taller than the screen (FFmpeg's list of files is one paragraph of 45 lines) scrolls through by half screens too.
@MainActor
final class RemoteScroll {
    /// Where a press scrolls to: `anchor` of the row on the same point of the view; the page's top without a row.
    struct Target {
        var row: NoticeRow?
        var anchor: UnitPoint = .top
    }

    /// The scrolling view's frame on screen.
    var viewport: CGRect = .zero
    /// Each tracked row's frame on screen, across. Kept for a row the lazy stack has let go of too: Up goes by it.
    private var frames: [NoticeRow: ClosedRange<CGFloat>] = [:]
    /// The tracked rows, in their order. Each frame of a scroll moves every row on screen, and mpv-build's texts have
    /// some 11,000: a row's frame is found by its id, and a row first seen goes in its place, not the whole list sorted.
    private var rows: [NoticeRow] = []
    /// The row whose frame came last, which is where it says (`placeRows`).
    private var lastReported: NoticeRow?

    /// Records where `row` is as it moves.
    func tracking(_ row: NoticeRow) -> some ViewModifier {
        Tracking(row: row, scroll: self)
    }

    /// Where a press towards `direction` scrolls `texts`; nil for Left and Right, at the end, or at the top.
    func target(_ direction: MoveCommandDirection, in texts: [NoticeText]) -> Target? {
        placeRows()
        let half = viewport.height / 2
        switch direction {
        case .down:
            // The first row that starts in the lower half: everything above it has shown.
            if let row = rows.first(where: { (viewport.midY...viewport.maxY).contains(top($0)) }) { return Target(row: row) }
            // Else one row runs from the upper half to the bottom, or past it.
            guard let row = rows.last(where: { top($0) < viewport.midY }) else { return nil }
            let below = frames[row]!.upperBound - viewport.maxY
            if below > 1 { return Target(row: row, anchor: anchor(of: row, at: top(row) - min(half, below))) }
            return row.next(in: texts).map { Target(row: $0) }
        case .up:
            guard let first = rows.first, top(first) < viewport.minY else { return nil }
            guard let row = rows.last(where: { top($0) <= viewport.minY - half }) else { return Target() }
            // A tall row all above the view would come in past text that hasn't shown on the way: the row under it first.
            if top(row) < viewport.minY - viewport.height, frames[row]!.upperBound < viewport.minY - 1 {
                return row.next(in: texts).map { Target(row: $0) }
            }
            return Target(row: row, anchor: anchor(of: row, at: top(row) + half))
        default:
            return nil
        }
    }

    private func top(_ row: NoticeRow) -> CGFloat { frames[row]!.lowerBound }

    /// Puts each row where the last one reported has it by the heights between them: the rows touch, and a lazy stack
    /// doesn't report the ones it drops when the page jumps (Reduce Motion).
    private func placeRows() {
        guard let last = lastReported, let index = rows.firstIndex(of: last), let frame = frames[last] else { return }
        var edge = frame.lowerBound
        for row in rows[..<index].reversed() {
            let top = edge - height(row)
            frames[row] = top...edge
            edge = top
        }
        edge = frame.upperBound
        for row in rows[(index + 1)...] {
            let bottom = edge + height(row)
            frames[row] = edge...bottom
            edge = bottom
        }
    }

    private func height(_ row: NoticeRow) -> CGFloat { frames[row]!.upperBound - frames[row]!.lowerBound }

    /// The anchor that puts the top of `row` at `y`, as near as keeps a row taller than the view filling it; a row that
    /// fits goes to the view's top.
    private func anchor(of row: NoticeRow, at y: CGFloat) -> UnitPoint {
        let past = frames[row]!.upperBound - top(row) - viewport.height
        guard past > 0 else { return .top }
        return UnitPoint(x: 0, y: min(max((viewport.minY - y) / past, 0), 1))
    }

    fileprivate func record(_ row: NoticeRow, _ frame: ClosedRange<CGFloat>) {
        lastReported = row
        guard frames.updateValue(frame, forKey: row) == nil else { return }
        var low = 0, high = rows.count
        while low < high {
            let middle = (low + high) / 2
            if rows[middle] < row { low = middle + 1 } else { high = middle }
        }
        rows.insert(row, at: low)
    }

    private struct Tracking: ViewModifier {
        let row: NoticeRow
        let scroll: RemoteScroll

        func body(content: Content) -> some View {
            content.onGeometryChange(for: ClosedRange<CGFloat>.self) {
                let frame = $0.frame(in: .global)
                return frame.minY...frame.maxY
            } action: { scroll.record(row, $0) }
        }
    }
}
#endif
