import XCTest
@testable import Ferry

@MainActor
final class MessageImageBubbleTests: XCTestCase {
    func testSizePreservesOrdinaryPhotosAndBoundsExtremeAspects() {
        let cases: [(CGFloat, CGFloat, CGFloat, CGFloat)] = [
            (601, 1307, 260, 346.67), (1088, 722, 260, 172.54),
            (2048, 102, 260, 130), (100, 80, 120, 96), (16, 16, 120, 120), (100, 0, 0, 0),
        ]
        for (width, height, expectedWidth, expectedHeight) in cases {
            let size = MessageBubble.imageSize(pixelWidth: width, pixelHeight: height)
            XCTAssertEqual(size.width, expectedWidth)
            XCTAssertEqual(size.height, expectedHeight, accuracy: 0.01)
        }
    }
}

@MainActor
final class ImagePreviewCacheTests: XCTestCase {
    private func id(_ n: Int) -> String { String(format: "%032x", n) }
    private let scope = ImagePreviewDisk.scope(origin: "http://ferry.local", token: "fixture-one")
    private let bytes = Data([1, 2, 3])
    private func directory() throws -> URL {
        let url = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        return url
    }

    func testPruneDiscardsVersionOneAndNextReadRefetches() async throws {
        let root = try directory()
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = ImagePreviewDisk(directory: root)
        try await disk.write(scope, id(1), data: bytes, expires: Date().addingTimeInterval(120))
        let file = root.appending(path: scope + "_" + id(1) + ".preview")
        var entry = try Data(contentsOf: file)
        XCTAssertEqual(entry.prefix(4), Data([0, 0, 0, 2]))
        entry[3] = 1
        try entry.write(to: file)
        try await disk.prune()
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
        let fresh = try await ImagePreviewCache(disk: disk).load(scope: scope, id: id(1), validate: { Set($0) }) {
            ImagePreviewDownload(data: Data([4]), expires: Date().addingTimeInterval(120), canPersist: true)
        }
        XCTAssertEqual(fresh, Data([4]))
    }

    func testUnmarkedThumbnailIsReturnedButOnlyItsMarkedReplacementPersists() async throws {
        let root = try directory()
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = ImagePreviewDisk(directory: root)
        let cache = ImagePreviewCache(disk: disk)
        let expires = Date().addingTimeInterval(120)
        let old = try await cache.load(scope: scope, id: id(1), validate: { Set($0) }) {
            ImagePreviewDownload(data: self.bytes, expires: expires, canPersist: false)
        }
        XCTAssertEqual(old, bytes)
        let beforeUpgrade = try await disk.read(scope, id(1))
        XCTAssertNil(beforeUpgrade)
        let fresh = try await cache.load(scope: scope, id: id(1), validate: { Set($0) }) {
            ImagePreviewDownload(data: Data([4]), expires: expires, canPersist: true)
        }
        XCTAssertEqual(fresh, Data([4]))
        let afterUpgrade = try await disk.read(scope, id(1))
        XCTAssertEqual(afterUpgrade, fresh)
    }

    func testRestartRevalidatesBeforeReusingBytesAndOfflineDeletionPurgesThem() async throws {
        let root = try directory()
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = ImagePreviewDisk(directory: root)
        let first = ImagePreviewCache(disk: disk)
        var fetched = 0
        _ = try await first.load(scope: scope, id: id(1), validate: { Set($0) }) {
            fetched += 1
            return ImagePreviewDownload(data: self.bytes, expires: Date().addingTimeInterval(120), canPersist: true)
        }
        let second = ImagePreviewCache(disk: ImagePreviewDisk(directory: root))
        var validated: [String] = []
        let cached = try await second.load(scope: scope, id: id(1), validate: { validated = $0; return Set($0) }) {
            XCTFail("A validated preview must not be downloaded again.")
            throw FerryClient.ClientError.invalidResponse
        }
        XCTAssertEqual(cached, bytes)
        XCTAssertEqual(validated, [id(1)])
        XCTAssertEqual(fetched, 1)
        second.pause()
        let deleted = try await second.reconcile(scope: scope, ids: [], force: true) { _ in [] }
        XCTAssertEqual(deleted, [id(1)])
        let stored = try await disk.read(scope, id(1))
        XCTAssertNil(stored)
    }

    func testValidationFailureKeepsBytesUnavailableUntilAConfirmedReconnect() async throws {
        let root = try directory()
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = ImagePreviewDisk(directory: root)
        try await disk.write(scope, id(1), data: bytes, expires: Date().addingTimeInterval(120))
        let cache = ImagePreviewCache(disk: disk)
        do {
            _ = try await cache.load(scope: scope, id: id(1), validate: { _ in throw URLError(.notConnectedToInternet) }) {
                XCTFail("A failed validation cannot authorize another request.")
                throw FerryClient.ClientError.invalidResponse
            }
            XCTFail("Unvalidated persisted bytes must not be exposed.")
        } catch { XCTAssertEqual((error as? URLError)?.code, .notConnectedToInternet) }
        let result = try await cache.load(scope: scope, id: id(1), validate: { Set($0) }) {
            XCTFail("Reconnection can reuse the validated bytes."); throw FerryClient.ClientError.invalidResponse
        }
        XCTAssertEqual(result, bytes)
    }

    func testLateFetchCannotResurrectADeletedEntry() async throws {
        let root = try directory()
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = ImagePreviewDisk(directory: root)
        let cache = ImagePreviewCache(disk: disk)
        var waiter: CheckedContinuation<ImagePreviewDownload, Never>?
        let operation = Task {
            try await cache.load(scope: scope, id: id(1), validate: { Set($0) }) {
                await withCheckedContinuation { waiter = $0 }
            }
        }
        while waiter == nil { await Task.yield() }
        var reconciled = false
        let reconciliation = Task {
            _ = try await cache.reconcile(scope: scope, ids: [], force: true) { Set($0) }
            reconciled = true
        }
        let clock = ContinuousClock()
        let deadline = clock.now.advanced(by: .seconds(1))
        while !reconciled, clock.now < deadline { try? await Task.sleep(for: .milliseconds(10)) }
        XCTAssertTrue(reconciled, "Reconciliation must run while the thumbnail response is held.")
        cache.forget(scope: scope, id: id(1))
        waiter?.resume(returning: ImagePreviewDownload(data: bytes, expires: Date().addingTimeInterval(120), canPersist: true))
        try await reconciliation.value
        do { _ = try await operation.value; XCTFail("A deletion retires an older response.") }
        catch { XCTAssertTrue(error is CancellationError) }
        let result = try await disk.read(scope, id(1))
        XCTAssertNil(result)
    }

    func testFixedExpiryAndMemoryInvalidationDoNotSlideWhenThePreviewIsRead() async throws {
        let root = try directory()
        defer { try? FileManager.default.removeItem(at: root) }
        let clock = ImagePreviewTestClock()
        let disk = ImagePreviewDisk(directory: root, now: { clock.now })
        let cache = ImagePreviewCache(disk: disk)
        _ = try await cache.load(scope: scope, id: id(1), validate: { Set($0) }) {
            ImagePreviewDownload(data: self.bytes, expires: clock.now.addingTimeInterval(ImagePreviewDisk.maximumAge), canPersist: true)
        }
        clock.advance(ImagePreviewDisk.maximumAge / 2)
        let halfway = try await disk.read(scope, id(1))
        XCTAssertEqual(halfway, bytes)
        clock.advance(ImagePreviewDisk.maximumAge / 2)
        let expired = try await cache.reconcile(scope: scope, ids: [id(1)], force: true) { Set($0) }
        XCTAssertEqual(expired, [id(1)], "Even a still-rendered decoded image reaches its fixed expiry.")
        let result = try await disk.read(scope, id(1))
        XCTAssertNil(result)
    }

    func testDecodedImageStillValidatesAfterItsDiskEntryWasEvicted() async throws {
        let root = try directory()
        defer { try? FileManager.default.removeItem(at: root) }
        let clock = ImagePreviewTestClock()
        let disk = ImagePreviewDisk(directory: root, now: { clock.now }, entryBudget: 1)
        let cache = ImagePreviewCache(disk: disk)
        _ = try await cache.load(scope: scope, id: id(1), validate: { Set($0) }) {
            ImagePreviewDownload(data: self.bytes, expires: clock.now.addingTimeInterval(120), canPersist: true)
        }
        clock.advance(1)
        _ = try await cache.load(scope: scope, id: id(2), validate: { Set($0) }) {
            ImagePreviewDownload(data: self.bytes, expires: clock.now.addingTimeInterval(120), canPersist: true)
        }
        let evicted = try await disk.read(scope, id(1))
        XCTAssertNil(evicted)
        var requested: Set<String> = []
        let deleted = try await cache.reconcile(scope: scope, ids: [id(1)], force: true) {
            requested = Set($0); return [self.id(2)]
        }
        XCTAssertEqual(requested, [id(1), id(2)])
        XCTAssertEqual(deleted, [id(1)])
    }

    func testCapacityIsSharedAcrossPrivateServerAndCredentialNamespaces() async throws {
        let root = try directory()
        defer { try? FileManager.default.removeItem(at: root) }
        let clock = ImagePreviewTestClock()
        let disk = ImagePreviewDisk(directory: root, now: { clock.now }, byteBudget: 80, entryBudget: 2)
        let other = ImagePreviewDisk.scope(origin: "http://ferry.local", token: "fixture-two")
        XCTAssertNotEqual(scope, other)
        try await disk.write(scope, id(1), data: bytes, expires: clock.now.addingTimeInterval(120))
        clock.advance(1)
        try await disk.write(other, id(1), data: bytes, expires: clock.now.addingTimeInterval(120))
        clock.advance(1)
        try await disk.write(scope, id(2), data: bytes, expires: clock.now.addingTimeInterval(120))
        let files = try FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: [.fileSizeKey])
        XCTAssertLessThanOrEqual(files.count, 2)
        let total = try files.reduce(0) { try $0 + $1.resourceValues(forKeys: [.fileSizeKey]).fileSize! }
        XCTAssertLessThanOrEqual(total, 80)
        XCTAssertTrue(files.allSatisfy { !$0.lastPathComponent.contains("fixture") })
    }
}

private nonisolated final class ImagePreviewTestClock: @unchecked Sendable {
    private let lock = NSLock()
    private var value = Date(timeIntervalSince1970: 1_000_000)
    var now: Date { lock.withLock { value } }
    func advance(_ interval: TimeInterval) { lock.withLock { value = value.addingTimeInterval(interval) } }
}
