import Observation
import Photos
import SwiftUI
import UniformTypeIdentifiers

/// Adds an original to Photos from its Save control. Access is add-only: Ferry never reads the library.
@MainActor @Observable final class PhotoSave {
    enum Phase: Equatable {
        /// `adding`: Photos has the file, so it can no longer be stopped.
        case saving, adding, saved, denied, failed(String)
        var isProblem: Bool { label == nil }
        /// What the Save control says meanwhile; nil when it offers to save again.
        var label: String? {
            switch self {
            case .saving: "Cancel saving"
            case .adding: "Saving to Photos"
            case .saved: "Saved to Photos"
            case .denied, .failed: nil
            }
        }
    }

    /// By message, so a save goes on while the viewer moves to the next photo.
    private(set) var phases: [String: Phase] = [:]
    private var jobs: [String: Task<Void, Never>] = [:]

    /// Starts a save, or stops the one running.
    func toggle(_ message: MessagePayload, model: AppModel) {
        let id = message.id, phase = phases[id]
        guard let file = message.file, phase != .saved, phase != .adding else { return }
        jobs[id]?.cancel()
        if phase == .saving { phases[id] = nil; jobs[id] = nil; return }
        phases[id] = .saving
        jobs[id] = Task {
            let result = await save(message, file: file, model: model)
            guard !Task.isCancelled else { return }
            phases[id] = result
            // Stays until the next save, so it is still there on return.
            guard result != Self.interrupted else { return }
            try? await Task.sleep(for: .seconds(result == .saved ? 1.6 : 6))
            guard !Task.isCancelled else { return }
            phases[id] = nil; jobs[id] = nil
        }
    }

    private static let interrupted = Phase.failed("Saving stopped when you left Ferry. Save again.")

    func reset() { jobs.values.forEach { $0.cancel() }; jobs = [:]; phases = [:] }

    private func save(_ message: MessagePayload, file: FileInfo, model: AppModel) async -> Phase {
        var access = PHPhotoLibrary.authorizationStatus(for: .addOnly)
        if access == .denied || access == .restricted { return .denied }
        // Before the first prompt, which makes the app inactive and would stop the download.
        guard let original = await model.fileDownload(for: message) else {
            return model.isActive ? .failed("Could not download the photo. Try again.") : Self.interrupted
        }
        if access == .notDetermined { access = await PHPhotoLibrary.requestAuthorization(for: .addOnly) }
        guard access == .authorized || access == .limited else { return .denied }
        guard !Task.isCancelled else { return .saving }
        phases[message.id] = .adding
        do { try await Self.add(original, file: file); return .saved }
        catch { return .failed("Photos could not add this image. Save it to Files instead.") }
    }

    /// The file itself is added, so Photos keeps the original bytes and name.
    private nonisolated static func add(_ original: TransferFile, file: FileInfo) async throws {
        // The file is deleted with its owner, which Photos needs until it has finished.
        defer { withExtendedLifetime(original) {} }
        try await PHPhotoLibrary.shared().performChanges {
            let url = original.url, options = PHAssetResourceCreationOptions()
            options.originalFilename = file.name
            if UTType(filenameExtension: url.pathExtension)?.conforms(to: .image) != true { options.contentType = UTType(mimeType: file.mediaType) }
            PHAssetCreationRequest.forAsset().addResource(with: .photo, fileURL: url, options: options)
        }
    }
}

struct PhotoSaveNote: View {
    let phase: PhotoSave.Phase?
    @Environment(\.openURL) private var openURL

    var body: some View {
        Group {
            switch phase {
            case .saving, .adding: Text("Saving to Photos…")
            case .saved: Text("Saved to Photos")
            case .failed(let reason): Text(reason).foregroundStyle(FerryTheme.errorText)
            case .denied:
                Button("Allow Ferry to add photos in Settings") {
                    if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
                }
            case nil: EmptyView()
            }
        }
        .font(.caption).accessibilityIdentifier("photo-save-note")
    }
}
