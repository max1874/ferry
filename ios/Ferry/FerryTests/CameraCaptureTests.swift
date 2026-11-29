import AVFoundation
import ImageIO
import UIKit
import UniformTypeIdentifiers
import XCTest
@testable import Ferry

extension FerryTests {
    private func connectedCamera() async -> (AppModel, TestCameraAccess, ComposerUploadService) {
        let access = TestCameraAccess(), service = ComposerUploadService()
        let model = AppModel(client: service, credentials: MemoryCredentials(), defaults: UserDefaults(suiteName: UUID().uuidString)!,
                             camera: CameraCapture(access: access))
        await model.connect()
        return (model, access, service)
    }

    func testCameraPhotoKeepsPixelsOrientationAndDraftUntilExplicitSend() async throws {
        let (model, access, service) = await connectedCamera(); defer { model.setActive(false) }
        model.queueTextFile("queued first"); model.draft = "unsent"
        let first = try XCTUnwrap(model.selectedFile?.name)
        XCTAssertTrue(access.requests.isEmpty)
        let request = try access.open(.photo, in: model)
        XCTAssertEqual(access.requests, [.video]) // Never ask for microphone access for photos.
        model.camera.composerDisappeared() // Our own full-screen picker covered the timeline.
        XCTAssertEqual(model.camera.picker, request)
        await model.send(); XCTAssertTrue(service.uploads.isEmpty)
        let format = UIGraphicsImageRendererFormat(); format.scale = 1
        let image = UIGraphicsImageRenderer(size: CGSize(width: 1024, height: 768), format: format).image { ctx in
            UIColor.orange.setFill(); ctx.fill(CGRect(x: 0, y: 0, width: 1024, height: 768))
        }
        let full = UIImage(cgImage: try XCTUnwrap(image.cgImage), scale: 2, orientation: .right)
        let info: [UIImagePickerController.InfoKey: Any] = [.mediaType: UTType.image.identifier, .originalImage: full]
        model.camera.receive(info, for: request, in: model)
        let coordinator = SystemCameraPicker(request: request, model: model).makeCoordinator()
        SystemCameraPicker.dismantleUIViewController(UIViewController(), coordinator: coordinator) // Must not cancel accepted media.
        model.camera.receive(info, for: request, in: model)
        await waitUntil { !model.camera.busy }
        let fileURL = try XCTUnwrap(model.files.last?.url)
        XCTAssertEqual(model.files.count, 2); XCTAssertEqual(model.files.last?.mediaType, "image/jpeg")
        let source = try XCTUnwrap(CGImageSourceCreateWithURL(fileURL as CFURL, nil))
        let props = try XCTUnwrap(CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any])
        XCTAssertEqual(props[kCGImagePropertyPixelWidth] as? Int, 1024)
        XCTAssertEqual(props[kCGImagePropertyPixelHeight] as? Int, 768)
        XCTAssertEqual(props[kCGImagePropertyOrientation] as? UInt32, CGImagePropertyOrientation.right.rawValue)
        XCTAssertTrue(service.uploads.isEmpty); XCTAssertEqual(model.draft, "unsent")
        await model.send()
        XCTAssertEqual(service.uploads, [first, fileURL.lastPathComponent]); XCTAssertTrue(model.files.isEmpty)
        XCTAssertEqual(model.draft, "unsent"); XCTAssertFalse(FileManager.default.fileExists(atPath: fileURL.path))
    }

    /// A sideways photo keeps its pixels and EXIF orientation in the file; every preview (inline row, batch tile,
    /// gallery) is decoded through ImageSample, which must apply that orientation so the photo shows upright.
    func testPreviewDecodeAppliesExifOrientationWithoutTouchingTheFile() async throws {
        let format = UIGraphicsImageRendererFormat(); format.scale = 1
        let landscape = UIGraphicsImageRenderer(size: CGSize(width: 1024, height: 768), format: format).image { ctx in
            UIColor.orange.setFill(); ctx.fill(CGRect(x: 0, y: 0, width: 1024, height: 768))
        }
        let data = NSMutableData()
        let writer = try XCTUnwrap(CGImageDestinationCreateWithData(data as CFMutableData, UTType.jpeg.identifier as CFString, 1, nil))
        let tag: [CFString: Any] = [kCGImagePropertyOrientation: CGImagePropertyOrientation.right.rawValue]
        CGImageDestinationAddImage(writer, try XCTUnwrap(landscape.cgImage), tag as CFDictionary)
        XCTAssertTrue(CGImageDestinationFinalize(writer))
        let file = data as Data
        let inline = try XCTUnwrap(ImageSample.decode(file, maxPixel: 1600)?.cgImage)
        XCTAssertEqual(inline.width, 768); XCTAssertEqual(inline.height, 1024)
        let decoded = await ImageSample.decodeInBackground(file, maxPixel: 1600)
        let background = try XCTUnwrap(decoded)
        XCTAssertEqual(background.width, 768); XCTAssertEqual(background.height, 1024)
        // The stored original is untouched: landscape pixels plus the orientation tag.
        let source = try XCTUnwrap(CGImageSourceCreateWithData(file as CFData, nil))
        let props = try XCTUnwrap(CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any])
        XCTAssertEqual(props[kCGImagePropertyPixelWidth] as? Int, 1024)
        XCTAssertEqual(props[kCGImagePropertyOrientation] as? UInt32, CGImagePropertyOrientation.right.rawValue)
    }

    func testCameraVideoSurvivesPickerRemovingItsURLBeforeCopy() async throws {
        let (model, access, service) = await connectedCamera(); defer { model.setActive(false) }
        let request = try access.open(.video, in: model)
        XCTAssertEqual(access.requests, [.video, .audio])
        let source = try TransferFile(name: "picker.MOV"), bytes = Data(repeating: 0x3e, count: 320_123)
        try bytes.write(to: source.url)
        let coordinator = SystemCameraPicker(request: request, model: model).makeCoordinator()
        coordinator.imagePickerController(UIImagePickerController(), didFinishPickingMediaWithInfo: [.mediaType: UTType.movie.identifier, .mediaURL: source.url])
        XCTAssertEqual(model.camera.phase, .preparing)
        try FileManager.default.removeItem(at: source.url) // Before the main-actor task can start.
        await waitUntil { !model.camera.busy }
        let url = try XCTUnwrap(model.selectedFile?.url)
        XCTAssertNotEqual(url, source.url); XCTAssertEqual(url.pathExtension, "mov")
        XCTAssertEqual(model.selectedFile?.mediaType, "video/quicktime"); XCTAssertEqual(try Data(contentsOf: url), bytes)
        model.clearSelectedFile(); XCTAssertFalse(FileManager.default.fileExists(atPath: url.path)); XCTAssertTrue(service.uploads.isEmpty)
    }

    func testBackgroundCancelsAcceptedMovieBeforeWorkerCanPublish() async throws {
        let (model, access, service) = await connectedCamera(); defer { model.setActive(false) }
        model.queueTextFile("keep"); let original = model.files
        let request = try access.open(.video, in: model), source = try TransferFile(name: "camera.mp4")
        defer { withExtendedLifetime(source) {} }
        try Data([1, 2, 3]).write(to: source.url)
        model.camera.receive([.mediaType: UTType.movie.identifier, .mediaURL: source.url], for: request, in: model)
        let work = try XCTUnwrap(model.camera.work)
        model.enterBackground(); model.setActive(true)
        let next = try access.open(.photo, in: model)
        await work.value
        XCTAssertTrue(work.isCancelled); XCTAssertEqual(model.camera.picker, next)
        XCTAssertEqual(model.files, original); XCTAssertTrue(service.uploads.isEmpty)
        SystemCameraPicker.dismantleUIViewController(UIViewController(), coordinator: SystemCameraPicker(request: next, model: model).makeCoordinator())
        XCTAssertFalse(model.camera.busy)
    }

    func testCameraUnavailableDenialsAndCoveredPermissionNeverTriggerFallback() async throws {
        let (model, access, service) = await connectedCamera(); defer { model.setActive(false) }
        var visible = true
        func ask() { model.camera.begin(.video, in: model) { visible } }
        access.hasCamera = false; ask(); XCTAssertTrue(access.requests.isEmpty); XCTAssertFalse(model.camera.busy)
        XCTAssertTrue(model.sendError?.contains("Attach file") == true)
        access.hasCamera = true; ask(); access.reply?(false)
        XCTAssertEqual(access.requests, [.video]); XCTAssertTrue(model.sendError?.contains("Settings") == true)
        ask(); visible = false; access.reply?(true); XCTAssertFalse(model.camera.busy)
        XCTAssertEqual(access.requests, [.video, .video])
        visible = true; ask(); model.setActive(false); access.reply?(true)
        XCTAssertEqual(model.camera.phase, .needsMicrophone); XCTAssertEqual(access.requests.last, .video)
        model.setActive(true); XCTAssertEqual(access.requests.last, .audio)
        access.reply?(false); XCTAssertNil(model.camera.picker); XCTAssertTrue(model.sendError?.contains("Microphone") == true)
        ask(); let late = try XCTUnwrap(access.reply); model.camera.composerDisappeared(); late(true)
        XCTAssertEqual(access.requests.last, .video); XCTAssertFalse(model.camera.busy); XCTAssertTrue(service.uploads.isEmpty)
    }

    func testCameraLockResetAndOldPickerCannotDriveNextAttempt() async throws {
        let (model, access, service) = await connectedCamera(); defer { model.setActive(false) }
        try await model.localLock.configure(current: "", replacement: "local")
        model.draft = "keep"; model.queueTextFile("keep too"); let queued = model.files
        let first = try access.open(.photo, in: model)
        model.enterBackground(); model.setActive(true); XCTAssertTrue(model.localLock.locked)
        model.camera.receive([:], for: first, in: model)
        model.camera.begin(.video, in: model) { true }; XCTAssertEqual(access.requests, [.video])
        XCTAssertEqual(model.files, queued); XCTAssertEqual(model.draft, "keep")
        try await model.localLock.unlock("local")
        model.camera.begin(.video, in: model) { true }; let late = try XCTUnwrap(access.reply)
        model.disconnect(); await model.connect(); let current = try access.open(.photo, in: model)
        late(true); model.camera.dismiss(first); model.camera.receive([:], for: first, in: model)
        XCTAssertEqual(model.camera.picker, current); XCTAssertEqual(access.requests, [.video, .video, .video])
        model.camera.dismiss(current); XCTAssertFalse(model.camera.busy); XCTAssertTrue(service.uploads.isEmpty)
    }

    func testCameraRejectsDirectoriesOversizeAndFullQueueWithoutDeletingSource() async throws {
        let (model, access, service) = await connectedCamera(); defer { model.setActive(false) }
        let fm = FileManager.default, source = try TransferFile(name: "not-a-file.mov")
        defer { withExtendedLifetime(source) {} }
        try fm.createDirectory(at: source.url, withIntermediateDirectories: false)
        let marker = source.url.appendingPathComponent("keep"); try Data([7]).write(to: marker)
        let bad: [UIImagePickerController.InfoKey: Any] = [.mediaType: UTType.movie.identifier, .mediaURL: source.url]
        let old = try access.open(.video, in: model); model.camera.receive(bad, for: old, in: model)
        model.camera.receive(bad, for: old, in: model) // Stale callback must not touch this path either.
        XCTAssertEqual(try Data(contentsOf: marker), Data([7])); XCTAssertNotNil(model.sendError); XCTAssertFalse(model.camera.busy)
        let big = try TransferFile(name: "large.mp4"), output = try big.create()
        defer { withExtendedLifetime(big) {} }
        try output.truncate(atOffset: UInt64(TransferIO.fileLimit) + 1); try output.close() // sparse; never read the contents
        let request = try access.open(.video, in: model)
        model.camera.receive([.mediaType: UTType.movie.identifier, .mediaURL: big.url], for: request, in: model)
        await waitUntil { !model.camera.busy }
        XCTAssertEqual(model.sendError, TransferIO.tooLarge.localizedDescription); XCTAssertTrue(model.files.isEmpty)
        let filling = try access.open(.photo, in: model)
        for _ in 0..<TransferIO.queueLimit { model.queueTextFile("keep") }
        let full = model.files, permissions = access.requests
        model.camera.receive([:], for: filling, in: model); model.camera.begin(.photo, in: model) { true }
        XCTAssertFalse(model.camera.busy); XCTAssertEqual(access.requests, permissions); XCTAssertEqual(model.files, full)
        XCTAssertTrue(service.uploads.isEmpty)
    }
}

@MainActor private final class TestCameraAccess: CameraAccess {
    var hasCamera = true, requests: [AVMediaType] = []
    var reply: (@MainActor @Sendable (Bool) -> Void)?
    func available(_ kind: CameraKind) -> Bool { hasCamera }
    func request(_ media: AVMediaType, reply: @escaping @MainActor @Sendable (Bool) -> Void) { requests.append(media); self.reply = reply }
    func open(_ kind: CameraKind, in model: AppModel) throws -> CameraRequest {
        model.camera.begin(kind, in: model) { true }; reply?(true)
        if kind == .video { reply?(true) }
        return try XCTUnwrap(model.camera.picker)
    }
}
