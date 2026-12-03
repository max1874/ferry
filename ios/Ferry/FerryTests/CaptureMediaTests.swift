import AVFoundation
import ImageIO
import UIKit
import UniformTypeIdentifiers
import XCTest
@testable import Ferry

@MainActor final class CaptureMediaTests: XCTestCase {
    func testVideoSnapshotKeepsOriginalBytesAfterPickerURLDisappears() async throws {
        let source = try TransferFile(name: "picker.MOV"), bytes = Data(repeating: 0x3e, count: 320_123)
        try bytes.write(to: source.url)
        let media = try CameraMedia([.mediaType: UTType.movie.identifier, .mediaURL: source.url], kind: .video)
        try FileManager.default.removeItem(at: source.url)
        let queued = try await media.snapshot(id: UUID(), limit: Int64(bytes.count))
        let url = try XCTUnwrap(queued.url)
        XCTAssertEqual(try Data(contentsOf: url), bytes)
        XCTAssertEqual(queued.mediaType, "video/quicktime")
        XCTAssertEqual(url.pathExtension, "mov")
        XCTAssertNil(queued.voicePreviewURL)
    }

    func testPhotoSnapshotKeepsFullPixelsAndOrientation() async throws {
        let format = UIGraphicsImageRendererFormat(); format.scale = 1
        let pixels = UIGraphicsImageRenderer(size: CGSize(width: 1024, height: 768), format: format).image { context in
            UIColor.orange.setFill(); context.fill(CGRect(x: 0, y: 0, width: 1024, height: 768))
        }
        let image = UIImage(cgImage: try XCTUnwrap(pixels.cgImage), scale: 2, orientation: .right)
        let media = try CameraMedia([.mediaType: UTType.image.identifier, .originalImage: image], kind: .photo)
        let queued = try await media.snapshot(id: UUID(), limit: 8 << 20)
        let url = try XCTUnwrap(queued.url)
        let source = try XCTUnwrap(CGImageSourceCreateWithURL(url as CFURL, nil))
        let properties = try XCTUnwrap(CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any])
        XCTAssertEqual(properties[kCGImagePropertyPixelWidth] as? Int, 1024)
        XCTAssertEqual(properties[kCGImagePropertyPixelHeight] as? Int, 768)
        XCTAssertEqual(properties[kCGImagePropertyOrientation] as? UInt32, CGImagePropertyOrientation.right.rawValue)
    }

    func testWrongCameraRepresentationIsNeverQueued() {
        XCTAssertThrowsError(try CameraMedia([.mediaType: UTType.movie.identifier], kind: .photo))
        XCTAssertThrowsError(try CameraMedia([.mediaType: UTType.image.identifier], kind: .photo))
        XCTAssertThrowsError(try CameraMedia([.mediaType: UTType.movie.identifier, .mediaURL: URL(string: "https://example.test/video.mov")!], kind: .video))
    }
}
