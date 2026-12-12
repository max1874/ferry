import CoreGraphics
import Foundation
import SwiftUI
import UIKit

/// How the profile photo editor frames its source, as on the Web (photo-crop.js) and Android: the saved square's
/// centre in source pixels, a zoom of 100–300 % and an angle of −180…180° (clockwise on screen).
nonisolated struct PhotoFrame: Equatable {
    var cx: Double
    var cy: Double
    var zoom = 1.0
    var degrees = 0.0
}

/// The editor's geometry for an upright source. The saved square is turned by the angle; along either source axis it
/// spans side·(|cos|+|sin|), and at 100 % that span covers the shorter source side. The centre is clamped so the span
/// stays inside the source: the square, and so the round avatar inside it, never shows empty area.
nonisolated struct PhotoCrop {
    static let minZoom = 1.0
    static let maxZoom = 3.0
    let width: Double
    let height: Double

    init(width: Int, height: Int) {
        self.width = Double(max(width, 1))
        self.height = Double(max(height, 1))
    }

    func centered() -> PhotoFrame { PhotoFrame(cx: width / 2, cy: height / 2) }

    /// The saved square's side in source pixels.
    func side(_ frame: PhotoFrame) -> Double {
        let radians = frame.degrees * .pi / 180
        return min(width, height) / (frame.zoom * (abs(cos(radians)) + abs(sin(radians))))
    }

    func clamped(_ frame: PhotoFrame) -> PhotoFrame {
        let zoom = min(max(frame.zoom, Self.minZoom), Self.maxZoom)
        let reach = min(width, height) / (2 * zoom) // half the span along each source axis, whatever the angle
        return PhotoFrame(cx: min(max(frame.cx, reach), width - reach), cy: min(max(frame.cy, reach), height - reach),
                          zoom: zoom, degrees: min(max(frame.degrees, -180), 180))
    }

    /// Move the photo by (`dx`, `dy`) on screen, where `view` screen points show the saved square's side.
    func panned(_ frame: PhotoFrame, dx: Double, dy: Double, view: Double) -> PhotoFrame {
        guard view.isFinite, view > 0 else { return clamped(frame) }
        let radians = frame.degrees * .pi / 180, perPoint = side(frame) / view
        var next = frame
        next.cx -= (cos(radians) * dx + sin(radians) * dy) * perPoint
        next.cy -= (-sin(radians) * dx + cos(radians) * dy) * perPoint
        return clamped(next)
    }

    func zoomed(_ frame: PhotoFrame, _ zoom: Double) -> PhotoFrame { var next = frame; next.zoom = zoom; return clamped(next) }
    func turned(_ frame: PhotoFrame, _ degrees: Double) -> PhotoFrame { var next = frame; next.degrees = degrees; return clamped(next) }

    /// The Web's ↻ 90° button: a quarter turn clockwise, wrapped into −180…180°.
    func rotatedClockwise(_ frame: PhotoFrame) -> PhotoFrame {
        let next = frame.degrees + 90
        return turned(frame, next > 180 ? next - 360 : next)
    }

    /// The saved square's corners in source pixels: its top-left, top-right, bottom-right and bottom-left as shown.
    func corners(_ frame: PhotoFrame) -> [(x: Double, y: Double)] {
        let radians = frame.degrees * .pi / 180, c = cos(radians), s = sin(radians), half = side(frame) / 2
        return [(-half, -half), (half, -half), (half, half), (-half, half)].map { point in
            (x: frame.cx + c * point.0 + s * point.1, y: frame.cy - s * point.0 + c * point.1)
        }
    }
}

/// A chosen photo waiting in the editor. Nothing replaces the stored photo until Save.
nonisolated struct PhotoDraft: Identifiable {
    let id = UUID()
    let image: CGImage
}

/// The Web's "Edit profile photo" dialog: drag (or pinch) the chosen photo, Zoom and Angle sliders, ↻ 90°, Reset.
/// The dimmed area outside the circle is cut off. Only Save replaces the photo; Cancel keeps the old one.
struct PhotoEditorView: View {
    let draft: PhotoDraft
    let save: (Data) -> Void
    let cancel: () -> Void
    @State private var framing: PhotoFrame
    @State private var error: String? = nil
    /// The framing when the current drag or pinch began; SwiftUI resets it when the gesture ends or is cancelled.
    @GestureState private var gestureStart: PhotoFrame? = nil
    /// The middle two thirds of the stage are the saved square, as on the Web (128 of its 192 canvas pixels).
    private static let cropShare = 2.0 / 3.0

    init(draft: PhotoDraft, save: @escaping (Data) -> Void, cancel: @escaping () -> Void) {
        self.draft = draft
        self.save = save
        self.cancel = cancel
        _framing = State(initialValue: PhotoCrop(width: draft.image.width, height: draft.image.height).centered())
    }

    private var crop: PhotoCrop { PhotoCrop(width: draft.image.width, height: draft.image.height) }
    private var zoomText: String { "\(Int((framing.zoom * 100).rounded()))%" }
    private var angle: Int { Int(framing.degrees.rounded()) }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 12) {
                    Text("Drag the photo or pinch to zoom.").font(.subheadline).foregroundStyle(FerryTheme.secondaryText)
                    GeometryReader { proxy in
                        stage(view: Double(min(proxy.size.width, proxy.size.height)) * Self.cropShare)
                    }
                    .aspectRatio(1, contentMode: .fit)
                    .frame(maxWidth: 320)
                    HStack {
                        Text("Zoom")
                        Slider(value: Binding(get: { framing.zoom * 100 }, set: { framing = crop.zoomed(framing, $0 / 100) }), in: 100...300, step: 10)
                            .accessibilityLabel("Zoom").accessibilityValue(zoomText)
                        Text(zoomText).monospacedDigit().frame(minWidth: 48, alignment: .trailing).accessibilityHidden(true)
                    }
                    HStack {
                        Text("Angle")
                        Slider(value: Binding(get: { framing.degrees }, set: { framing = crop.turned(framing, $0.rounded()) }), in: -180...180, step: 1)
                            .accessibilityLabel("Angle").accessibilityValue("\(angle) degrees")
                        Text("\(angle)°").monospacedDigit().frame(minWidth: 48, alignment: .trailing).accessibilityHidden(true)
                    }
                    HStack {
                        Button("↻ 90°") { framing = crop.rotatedClockwise(framing) }
                            .accessibilityLabel("Rotate clockwise by 90 degrees")
                        Button("Reset") { framing = crop.centered() }
                        Spacer()
                    }
                    .buttonStyle(.bordered)
                    if let error { Text(error).foregroundStyle(FerryTheme.errorText).frame(maxWidth: .infinity, alignment: .leading) }
                }
                .padding()
            }
            .scrollBounceBehavior(.basedOnSize)
            .ferryScreen()
            .navigationTitle("Edit profile photo")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel", action: cancel) }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        do {
                            let photo = try ImageSample.framedProfilePhoto(draft.image, frame: framing)
                            save(photo)
                        } catch { self.error = "Photo not saved. \(error.localizedDescription)" }
                    }
                }
            }
        }
    }

    /// `view`: stage points showing the saved square's side.
    private func stage(view: Double) -> some View {
        let image = Image(decorative: draft.image, scale: 1), crop = self.crop, framing = self.framing, share = Self.cropShare
        let step = view / 8
        return Canvas { context, size in
            let shown = min(size.width, size.height) * CGFloat(share), scale = Double(shown) / crop.side(framing)
            // The Web's canvas order: centre, turn, scale, then the source with its chosen centre at the origin.
            var photo = context
            photo.translateBy(x: size.width / 2, y: size.height / 2)
            photo.rotate(by: .degrees(framing.degrees))
            photo.scaleBy(x: scale, y: scale)
            photo.translateBy(x: -framing.cx, y: -framing.cy)
            photo.draw(image, in: CGRect(x: 0, y: 0, width: crop.width, height: crop.height))
            let circle = CGRect(x: (size.width - shown) / 2, y: (size.height - shown) / 2, width: shown, height: shown)
            var shade = Path(CGRect(origin: .zero, size: size))
            shade.addEllipse(in: circle)
            context.fill(shade, with: .color(.black.opacity(0.54)), style: FillStyle(eoFill: true))
            context.stroke(Path(ellipseIn: circle), with: .color(.white), lineWidth: 1)
        }
        .background(FerryTheme.inset)
        .clipShape(.rect(cornerRadius: 10))
        .contentShape(.rect)
        .gesture(SimultaneousGesture(DragGesture(), MagnifyGesture())
            .updating($gestureStart) { _, start, _ in if start == nil { start = self.framing } }
            .onChanged { value in
                guard let start = gestureStart else { return }
                var next = start
                if let magnification = value.second?.magnification { next = crop.zoomed(next, start.zoom * Double(magnification)) }
                if let translation = value.first?.translation {
                    next = crop.panned(next, dx: Double(translation.width), dy: Double(translation.height), view: view)
                }
                self.framing = next
            })
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Photo position")
        .accessibilityHint("Drag the photo or pinch to zoom.")
        .accessibilityAction(named: "Move photo left") { move(dx: -step, dy: 0, view: view) }
        .accessibilityAction(named: "Move photo right") { move(dx: step, dy: 0, view: view) }
        .accessibilityAction(named: "Move photo up") { move(dx: 0, dy: -step, view: view) }
        .accessibilityAction(named: "Move photo down") { move(dx: 0, dy: step, view: view) }
    }

    private func move(dx: Double, dy: Double, view: Double) { framing = crop.panned(framing, dx: dx, dy: dy, view: view) }
}
