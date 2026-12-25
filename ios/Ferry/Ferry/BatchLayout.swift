import SwiftUI

struct BatchImageTile: LayoutValueKey {
    nonisolated static let defaultValue = false
}

// Change placement, not view identity: a tap-to-preview or failed decode
// never reparents the member that owns a picker, request or context menu.
struct BatchLayout: Layout {
    private let gap: CGFloat = 6
    private func frames(width: CGFloat, subviews: Subviews) -> ([CGRect], CGFloat) {
        var rects = Array(repeating: CGRect.zero, count: subviews.count)
        let photos = subviews.indices.filter { subviews[$0][BatchImageTile.self] }
        let columns = min(photos.count, width >= 480 ? 4 : width >= 220 ? 2 : 1)
        var y: CGFloat = 0
        if columns > 0 {
            let w = (width - CGFloat(columns - 1) * gap) / CGFloat(columns)
            for start in stride(from: 0, to: photos.count, by: columns) {
                var height: CGFloat = 0
                for col in 0..<min(columns, photos.count - start) {
                    let i = photos[start + col], h = subviews[i].sizeThatFits(.init(width: w, height: nil)).height
                    rects[i] = CGRect(x: CGFloat(col) * (w + gap), y: y, width: w, height: h)
                    height = max(height, h)
                }
                y += height + gap
            }
        }
        for i in subviews.indices where !subviews[i][BatchImageTile.self] {
            let h = subviews[i].sizeThatFits(.init(width: width, height: nil)).height
            rects[i] = CGRect(x: 0, y: y, width: width, height: h)
            y += h + gap
        }
        return (rects, max(0, y - gap))
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let w = proposal.width.flatMap { $0.isFinite ? $0 : nil } ?? 320
        return CGSize(width: w, height: frames(width: w, subviews: subviews).1)
    }
    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let (rects, _) = frames(width: bounds.width, subviews: subviews)
        for i in subviews.indices {
            let r = rects[i]
            subviews[i].place(at: CGPoint(x: bounds.minX + r.minX, y: bounds.minY + r.minY),
                              anchor: .topLeading, proposal: .init(width: r.width, height: r.height))
        }
    }
}
