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

/// Browse only the eligible images the originating view already lists. The photo has the screen to itself:
/// a tap or a swipe down closes it, a swipe across moves on, and its actions wait at the bottom right.
struct ImageGallery: View {
    let model: AppModel
    let entries: [MessagePayload]
    @Binding var current: String?
    var prefs = LocalPreferences()
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.messageResultActions) private var resultActions
    @State private var files = FileSave()
    @State private var forwarding: MessagePayload?
    /// The side the next photo comes from.
    @State private var entering = Edge.trailing

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if let id = current, let index = entries.firstIndex(where: { $0.id == id }) {
                page(entries[index], index: index).ignoresSafeArea()
                    .transition(reduceMotion ? .opacity : .asymmetric(insertion: .move(edge: entering),
                                                                     removal: .move(edge: entering == .trailing ? .leading : .trailing)))
                controls(entries[index], index: index)
            } else {
                // The image left the view (recalled or collapsed): close, never substitute another.
                Color.clear.onAppear { current = nil }
            }
        }
        .statusBarHidden()
        .preferredColorScheme(.dark)
        .modifier(FileSavePresentation(save: files))
        .sheet(item: $forwarding) { MessageForwardView(model: model, message: $0, context: resultActions?.context) }
        .onChange(of: current) { files.cancel() }
    }

    private func page(_ message: MessagePayload, index: Int) -> some View {
        let window = GalleryIndex.window(count: entries.count, index: index, automatic: prefs.autoImages)
            .map { entries[$0] }
        return GalleryPage(message: message, decoded: model.fullImages[message.id], preview: model.images[message.id] ?? nil, several: entries.count > 1,
                           step: { select(index, delta: $0) }, close: close)
            .id(message.id)
            .onAppear { model.showImage(message.id) }
            .onDisappear { model.hideImage(message.id); model.releaseFullImage(message.id) }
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

    private func controls(_ message: MessagePayload, index: Int) -> some View {
        let phase = model.photoSave.phases[message.id]
        let copy = model.imageCopy.note.flatMap { $0.key == message.id ? $0 : nil }
        return VStack(alignment: .trailing, spacing: 6) {
            Spacer()
            Group {
                // The buttons themselves show progress and success.
                if let copy, copy.failed { ImageCopyNote(note: copy) }
                if let phase, phase.isProblem { PhotoSaveNote(phase: phase) }
            }
            .padding(.horizontal, 12).padding(.vertical, 8)
            .background(FerryTheme.viewerControl, in: .rect(cornerRadius: 8)).padding(.trailing, 6)
            HStack(spacing: 0) {
                if entries.count > 1 {
                    Text(verbatim: "\(index + 1) / \(entries.count)").font(.subheadline).monospacedDigit().lineLimit(1)
                        .foregroundStyle(.white.opacity(0.8)).shadow(color: .black, radius: 3)
                        .accessibilityLabel("Image \(index + 1) of \(entries.count)")
                }
                Spacer(minLength: 0)
                if !ImageCopy.images(in: [message]).isEmpty {
                    Button(copy?.text ?? "Copy image", systemImage: copy?.text == "Copied" ? "checkmark" : "square.on.square") {
                        if canAct(message) { model.imageCopy.start([message], key: message.id, model: model) }
                    }
                    .accessibilityIdentifier("viewer-copy")
                }
                Button { if canAct(message) { model.photoSave.toggle(message, model: model) } } label: {
                    if phase == .saving { ProgressView().tint(.white).controlSize(.small) }
                    else { Image(systemName: phase == .saved ? "checkmark" : "arrow.down.to.line") }
                }
                .accessibilityLabel(phase == .saving ? "Cancel saving" : phase == .saved ? "Saved to Photos" : "Save to Photos")
                .accessibilityIdentifier("viewer-save")
                Menu { more(message) } label: {
                    if files.busy { ProgressView().tint(.white).controlSize(.small) }
                    else { Image(systemName: "ellipsis") }
                }
                .menuStyle(.button).accessibilityLabel("More").accessibilityIdentifier("viewer-more")
            }
            .labelStyle(.iconOnly).buttonStyle(ViewerButtonStyle())
        }
        // The 32-point squares end 20 points from the side and 40 from the bottom of the screen.
        .padding(EdgeInsets(top: 0, leading: 20, bottom: 34, trailing: 14))
        .ignoresSafeArea(edges: .bottom)
    }

    @ViewBuilder private func more(_ message: MessagePayload) -> some View {
        Button(files.busy ? "Cancel download" : "Save to Files", systemImage: "folder") {
            files.toggle { await model.fileDownload(for: message) }
        }
        if model.canForward(message) {
            Button("Forward", systemImage: "arrowshape.turn.up.right") { if canAct(message) { forwarding = message } }
        }
        if model.canReply(to: message, in: resultActions?.context) {
            Button("Reply", systemImage: "arrowshape.turn.up.left") {
                guard canAct(message) else { return }
                close()
                if let resultActions { resultActions.reply([message]) } else { model.startReply(to: message) }
            }
        }
    }

    private func canAct(_ message: MessagePayload) -> Bool {
        model.isActive && !model.localLock.locked &&
            (resultActions?.context.contains(message, in: model) ?? model.messages.contains { MessageForwardCopy.matchesSource($0, original: message) })
    }

    private func close() { current = nil }

    private func select(_ index: Int, delta: Int) {
        guard entries.count > 1 else { return }
        entering = delta > 0 ? .trailing : .leading
        let next = entries[GalleryIndex.step(count: entries.count, index: index, delta: delta)].id
        withAnimation(.snappy(duration: 0.28)) { current = next }
    }
}

private struct GalleryPage: View {
    let message: MessagePayload
    /// No value yet while the original loads; nil inside when it cannot be shown.
    let decoded: UIImage??
    /// The timeline's small copy, which stands in until the original is ready.
    let preview: UIImage?
    let several: Bool
    let step: (Int) -> Void
    let close: () -> Void
    /// The model holds one original at a time. This one stays on screen while it slides away.
    @State private var shown: UIImage?

    var body: some View {
        Group {
            if let image = (decoded ?? nil) ?? shown ?? (decoded == nil ? preview : nil) {
                ZoomableImage(image: image, name: message.file?.name ?? "image", step: several ? step : nil, close: close)
                    .overlay { if decoded == nil, shown == nil { SlowLoad() } }
            } else {
                Group {
                    if decoded == nil {
                        SlowLoad()
                    } else {
                        Text("Could not preview image. Save the original instead.").foregroundStyle(.white)
                            .multilineTextAlignment(.center).padding(.horizontal, 20)
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity).clearOfFold([.leading, .top])
                .modifier(ViewerGestures(step: step, close: close))
            }
        }
        .onChange(of: decoded ?? nil, initial: true) { _, image in if let image { shown = image } }
        .accessibilityAction(.escape, close)
        .accessibilityAction(named: "Close", close)
        .accessibilityActions {
            if several {
                Button("Next image") { step(1) }
                Button("Previous image") { step(-1) }
            }
        }
    }
}

/// Appears only when the original takes a moment, so paging on a fast network does not flicker.
private struct SlowLoad: View {
    @State private var visible = false

    var body: some View {
        ProgressView().tint(.white).accessibilityLabel("Loading image")
            .frame(width: 44, height: 44).background(FerryTheme.viewerControl, in: .rect(cornerRadius: 8))
            .opacity(visible ? 1 : 0).allowsHitTesting(false)
            .task { try? await Task.sleep(for: .milliseconds(400)); withAnimation(.easeOut(duration: 0.2)) { visible = true } }
    }
}

/// A solid square that holds over a white photo and a black one, in a 44-point touch area.
private struct ViewerButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 15, weight: .medium)).foregroundStyle(.white)
            .contentTransition(.symbolEffect(.replace))
            .frame(width: 32, height: 32)
            .background(configuration.isPressed ? FerryTheme.viewerControlPressed : FerryTheme.viewerControl, in: .rect(cornerRadius: 8))
            .frame(width: 44, height: 44).contentShape(.rect)
    }
}

private struct GalleryImageRead: Equatable { let ids: [String]; let active: Bool }
