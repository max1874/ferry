import AVFoundation
import SwiftUI

/// One file waiting inside the composer's field: a photo or video as the picture itself, a voice recording that
/// can be played, or any other file by its name. While a Send runs, the tile in flight carries its progress.
struct QueuedFileTile: View {
    let model: AppModel
    let file: SelectedFile
    /// Whether a recording may play here: the composer is on screen and nothing else holds it.
    let canPlay: Bool
    @State private var poster: Poster?
    @ScaledMetric(relativeTo: .footnote) private var scaledSide: CGFloat = 132

    private var side: CGFloat { min(200, max(132, scaledSide)) }
    private var upload: UploadProgress? { model.upload }

    var body: some View {
        content
            .frame(width: side, height: side)
            .overlay { if let upload { progress(upload) } }
            .clipShape(.rect(cornerRadius: 20))
            .contentShape(.contextMenuPreview, .rect(cornerRadius: 20))
            .contextMenu {
                if !model.isSending {
                    Button("Remove", systemImage: "xmark") { model.removeFile(file.id) }
                    if model.files.count > 1 {
                        Button("Remove all", systemImage: "trash", role: .destructive) { model.clearFiles() }.disabled(model.preparingFiles)
                    }
                }
            }
            .overlay(alignment: .topTrailing) { if !model.isSending { removeButton } }
            .task { poster = await Poster.make(for: file, maxPixel: 600) }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("selected-file")
    }

    @ViewBuilder private var content: some View {
        if let poster {
            Color.clear
                .overlay { Image(decorative: poster.image, scale: 1).resizable().scaledToFill() }
                .overlay(alignment: .bottomLeading) {
                    if let length = poster.length {
                        Label(length, systemImage: "video.fill").font(.caption2.weight(.semibold)).monospacedDigit()
                            .foregroundStyle(.white).padding(.horizontal, 7).padding(.vertical, 3)
                            .background(.black.opacity(0.5), in: .capsule).padding(8)
                    }
                }
                .clipped()
                .accessibilityElement().accessibilityLabel(file.name).accessibilityAddTraits(.isImage)
        } else {
            VStack(alignment: .leading, spacing: 2) {
                if let recording = file.voicePreviewURL {
                    RecordingControl(playback: model.playback, file: file, url: recording, enabled: canPlay)
                } else {
                    Image(systemName: "doc").font(.title2).frame(height: 28).accessibilityHidden(true)
                    Spacer(minLength: 0)
                    Text(verbatim: file.name).font(.footnote.weight(.medium)).lineLimit(2).truncationMode(.middle)
                    Text(file.size, format: .byteCount(style: .file)).font(.caption).foregroundStyle(FerryTheme.secondaryText).lineLimit(1)
                }
            }
            .padding(12)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            .background(Color(uiColor: .tertiarySystemFill))
        }
    }

    private var removeButton: some View {
        Button { model.removeFile(file.id) } label: {
            Image(systemName: "xmark").font(.system(size: 10, weight: .bold)).foregroundStyle(.white)
                .frame(width: 24, height: 24).background(.black.opacity(0.5), in: .circle)
                .padding(8).frame(width: 44, height: 44, alignment: .topTrailing).contentShape(.rect)
        }
        .buttonStyle(.plain).accessibilityLabel("Remove \(file.name)")
    }

    private func progress(_ upload: UploadProgress) -> some View {
        let current = upload.file == file.id
        return Color.black.opacity(current ? 0.4 : 0.2).overlay {
            if current {
                Circle().stroke(.white.opacity(0.3), lineWidth: 3.5)
                    .overlay { Circle().trim(from: 0, to: upload.fileFraction).stroke(.white, style: .init(lineWidth: 3.5, lineCap: .round)).rotationEffect(.degrees(-90)) }
                    .frame(width: 36, height: 36)
                    .animation(.linear(duration: 0.2), value: upload.fileFraction)
                    .accessibilityElement().accessibilityLabel(upload.label).accessibilityValue("\(upload.filePercent)%")
            }
        }
        .allowsHitTesting(false)
    }
}

/// Plays the unsent recording in place. It ends when its tile goes away or the composer is covered.
private struct RecordingControl: View {
    let playback: AttachmentPlayback
    let file: SelectedFile
    let url: URL
    let enabled: Bool
    @State private var length: Double?

    private var source: AttachmentPlayback.Owner { .init(messageID: file.id.uuidString, local: true) }

    var body: some View {
        let phase = playback.owner == source ? playback.phase : .idle
        Button {
            if case .playing = phase { playback.toggle() } else { playback.open(source, title: file.name) { url } }
        } label: {
            VStack(alignment: .leading, spacing: 2) {
                Image(systemName: playback.owner == source && playback.playing ? "pause.circle" : "play.circle").font(.title2).frame(height: 28)
                Spacer(minLength: 0)
                Text(verbatim: clock(phase)).font(.footnote.weight(.medium)).monospacedDigit()
                Text(caption(phase)).font(.caption).foregroundStyle(FerryTheme.secondaryText).lineLimit(2)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading).contentShape(.rect)
        }
        .buttonStyle(.plain).disabled(!enabled)
        .accessibilityLabel("\(playback.owner == source && playback.playing ? "Pause" : "Play") \(file.name)")
        .task { length = try? await AVURLAsset(url: url).load(.duration).seconds }
        .onChange(of: enabled) { if !enabled { playback.stop(ifOwnedBy: source) } }
        .onDisappear { playback.stop(ifOwnedBy: source) }
    }

    private func clock(_ phase: AttachmentPlayback.Phase) -> String {
        if case .playing = phase, playback.elapsed > 0, !playback.ended { return AttachmentPlayback.clock(playback.elapsed) }
        return length.map(AttachmentPlayback.clock) ?? "–:––"
    }

    private func caption(_ phase: AttachmentPlayback.Phase) -> String {
        if case .failed = phase { "Can’t play. Tap to retry." } else { "Voice" }
    }
}

/// The picture a photo or video tile shows, decoded small and away from the main actor. A file that has none, or
/// that cannot be read, stays a named tile.
nonisolated private struct Poster: Sendable {
    let image: CGImage
    var length: String?

    @concurrent static func make(for file: SelectedFile, maxPixel: Int) async -> Poster? {
        let isImage = file.mediaType.hasPrefix("image/")
        guard isImage || file.mediaType.hasPrefix("video/") else { return nil }
        if isImage, case .pasted(let data) = file.contents { return ImageSample.thumbnail(data, maxPixel: maxPixel).map { Poster(image: $0) } }
        guard let url = file.localURL else { return nil }
        let scoped = url.startAccessingSecurityScopedResource()
        // The entry owns the private copy: removing its tile meanwhile must not delete the file being read.
        defer { withExtendedLifetime(file) { if scoped { url.stopAccessingSecurityScopedResource() } } }
        if isImage { return ImageSample.thumbnail(url, maxPixel: maxPixel).map { Poster(image: $0) } }
        let asset = AVURLAsset(url: url), frames = AVAssetImageGenerator(asset: asset)
        frames.appliesPreferredTrackTransform = true
        frames.maximumSize = CGSize(width: maxPixel, height: maxPixel)
        guard let frame = try? await frames.image(at: .zero).image else { return nil }
        let seconds = try? await asset.load(.duration).seconds
        return Poster(image: frame, length: seconds.map(AttachmentPlayback.clock))
    }
}

nonisolated private extension SelectedFile {
    /// Where the bytes are on disk; the file itself keeps a private copy alive.
    var localURL: URL? {
        if case .dropped(let copy) = contents { copy.url } else { url }
    }
}
