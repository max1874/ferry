import SwiftUI

struct TimelineContentPreview: View {
    let automaticImages: Bool
    let groupFiles: Bool
    let linkCards: Bool
    let videoPreviews: Bool
    var imageLimit: Int64 = Int64(FileInfo.previewLimit)

    var body: some View {
        VStack(alignment: .leading, spacing: 5) {
            Text("Example · Two photos, one send").font(.caption).foregroundStyle(FerryTheme.secondaryText)
            if groupFiles {
                bubble {
                    if automaticImages && imageLimit >= 24 * ImageLimitFormat.mebibyte {
                        HStack(spacing: 3) { photo(.pier); photo(.cove) }
                    } else {
                        VStack(alignment: .leading) { photo(.pier); photo(.cove) }
                    }
                }
                .accessibilityElement(children: .contain).accessibilityLabel("Grouped photos")
            } else {
                bubble { photo(.pier) }
                bubble { photo(.cove) }
            }
            bubble { Text(verbatim: "https://example.com/sailings") }
            if linkCards { Text("Lantern Cove ferry timetable").fontWeight(.semibold) }
            VStack(alignment: .trailing, spacing: 4) {
                bubble { Text(verbatim: "https://youtu.be/HarborTour01") }
                if linkCards && videoPreviews {
                    HStack(spacing: 7) {
                        HarborTile(scene: .sail).frame(width: 48, height: 27)
                        Text("Morning sail around Lantern Cove").fontWeight(.semibold)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .trailing)
        }
        .font(.footnote).padding(.vertical, 4)
    }

    private func bubble<Content: View>(@ViewBuilder _ content: () -> Content) -> some View {
        content().padding(6).background(FerryTheme.inset, in: RoundedRectangle(cornerRadius: 9))
    }

    @ViewBuilder private func photo(_ scene: HarborTile.Scene) -> some View {
        let name = scene == .pier ? "Pier.jpg" : "Cove.jpg"
        let size: Int64 = (scene == .pier ? 2 : 24) * ImageLimitFormat.mebibyte
        if size > imageLimit {
            Label("\(name) · \(ImageLimitFormat.label(size)) · File", systemImage: "doc")
        } else if automaticImages { HarborTile(scene: scene).frame(width: 64, height: 36) }
        else { Text("\(name) · Preview on tap") }
    }
}

// All three miniatures are drawn in a 64 × 36 space; none resolves a URL or file.
private struct HarborTile: View {
    enum Scene { case pier, cove, sail }
    let scene: Scene

    var body: some View {
        Canvas { context, size in
            context.scaleBy(x: size.width / 64, y: size.height / 36)
            let sky: Color = switch scene {
            case .pier: Color(red: 0.96, green: 0.74, blue: 0.61)
            case .cove: Color(red: 0.71, green: 0.87, blue: 0.80)
            case .sail: Color(red: 0.73, green: 0.85, blue: 0.93)
            }
            context.fill(Path(CGRect(x: 0, y: 0, width: 64, height: 36)), with: .color(sky))
            context.fill(Path(ellipseIn: CGRect(x: scene == .cove ? 11 : 44, y: 6, width: 10, height: 10)), with: .color(Color(red: 1, green: 0.91, blue: 0.71)))
            context.fill(Path(CGRect(x: 0, y: 23, width: 64, height: 13)), with: .color(Color(red: 0.46, green: 0.71, blue: 0.71)))
            var land = Path()
            switch scene {
            case .pier:
                land.addRect(CGRect(x: 0, y: 22, width: 36, height: 3))
                land.addRect(CGRect(x: 8, y: 25, width: 3, height: 9))
                land.addRect(CGRect(x: 29, y: 25, width: 3, height: 6))
            case .cove:
                land.move(to: CGPoint(x: 0, y: 24))
                land.addQuadCurve(to: CGPoint(x: 23, y: 20), control: CGPoint(x: 12, y: 13))
                land.addQuadCurve(to: CGPoint(x: 43, y: 23), control: CGPoint(x: 34, y: 27))
                land.addQuadCurve(to: CGPoint(x: 0, y: 28), control: CGPoint(x: 25, y: 29))
                land.closeSubpath()
            case .sail:
                land.addLines([CGPoint(x: 34, y: 7), CGPoint(x: 34, y: 23), CGPoint(x: 22, y: 23)])
                land.closeSubpath()
                land.addLines([CGPoint(x: 36, y: 11), CGPoint(x: 44, y: 23), CGPoint(x: 36, y: 23)])
                land.closeSubpath()
                land.addLines([CGPoint(x: 20, y: 25), CGPoint(x: 46, y: 25), CGPoint(x: 42, y: 29), CGPoint(x: 25, y: 29)])
                land.closeSubpath()
            }
            context.fill(land, with: .color(Color(red: 0.19, green: 0.34, blue: 0.39)))
        }
        .clipShape(RoundedRectangle(cornerRadius: 4))
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(scene == .sail ? "Sample video thumbnail: a sailboat" : scene == .pier ? "Pier.jpg: a pier at sunrise" : "Cove.jpg: a sheltered cove"))
    }
}
