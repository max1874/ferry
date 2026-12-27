import CoreGraphics
import SwiftUI
import UIKit

nonisolated struct ImageZoomFrame: Equatable {
    var zoom = 1.0
    var x = 0.0
    var y = 0.0
}

/// Bounds follow the fitted raster, not the empty letterbox. Small images can still be inspected.
nonisolated struct ImageZoomGeometry {
    let image: CGSize
    let viewport: CGSize

    func clamped(_ frame: ImageZoomFrame) -> ImageZoomFrame {
        guard image.width > 0, image.height > 0, viewport.width > 0, viewport.height > 0 else { return ImageZoomFrame() }
        let zoom = min(8, max(1, frame.zoom))
        let fit = min(viewport.width / image.width, viewport.height / image.height)
        let x = max(0, (Double(image.width * fit) * zoom - Double(viewport.width)) / 2)
        let y = max(0, (Double(image.height * fit) * zoom - Double(viewport.height)) / 2)
        return ImageZoomFrame(zoom: zoom, x: min(x, max(-x, frame.x)), y: min(y, max(-y, frame.y)))
    }

    /// The same part of the image after the viewport changed size, as when iPhone Duo opens.
    func resized(_ frame: ImageZoomFrame, from old: CGSize) -> ImageZoomFrame {
        guard old.width > 0, old.height > 0, image.width > 0, image.height > 0 else { return clamped(frame) }
        let ratio = Double(min(viewport.width / image.width, viewport.height / image.height)
                           / min(old.width / image.width, old.height / image.height))
        return clamped(ImageZoomFrame(zoom: frame.zoom, x: frame.x * ratio, y: frame.y * ratio))
    }

    func zoomed(_ frame: ImageZoomFrame, to zoom: Double, anchor: CGPoint = .zero) -> ImageZoomFrame {
        let zoom = min(8, max(1, zoom)), ratio = zoom / frame.zoom
        return clamped(ImageZoomFrame(zoom: zoom,
            x: Double(anchor.x) - (Double(anchor.x) - frame.x) * ratio,
            y: Double(anchor.y) - (Double(anchor.y) - frame.y) * ratio))
    }

    func panned(_ frame: ImageZoomFrame, by translation: CGSize) -> ImageZoomFrame {
        clamped(ImageZoomFrame(zoom: frame.zoom, x: frame.x + Double(translation.width), y: frame.y + Double(translation.height)))
    }
}

/// What a one-finger drag over a fitted photo asks for when it ends.
nonisolated enum ViewerSwipe: Equatable {
    case step(Int), close

    static func ended(_ drag: CGSize) -> Self? {
        if drag.height > 96, drag.height > abs(drag.width) { return .close }
        if abs(drag.width) > 72, abs(drag.width) > abs(drag.height) { return .step(drag.width < 0 ? 1 : -1) }
        return nil
    }

    /// The photo follows the finger only where letting go leads somewhere.
    static func following(_ drag: CGSize, steps: Bool) -> CGSize {
        if abs(drag.width) > abs(drag.height) { return CGSize(width: steps ? drag.width : 0, height: 0) }
        return CGSize(width: 0, height: max(0, drag.height))
    }
}

/// The photo's own gestures while there is no photo to zoom: still loading, or not previewable.
struct ViewerGestures: ViewModifier {
    let step: (Int) -> Void
    let close: () -> Void

    func body(content: Content) -> some View {
        content.contentShape(.rect).onTapGesture(perform: close)
            .gesture(DragGesture(minimumDistance: 8).onEnded { value in
                switch ViewerSwipe.ended(value.translation) {
                case .step(let delta): step(delta)
                case .close: close()
                case nil: break
                }
            })
    }
}

/// Local presentation only: the caller owns the admitted raster and its lifetime.
struct ZoomableImage: View {
    let image: UIImage
    let name: String
    var step: ((Int) -> Void)? = nil
    var close: () -> Void
    @State private var frame = ImageZoomFrame()
    @GestureState private var gestureStart: ImageZoomFrame? = nil
    @GestureState(resetTransaction: Transaction(animation: .snappy(duration: 0.28))) private var pull = CGSize.zero

    var body: some View {
        GeometryReader { proxy in
            let geometry = ImageZoomGeometry(image: image.size, viewport: proxy.size)
            Image(uiImage: image).resizable().scaledToFit()
                .frame(width: proxy.size.width, height: proxy.size.height)
                .scaleEffect(frame.zoom).offset(x: frame.x + pull.width, y: frame.y + pull.height)
                .frame(width: proxy.size.width, height: proxy.size.height)
                .clipped().contentShape(.rect)
                .onTapGesture(count: 2) { point in
                    let anchor = CGPoint(x: point.x - proxy.size.width / 2, y: point.y - proxy.size.height / 2)
                    withAnimation(.snappy(duration: 0.28)) {
                        frame = frame.zoom > 1 ? ImageZoomFrame() : geometry.zoomed(frame, to: 2.5, anchor: anchor)
                    }
                }
                .onTapGesture(perform: close)
                .gesture(DragGesture(minimumDistance: 8).simultaneously(with: MagnifyGesture())
                    .updating($gestureStart) { _, start, _ in if start == nil { start = frame } }
                    .updating($pull) { value, pull, _ in
                        let fitted = value.second == nil && frame.zoom == 1 && (gestureStart?.zoom ?? 1) == 1
                        pull = fitted ? ViewerSwipe.following(value.first?.translation ?? .zero, steps: step != nil) : .zero
                    }
                    .onChanged { value in
                        guard let start = gestureStart else { return }
                        var next = start
                        if let magnification = value.second {
                            let anchor = CGPoint(x: (magnification.startAnchor.x - 0.5) * proxy.size.width,
                                                 y: (magnification.startAnchor.y - 0.5) * proxy.size.height)
                            next = geometry.zoomed(start, to: start.zoom * Double(magnification.magnification), anchor: anchor)
                        }
                        if let translation = value.first?.translation { next = geometry.panned(next, by: translation) }
                        frame = next
                    }
                    .onEnded { value in
                        // A pan while enlarged or any pinch must neither close nor move to a different original.
                        guard frame.zoom == 1, value.second == nil, let drag = value.first else { return }
                        switch ViewerSwipe.ended(drag.translation) {
                        case .step(let delta): step?(delta)
                        case .close: close()
                        case nil: break
                        }
                    })
                .accessibilityLabel(Text(verbatim: name))
                .accessibilityValue(Text(verbatim: "\(Int((frame.zoom * 100).rounded()))%"))
                .accessibilityHint("Pinch or double-tap to zoom. Drag to inspect the enlarged image.")
                .accessibilityZoomAction { action in
                    frame = geometry.zoomed(frame, to: action.direction == .zoomIn ? frame.zoom * 1.5 : frame.zoom / 1.5)
                }
                .accessibilityAction(named: "Move image left") { frame = geometry.panned(frame, by: CGSize(width: -48, height: 0)) }
                .accessibilityAction(named: "Move image right") { frame = geometry.panned(frame, by: CGSize(width: 48, height: 0)) }
                .accessibilityAction(named: "Move image up") { frame = geometry.panned(frame, by: CGSize(width: 0, height: -48)) }
                .accessibilityAction(named: "Move image down") { frame = geometry.panned(frame, by: CGSize(width: 0, height: 48)) }
                .onChange(of: proxy.size) { old, new in
                    frame = ImageZoomGeometry(image: image.size, viewport: new).resized(frame, from: old)
                }
        }
    }
}

/// The existing shared profile raster, separate from attachment navigation and saving.
struct ProfilePhotoViewer: View {
    let image: UIImage
    let name: String
    let close: () -> Void

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            ZoomableImage(image: image, name: name + " — profile photo", close: close)
        }
        .overlay(alignment: .top) {
            HStack {
                Text(verbatim: name).lineLimit(1)
                Spacer(minLength: 8)
                Button("Close", systemImage: "xmark", action: close).labelStyle(.iconOnly).buttonStyle(.glass)
            }.foregroundStyle(.white).padding(.horizontal, 16).padding(.vertical, 8).background(.black.opacity(0.55))
        }
        .preferredColorScheme(.dark)
    }
}
