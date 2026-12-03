import SwiftUI

// Geometry changes also come from lazy layout, keyboard insets and scrollTo.
// Only actual movement toward the requested edge during a touch-driven scroll
// spends the intent. Completing a request never arms another one.
nonisolated struct HistoryPrefetch {
    nonisolated enum Edge: Sendable { case earlier, more }
    nonisolated struct Sample: Equatable, Sendable {
        let top, bottomGap, viewport: CGFloat
    }
    private(set) var armed = false
    mutating func beginDrag() { armed = true }
    mutating func reset() { armed = false }

    mutating func consume(from old: Sample, to new: Sample, edge: Edge, available: Bool) -> Bool {
        guard armed, available, new.viewport > 0, old.viewport == new.viewport else { return false }
        let approaching = switch edge {
        case .earlier: new.top < old.top && new.top <= new.viewport
        case .more: new.top > old.top && new.bottomGap < old.bottomGap && new.bottomGap <= new.viewport
        }
        guard approaching else { return false }
        reset(); return true
    }
}

private struct HistoryPrefetchModifier: ViewModifier {
    let edge: HistoryPrefetch.Edge
    let available: Bool
    let identity: UUID
    let load: () -> Void
    @State private var intent = HistoryPrefetch()

    func body(content: Content) -> some View {
        content.onScrollPhaseChange { _, phase in
            if phase == .interacting { intent.beginDrag() }
            else if phase != .decelerating { intent.reset() }
        }
        .onScrollGeometryChange(for: HistoryPrefetch.Sample.self) { geometry in
            let visible = geometry.visibleRect
            return .init(top: visible.minY, bottomGap: geometry.contentSize.height - visible.maxY, viewport: visible.height)
        } action: { old, new in
            if intent.armed && intent.consume(from: old, to: new, edge: edge, available: available) { load() }
        }
        .onChange(of: identity) { intent.reset() }
        .onDisappear { intent.reset() }
    }
}

extension View {
    func prefetchHistory(toward edge: HistoryPrefetch.Edge, available: Bool, identity: UUID,
                         load: @escaping () -> Void) -> some View {
        modifier(HistoryPrefetchModifier(edge: edge, available: available, identity: identity, load: load))
    }
}
