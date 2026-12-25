import SwiftUI

// iPhone Duo (iOS 27.1). Xcode 26 builds without these parts, as on every other iPhone.

extension EnvironmentValues {
    /// The system stands this screen's bars on a side: closed, or open in landscape. Only items with a symbol go there.
    var barsAtSide: Bool {
        #if compiler(>=6.4)
        if #available(iOS 27.1, *) { return toolbarVerticalEdge != nil }
        #endif
        return false
    }
}

extension GeometryProxy {
    /// While the device stands partly open: how much of each edge to give up to end before or after the fold.
    /// Zero without a fold, and where it only touches the window's edge (Split View).
    nonisolated var foldInsets: EdgeInsets {
        #if compiler(>=6.4)
        if #available(iOS 27.1, *), let fold = reservedRegions(kind: .division).first?.frame {
            let half: CGFloat = 200
            if fold.height > fold.width, fold.minX > half, size.width - fold.maxX > half {
                return EdgeInsets(top: 0, leading: fold.maxX, bottom: 0, trailing: size.width - fold.minX)
            }
            if fold.width > fold.height, fold.minY > half, size.height - fold.maxY > half {
                return EdgeInsets(top: fold.maxY, leading: 0, bottom: size.height - fold.minY, trailing: 0)
            }
        }
        #endif
        return EdgeInsets()
    }
}

extension View {
    /// For a view that fills its space: `.leading` moves its content past an upright fold, `.top` below a level one.
    func clearOfFold(_ edges: Edge.Set) -> some View { modifier(ClearOfFold(edges: edges)) }
}

private struct ClearOfFold: ViewModifier {
    let edges: Edge.Set
    @State private var insets = EdgeInsets()

    func body(content: Content) -> some View {
        content.padding(insets)
            .onGeometryChange(for: EdgeInsets.self) { [edges] view in
                let fold = view.foldInsets
                return EdgeInsets(top: edges.contains(.top) ? fold.top : 0, leading: edges.contains(.leading) ? fold.leading : 0,
                                  bottom: 0, trailing: 0)
            } action: { insets = $0 }
    }
}

/// Actions in the system's own ⋯ menu, so a side bar never shows two.
struct SystemMoreMenu<Actions: View>: ToolbarContent {
    @ViewBuilder let actions: () -> Actions

    var body: some ToolbarContent {
        #if compiler(>=6.4)
        if #available(iOS 27.0, *) { ToolbarOverflowMenu(content: actions) }
        #else
        ToolbarItem(placement: .topBarTrailing) { Menu("More options", systemImage: "ellipsis", content: actions) }
        #endif
    }
}
