import Foundation

/// Sensoria SDK callbacks and slot changes are delivered on the main queue.
final class CentralBufferManager {
    private(set) var isRecording = false
    private(set) var recordingStartedAt: TimeInterval = .infinity
    private var streamingSlots = Set<Int>()
    private var dataBuffer: [String] = []

    private var qualityWarnings: [String] = []
    private var failedTrials = 0
    private var failedCalibrations = 0
    private var calibrationMetadata: [String: Any] = [:]

    @discardableResult
    func setRecording(_ enabled: Bool, failedTrials: Int = 0, failedCalibrations: Int = 0, qualityWarnings: [String] = [], calibrationMetadata: [String: Any] = [:]) -> Bool {
        // AppDelegate validates the offset-only warning against the connected
        // handlers; other warnings require the explicit three-failure override.
        if enabled && !qualityWarnings.isEmpty && failedTrials < 3 && failedCalibrations < 3 &&
            !(failedTrials == 0 && failedCalibrations == 0 && qualityWarnings.allSatisfy {
                ["slot1:magnetic_offsets_suspect", "slot2:magnetic_offsets_suspect"].contains($0)
            }) { return false }
        if enabled && !isRecording {
            // Do not mix a previous failed file write with a different quality session.
            flush()
            guard dataBuffer.isEmpty else { return false }
            recordingStartedAt = ProcessInfo.processInfo.systemUptime
            self.qualityWarnings = qualityWarnings
            self.failedTrials = qualityWarnings.isEmpty ? 0 : failedTrials
            self.failedCalibrations = qualityWarnings.isEmpty ? 0 : failedCalibrations
            self.calibrationMetadata = calibrationMetadata
        }
        isRecording = enabled
        if !enabled { flush() }
        return true
    }

    func connected(_ slot: Int) {
        streamingSlots.insert(slot)
    }

    func disconnected(_ slot: Int) {
        streamingSlots.remove(slot)
        if streamingSlots.isEmpty { setRecording(false) }
    }

    func addData(data: String) {
        guard isRecording else { return }
        dataBuffer.append(data)
        if dataBuffer.count >= 1000 { flush() }
    }

    func flush() {
        guard !dataBuffer.isEmpty else { return }
        LocationDataManager.shared.fetchLocationAndSaveData(
            dataType: "S", dataBuffer: dataBuffer,
            qualityWarnings: qualityWarnings, failedTrials: failedTrials, failedCalibrations: failedCalibrations, calibrationMetadata: calibrationMetadata
        ) { success in
            if success { self.dataBuffer.removeAll() }
        }
    }
}
