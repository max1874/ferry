import XCTest
@testable import Ferry

@MainActor final class LocalLockTests: XCTestCase {
    func testPersistedLockNeedsThePasswordBeforeRemoval() async throws {
        let suite = "FerryLocalLockTests.\(UUID().uuidString)", defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let first = LocalLock(defaults: defaults)
        try await first.configure(current: "", replacement: "local password")
        let reopened = LocalLock(defaults: defaults)
        XCTAssertTrue(reopened.locked)
        do { try await reopened.unlock("wrong"); XCTFail("Expected refusal") } catch {}
        XCTAssertTrue(reopened.locked)
        try await reopened.unlock("local password")
        do { try await reopened.configure(current: "wrong", replacement: nil); XCTFail("Expected refusal") } catch {}
        XCTAssertTrue(reopened.enabled)
        try await reopened.configure(current: "local password", replacement: nil)
        XCTAssertFalse(LocalLock(defaults: defaults).enabled)
    }

    func testBackgroundRetiresAnUnlockAttempt() async throws {
        let suite = "FerryLocalLockTests.\(UUID().uuidString)", defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let lock = LocalLock(defaults: defaults)
        try await lock.configure(current: "", replacement: "local password")
        lock.close()
        let attempt = Task { try await lock.unlock("local password") }
        await Task.yield()
        lock.setActive(false)
        do { try await attempt.value; XCTFail("An inactive scene must not unlock") }
        catch { XCTAssertTrue(error is CancellationError) }
        XCTAssertTrue(lock.locked)
    }
}
