import SwiftUI
import UIKit

nonisolated enum GalleryIndex {
    /// Previous and next wrap at both ends; a single image has neither.
    static func step(count: Int, index: Int, delta: Int) -> Int {
        guard count > 1 else { return index }
        return ((index + delta) % count + count) % count
    }

    /// The selected original is read only on demand. Automatic neighbors use cached thumbnails.
    static func window(count: Int, index: Int, automatic: Bool) -> [Int] {
        guard (0..<count).contains(index) else { return [] }
        var result = [index]
        if automatic {
            for delta in [1, -1] {
                let neighbor = step(count: count, index: index, delta: delta)
                if !result.contains(neighbor) { result.append(neighbor) }
            }
        }
        return result
    }
}

extension GalleryIndex {
    /// Only images allowed by their persisted presentation (or the legacy limit), in the view's order,
    /// The caller removes collapsed groups; an unavailable thumbnail does not block opening the original.
    @MainActor static func eligible(_ rows: [MessagePayload], images: [String: UIImage?]) -> [MessagePayload] {
        rows.filter { row in
            guard row.file?.canPreview == true else { return false }
            return true
        }
    }
}

/// Opens the originating view's gallery at a message ID. Absent outside a view that lists images.
nonisolated struct GalleryAction {
    let open: @MainActor (String) -> Void
}

private nonisolated struct GalleryActionKey: EnvironmentKey {
    nonisolated static var defaultValue: GalleryAction? { nil }
}

extension EnvironmentValues {
    nonisolated var openGallery: GalleryAction? {
        get { self[GalleryActionKey.self] }
        set { self[GalleryActionKey.self] = newValue }
    }
}

/// Browse only the eligible images the originating view already lists. Save keeps the original bytes.
struct ImageGallery: View {
    let model: AppModel
    let entries: [MessagePayload]
    @Binding var current: String?
    var prefs = LocalPreferences()
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if let id = current, let index = entries.firstIndex(where: { $0.id == id }) {
                page(entries[index], index: index)
            } else {
                // The image left the view (recalled or collapsed): close, never substitute another.
                Color.clear.onAppear { current = nil }
            }
        }
        .preferredColorScheme(.dark)
    }

    @ViewBuilder private func page(_ message: MessagePayload, index: Int) -> some View {
        let name = message.file?.name ?? "image"
        let window = GalleryIndex.window(count: entries.count, index: index, automatic: prefs.autoImages)
            .map { entries[$0] }
        ZStack {
            switch model.fullImages[message.id] {
            case .some(.some(let decoded)):
                Image(uiImage: decoded).resizable().scaledToFit().accessibilityLabel(Text(verbatim: name))
            case .some(.none):
                Text("Could not preview image. Save the original instead.").foregroundStyle(.white)
            case .none:
                ProgressView().tint(.white).accessibilityLabel("Loading image")
            }
        }
        .id(message.id)
        .onAppear { model.showImage(message.id) }
        .onDisappear { model.hideImage(message.id); model.releaseFullImage(message.id) }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .contentShape(.rect)
        .onTapGesture { current = nil }
        .gesture(DragGesture(minimumDistance: 24).onEnded { drag in
            let dx = drag.translation.width
            guard entries.count > 1, abs(dx) > 72, abs(dx) > abs(drag.translation.height) else { return }
            select(index, delta: dx < 0 ? 1 : -1)
        })
        .overlay(alignment: .top) {
            HStack(spacing: 12) {
                Text(verbatim: "\(index + 1) / \(entries.count) · \(name)").font(.callout.weight(.semibold)).lineLimit(1)
                Spacer(minLength: 0)
                SaveControl(name: name) { await model.fileDownload(for: message) }
                Button("Close", systemImage: "xmark") { current = nil }.labelStyle(.iconOnly).buttonStyle(.glass)
            }
            .foregroundStyle(.white).padding(.horizontal, 16).padding(.vertical, 8)
            .background(.black.opacity(0.55))
        }
        .overlay {
            if entries.count > 1 {
                HStack {
                    Button("Previous image", systemImage: "chevron.left") { select(index, delta: -1) }
                    Spacer()
                    Button("Next image", systemImage: "chevron.right") { select(index, delta: 1) }
                }
                .labelStyle(.iconOnly).buttonStyle(.glass).buttonBorderShape(.circle).controlSize(.large).padding(.horizontal, 8)
            }
        }
        // Only the selection (and, with automatic previews, its neighbors) is read, selection first.
        .task(id: GalleryImageRead(ids: window.map(\.id), active: scenePhase == .active)) {
            guard scenePhase == .active else { return }
            for entry in window {
                guard !Task.isCancelled else { return }
                if entry.id == message.id { await model.loadFullImage(for: entry) }
                else { await model.loadImage(for: entry) }
            }
        }
    }

    private func select(_ index: Int, delta: Int) {
        current = entries[GalleryIndex.step(count: entries.count, index: index, delta: delta)].id
    }
}

private struct GalleryImageRead: Equatable { let ids: [String]; let active: Bool }
