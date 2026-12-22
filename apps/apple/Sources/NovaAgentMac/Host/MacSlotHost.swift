import Foundation
import NovaCore

/// Minimal `SlotHost` for Task 3; Task 4 fills in model path resolution, memory gating, and unload timer.
final class MacSlotHost: SlotHost, @unchecked Sendable {
    private let lock = NSLock()
    private weak var slot: ModelSlot?
    private var stateHandler: (@Sendable (SlotState) -> Void)?

    func attach(slot: ModelSlot, onState: @escaping @Sendable (SlotState) -> Void) {
        lock.lock()
        self.slot = slot
        self.stateHandler = onState
        lock.unlock()
    }

    func modelFile() throws -> String? {
        nil
    }

    func gate(path: String, vision: Bool) throws {}

    func onLoaded(path: String, vision: Bool) {}

    func afterFirstReply(path: String, vision: Bool) {}

    func onStateChanged(state: SlotState) {
        lock.lock()
        let handler = stateHandler
        lock.unlock()
        handler?(state)
    }

    func onSwitchingChanged(switching: UInt32) {}

    func scheduleUnload(delayMs: UInt64, token: UInt64) {}

    func cancelUnload() {}

    func setParked(parked: Bool) {}
}
