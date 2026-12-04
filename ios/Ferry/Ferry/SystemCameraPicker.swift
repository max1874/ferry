import AVFoundation
import SwiftUI
import UIKit
import UniformTypeIdentifiers

// Full-screen, system-provided capture and retake UI. Exactly one mode is
// enabled: a photo request cannot switch to a mode that needs the microphone.
struct SystemCameraPicker: UIViewControllerRepresentable {
    let request: CameraRequest
    let model: AppModel

    func makeCoordinator() -> Coordinator { Coordinator(self) }
    func makeUIViewController(context: Context) -> UIViewController {
        guard model.camera.picker == request, model.isActive, !model.localLock.locked,
              let device = SystemCamera.device(request.kind) else {
            // Hardware can disappear between the explicit tap and presentation.
            Task { @MainActor in
                guard model.camera.picker == request else { return }
                model.camera.dismiss(request); model.fileImportFailed(SystemCamera.unavailable)
            }
            return UIViewController() // Never instantiate a library picker as fallback.
        }
        let picker = UIImagePickerController()
        picker.sourceType = .camera
        picker.mediaTypes = [request.kind.type.identifier]
        picker.cameraDevice = device
        picker.cameraCaptureMode = request.kind == .photo ? .photo : .video
        picker.allowsEditing = false
        if request.kind == .video {
            picker.videoQuality = .typeHigh
            picker.videoMaximumDuration = 600
            picker.videoExportPreset = AVAssetExportPresetPassthrough
        }
        picker.delegate = context.coordinator
        return picker
    }
    func updateUIViewController(_ controller: UIViewController, context: Context) {}

    static func dismantleUIViewController(_ controller: UIViewController, coordinator: Coordinator) {
        (controller as? UIImagePickerController)?.delegate = nil
        coordinator.cancel()
    }

    @MainActor final class Coordinator: NSObject, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
        let owner: SystemCameraPicker
        init(_ owner: SystemCameraPicker) { self.owner = owner }
        func cancel() { owner.model.camera.dismiss(owner.request) }
        func imagePickerControllerDidCancel(_ picker: UIImagePickerController) { cancel() }
        func imagePickerController(_ picker: UIImagePickerController, didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
            owner.model.camera.receive(info, for: owner.request, in: owner.model)
        }
    }
}
