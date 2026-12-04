import AVFoundation
import Foundation
import Observation
import UIKit
import UniformTypeIdentifiers

nonisolated enum CameraKind: Sendable {
    case photo, video
    var type: UTType { self == .photo ? .image : .movie }
}

nonisolated struct CameraRequest: Identifiable, Equatable, Sendable {
    let id = UUID()
    let session: UUID
    let kind: CameraKind
}

@MainActor protocol CameraAccess {
    func available(_ kind: CameraKind) -> Bool
    func request(_ media: AVMediaType, reply: @escaping @MainActor @Sendable (Bool) -> Void)
}

struct SystemCamera: CameraAccess {
    static let unavailable = TransferIssue("This camera mode is unavailable. Use Attach file, then Photos or Files.")

    static func device(_ kind: CameraKind) -> UIImagePickerController.CameraDevice? {
        guard UIImagePickerController.isSourceTypeAvailable(.camera),
              UIImagePickerController.availableMediaTypes(for: .camera)?.contains(kind.type.identifier) == true else { return nil }
        let mode: UIImagePickerController.CameraCaptureMode = kind == .photo ? .photo : .video
        return [.rear, .front].first { device in
            UIImagePickerController.isCameraDeviceAvailable(device) &&
                UIImagePickerController.availableCaptureModes(for: device)?.contains(NSNumber(value: mode.rawValue)) == true
        }
    }

    func available(_ kind: CameraKind) -> Bool { Self.device(kind) != nil }

    func request(_ media: AVMediaType, reply: @escaping @MainActor @Sendable (Bool) -> Void) {
        switch AVCaptureDevice.authorizationStatus(for: media) {
        case .authorized: reply(true)
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: media) { @Sendable allowed in Task { @MainActor in reply(allowed) } }
        default: reply(false)
        }
    }
}

@MainActor @Observable final class CameraCapture {
    enum Phase { case idle, askingCamera, needsMicrophone, askingMicrophone, authorized, picking, preparing }
    private(set) var phase = Phase.idle
    private var attempt: CameraRequest?
    private let access: any CameraAccess
    private var presented: (() -> Bool)?
    private(set) var work: Task<Void, Never>?
    var busy: Bool { phase != .idle }
    var picker: CameraRequest? { phase == .picking ? attempt : nil }

    init(access: any CameraAccess = SystemCamera()) { self.access = access }

    func begin(_ kind: CameraKind, in model: AppModel, whilePresented: @escaping () -> Bool) {
        guard !busy, whilePresented(), model.timelineBefore != nil, !model.isSending, !model.voice.busy, model.canQueue(1) else { return }
        guard access.available(kind) else { model.fileImportFailed(SystemCamera.unavailable); return }
        model.playback.stop()
        let request = CameraRequest(session: model.sessionID, kind: kind)
        attempt = request; presented = whilePresented
        ask(.video, request, model) // AVFoundation calls camera permission “video”, even for stills.
    }

    private func valid(_ request: CameraRequest, _ model: AppModel) -> Bool {
        request.session == model.sessionID && presented?() == true && !model.localLock.locked &&
            !model.voice.busy && !model.isSending
    }

    private func ask(_ media: AVMediaType, _ request: CameraRequest, _ model: AppModel) {
        let asking: Phase = media == .video ? .askingCamera : .askingMicrophone
        phase = asking
        access.request(media) { [weak self, weak model] allowed in
            guard let self, let model, self.attempt == request, self.phase == asking else { return }
            guard valid(request, model) else { cancel(); return }
            guard allowed else {
                cancel()
                let purpose = media == .video ? "Camera access to take photos or record videos" : "Microphone access to record video with sound"
                model.fileImportFailed(TransferIssue("Allow \(purpose) in Settings → Apps → FerryDrop, or use Attach file.")); return
            }
            phase = media == .video && request.kind == .video ? .needsMicrophone : .authorized
            advance(in: model)
        }
    }

    // A permission prompt can make Ferry inactive. Don't present the picker or
    // ask for the next permission until active; background revokes the attempt.
    func advance(in model: AppModel) {
        guard model.isActive, let request = attempt, phase == .needsMicrophone || phase == .authorized else { return }
        guard valid(request, model), model.canQueue(1) else { cancel(); return }
        guard access.available(request.kind) else { cancel(); model.fileImportFailed(SystemCamera.unavailable); return }
        if phase == .needsMicrophone { ask(.audio, request, model) } else { phase = .picking }
    }

    // Our own fullScreenCover can send onDisappear to TimelineView. The
    // matching picker delegate/teardown now owns dismissal. Session, lock,
    // other covers and scene changes can still revoke the attempt.
    func composerDisappeared() { if picker == nil { cancel() } }

    func dismiss(_ request: CameraRequest) { if picker == request { cancel() } }

    func receive(_ info: [UIImagePickerController.InfoKey: Any], for request: CameraRequest, in model: AppModel) {
        // UIKit owns its temporary movie URL. Open the regular file inside the
        // delegate callback, never unlink the supplied path. Only TransferFile
        // directories created by Ferry are ours to clean up.
        guard picker == request else { return }
        guard valid(request, model), model.canQueue(1) else { cancel(); return }
        do {
            let media = try CameraMedia(info, kind: request.kind), limit = model.maxFileBytes
            phase = .preparing // Dismiss the picker. Ignore duplicate delegate callbacks.
            work = Task {
                do {
                    let file = try await media.snapshot(id: request.id, limit: limit)
                    guard attempt == request else { return }
                    guard valid(request, model), model.canQueue(1) else { cancel(); return }
                    cancel()
                    do { try model.queueSnapshot(file) } catch { model.fileImportFailed(error) } // The limit changed meanwhile.
                } catch {
                    guard attempt == request else { return }
                    if valid(request, model), model.isActive { model.fileImportFailed(error) }
                    cancel()
                }
            }
        } catch { cancel(); model.fileImportFailed(error) }
    }

    func cancel() {
        work?.cancel(); work = nil; presented = nil; attempt = nil; phase = .idle
    }
}
