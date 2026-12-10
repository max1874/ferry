import XCTest
@testable import Ferry

@MainActor final class PreviewReadLaneTests: XCTestCase {
    func testExplicitSelectionsRunNextWithFIFOWithinPrioritiesAndNoOverlap() async throws {
        let lane = PreviewReadLane(), entered = ReadSignal(), gate = ReadSignal()
        var order: [String] = [], active = 0, maximumActive = 0
        func record(_ name: String) {
            active += 1; maximumActive = max(maximumActive, active); order.append(name)
        }
        let first = Task {
            try await lane.read {
                record("active"); entered.open(); await gate.wait(); active -= 1
            }
        }
        await entered.wait()
        let preview1 = await queued(lane) { record("preview-1"); await Task.yield(); active -= 1 }
        let selected1 = await queued(lane, priority: true) { record("selected-1"); await Task.yield(); active -= 1 }
        let preview2 = await queued(lane) { record("preview-2"); await Task.yield(); active -= 1 }
        let selected2 = await queued(lane, priority: true) { record("selected-2"); await Task.yield(); active -= 1 }
        XCTAssertEqual(order, ["active"])
        gate.open()
        try await first.value
        for task in [preview1, selected1, preview2, selected2] { try await task.value }
        XCTAssertEqual(order, ["active", "selected-1", "selected-2", "preview-1", "preview-2"])
        XCTAssertEqual(maximumActive, 1)
        XCTAssertEqual(active, 0)
    }

    func testCancellationBeforeGrantRemovesOnlyTheCancelledWaiter() async throws {
        let lane = PreviewReadLane(), entered = ReadSignal(), gate = ReadSignal()
        var order: [String] = []
        let first = Task {
            try await lane.read { order.append("active"); entered.open(); await gate.wait() }
        }
        await entered.wait()
        let cancelled = await queued(lane, priority: true) { order.append("cancelled") }
        let survivor = await queued(lane) { order.append("survivor") }
        cancelled.cancel()
        await assertCancelled(cancelled)
        XCTAssertEqual(order, ["active"], "Cancelling a waiter must not release the active owner.")
        gate.open()
        try await first.value
        try await survivor.value
        try await lane.read { order.append("reused") }
        XCTAssertEqual(order, ["active", "survivor", "reused"])
    }

    func testCancellationAtGrantTransfersTheSlotWithoutRunningTheCancelledOperation() async throws {
        let lane = PreviewReadLane(), entered = ReadSignal(), gate = ReadSignal()
        var order: [String] = []
        var cancelled: Task<Void, Error>?
        let first = Task {
            try await lane.read { order.append("active"); entered.open(); await gate.wait() }
            // read has granted the next turn. This same MainActor job cancels it before yielding;
            // the resumed waiter must check cancellation and pass its already-owned slot on.
            cancelled?.cancel()
        }
        await entered.wait()
        cancelled = await queued(lane, priority: true) { order.append("cancelled") }
        let survivor = await queued(lane) { order.append("survivor") }
        gate.open()
        try await first.value
        await assertCancelled(try XCTUnwrap(cancelled))
        try await survivor.value
        try await lane.read { order.append("reused") }
        XCTAssertEqual(order, ["active", "survivor", "reused"])
    }

    func testFailureTransfersTheSlotToQueuedAndLaterReaders() async throws {
        let lane = PreviewReadLane(), entered = ReadSignal(), gate = ReadSignal()
        var order: [String] = []
        let first = Task {
            do {
                try await lane.read { entered.open(); await gate.wait(); throw ReadFailure.fixture }
            } catch ReadFailure.fixture { order.append("failed") }
        }
        await entered.wait()
        let selected = await queued(lane, priority: true) { order.append("selected") }
        gate.open()
        try await first.value
        try await selected.value
        try await lane.read { order.append("reused") }
        XCTAssertEqual(order, ["failed", "selected", "reused"])
    }

    /// Same-actor calls enter read before the waiting test resumes, so admission order needs no sleeps.
    private func queued(_ lane: PreviewReadLane, priority: Bool = false,
                        operation: @escaping @MainActor () async throws -> Void) async -> Task<Void, Error> {
        let requested = ReadSignal()
        let task = Task {
            requested.open()
            try await lane.read(priority: priority, operation)
        }
        await requested.wait()
        return task
    }

    private func assertCancelled(_ task: Task<Void, Error>) async {
        do { try await task.value; XCTFail("A cancelled waiter must not run its operation.") }
        catch is CancellationError {}
        catch { XCTFail("Unexpected failure: \(error)") }
    }
}

@MainActor private final class ReadSignal {
    private var isOpen = false
    private var waiter: CheckedContinuation<Void, Never>?
    func wait() async {
        guard !isOpen else { return }
        await withCheckedContinuation { waiter = $0 }
    }
    func open() {
        isOpen = true
        waiter?.resume(); waiter = nil
    }
}

private enum ReadFailure: Error { case fixture }
