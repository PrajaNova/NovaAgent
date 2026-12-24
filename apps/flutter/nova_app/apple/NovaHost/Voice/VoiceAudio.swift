import AVFoundation
import Foundation
#if os(macOS)
import AppKit
#else
import UIKit
#endif

// MARK: - Microphone permission

enum MicPermissionState {
    case granted
    case denied
    case undetermined
}

enum MicPermission {
    static var state: MicPermissionState {
        #if os(macOS)
        switch AVCaptureDevice.authorizationStatus(for: .audio) {
        case .authorized: return .granted
        case .denied, .restricted: return .denied
        case .notDetermined: return .undetermined
        @unknown default: return .denied
        }
        #else
        if #available(iOS 17.0, *) {
            switch AVAudioApplication.shared.recordPermission {
            case .granted: return .granted
            case .denied: return .denied
            case .undetermined: return .undetermined
            @unknown default: return .denied
            }
        } else {
            switch AVAudioSession.sharedInstance().recordPermission {
            case .granted: return .granted
            case .denied: return .denied
            case .undetermined: return .undetermined
            @unknown default: return .denied
            }
        }
        #endif
    }

    static var isGranted: Bool { state == .granted }

    static func request() async -> Bool {
        #if os(macOS)
        return await withCheckedContinuation { cont in
            AVCaptureDevice.requestAccess(for: .audio) { granted in
                cont.resume(returning: granted)
            }
        }
        #else
        if #available(iOS 17.0, *) {
            return await AVAudioApplication.requestRecordPermission()
        } else {
            return await withCheckedContinuation { cont in
                AVAudioSession.sharedInstance().requestRecordPermission { granted in
                    cont.resume(returning: granted)
                }
            }
        }
        #endif
    }

    @MainActor
    static func openSystemSettings() -> Bool {
        #if os(macOS)
        guard let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Microphone") else {
            return false
        }
        return NSWorkspace.shared.open(url)
        #else
        guard let url = URL(string: UIApplication.openSettingsURLString) else { return false }
        UIApplication.shared.open(url)
        return true
        #endif
    }
}

// MARK: - Microphone capture (AVAudioEngine -> 16 kHz mono Float32, 512-sample frames)

final class AppleMicCapture {
    static let targetSampleRate: Double = 16_000
    static let frameSize = 512

    private let engine = AVAudioEngine()
    private let lock = NSLock()
    private var converter: AVAudioConverter?
    private var targetFormat: AVAudioFormat?
    private var accumulator: [Float] = []
    private var running = false
    private(set) var aecActive = false

    func start(echoCancel: Bool, onFrame: @escaping @Sendable ([Float]) -> Void) throws {
        stop()
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(
            .playAndRecord,
            mode: echoCancel ? .voiceChat : .measurement,
            options: [.defaultToSpeaker, .allowBluetoothHFP]
        )
        try session.setActive(true)
        #endif

        let input = engine.inputNode
        if echoCancel {
            do {
                try input.setVoiceProcessingEnabled(true)
                aecActive = true
            } catch {
                aecActive = false
            }
        } else {
            aecActive = false
        }

        let hwFormat = input.outputFormat(forBus: 0)
        guard hwFormat.sampleRate > 0, hwFormat.channelCount > 0 else {
            throw SherpaError(message: "No microphone input available")
        }
        guard let outFormat = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: Self.targetSampleRate,
            channels: 1,
            interleaved: false
        ), let conv = AVAudioConverter(from: hwFormat, to: outFormat) else {
            throw SherpaError(message: "Could not configure microphone converter")
        }

        self.converter = conv
        self.targetFormat = outFormat
        self.accumulator.removeAll(keepingCapacity: true)

        input.installTap(onBus: 0, bufferSize: 1024, format: hwFormat) { [weak self] buffer, _ in
            self?.process(buffer: buffer, onFrame: onFrame)
        }
        engine.prepare()
        try engine.start()
        lock.lock()
        running = true
        lock.unlock()
    }

    func stop() {
        lock.lock()
        let wasRunning = running
        running = false
        lock.unlock()
        if wasRunning {
            engine.inputNode.removeTap(onBus: 0)
            engine.stop()
        } else {
            engine.inputNode.removeTap(onBus: 0)
        }
        if aecActive {
            try? engine.inputNode.setVoiceProcessingEnabled(false)
            aecActive = false
        }
        converter = nil
        targetFormat = nil
        lock.lock()
        accumulator.removeAll(keepingCapacity: false)
        lock.unlock()
    }

    private func process(buffer: AVAudioPCMBuffer, onFrame: @escaping @Sendable ([Float]) -> Void) {
        guard let conv = converter, let outFormat = targetFormat else { return }
        let ratio = outFormat.sampleRate / max(1, buffer.format.sampleRate)
        let capacity = AVAudioFrameCount(ceil(Double(buffer.frameLength) * ratio)) + 16
        guard let outBuffer = AVAudioPCMBuffer(pcmFormat: outFormat, frameCapacity: capacity) else { return }

        var fed = false
        var error: NSError?
        conv.convert(to: outBuffer, error: &error) { _, outStatus in
            if fed {
                outStatus.pointee = .noDataNow
                return nil
            }
            fed = true
            outStatus.pointee = .haveData
            return buffer
        }
        guard error == nil, let channel = outBuffer.floatChannelData?[0] else { return }
        let count = Int(outBuffer.frameLength)
        guard count > 0 else { return }

        var readyFrames: [[Float]] = []
        lock.lock()
        guard running else {
            lock.unlock()
            return
        }
        accumulator.append(contentsOf: UnsafeBufferPointer(start: channel, count: count))
        while accumulator.count >= Self.frameSize {
            readyFrames.append(Array(accumulator.prefix(Self.frameSize)))
            accumulator.removeFirst(Self.frameSize)
        }
        lock.unlock()

        for frame in readyFrames {
            onFrame(frame)
        }
    }
}

// MARK: - Streaming PCM playback (AVAudioEngine + AVAudioPlayerNode)

final class AppleAudioSink: @unchecked Sendable {
    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private let lock = NSLock()
    private var attached = false
    private var format: AVAudioFormat?
    private var epoch = 0
    private var pendingBuffers = 0

    private(set) var outputLevel: Float = 0
    private(set) var outputPeak: Float = 0
    var onLevel: (@Sendable (Float) -> Void)?

    init() {
        engine.attach(player)
        attached = true
    }

    func begin() -> Int {
        lock.lock()
        defer { lock.unlock() }
        epoch += 1
        pendingBuffers = 0
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(
            .playAndRecord,
            mode: .spokenAudio,
            options: [.defaultToSpeaker, .allowBluetoothHFP]
        )
        try? session.setActive(true)
        #endif
        return epoch
    }

    func write(epoch writeEpoch: Int, samples: [Float], sampleRate: Int, silent: Bool = false) {
        guard !samples.isEmpty, sampleRate > 0 else { return }
        lock.lock()
        guard writeEpoch == epoch else {
            lock.unlock()
            return
        }
        let targetRate = Double(sampleRate)
        if format?.sampleRate != targetRate {
            if engine.isRunning {
                player.stop()
                engine.stop()
            }
            let fmt = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: targetRate, channels: 1, interleaved: false)!
            engine.connect(player, to: engine.mainMixerNode, format: fmt)
            format = fmt
            engine.prepare()
            try? engine.start()
        } else if !engine.isRunning {
            try? engine.start()
        }
        guard let fmt = format,
              let buf = AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: AVAudioFrameCount(samples.count)),
              let dst = buf.floatChannelData?[0]
        else {
            lock.unlock()
            return
        }
        buf.frameLength = AVAudioFrameCount(samples.count)
        samples.withUnsafeBufferPointer { src in
            if let base = src.baseAddress {
                dst.update(from: base, count: samples.count)
            }
        }

        let rms = silent ? Float(0) : frameRms(samples)
        let peak: Float = silent ? 0 : Self.windowPeak(samples, rate: sampleRate)
        outputLevel = rms
        outputPeak = peak
        pendingBuffers += 1
        let activeEpoch = epoch
        lock.unlock()

        onLevel?(rms)
        player.scheduleBuffer(buf, completionCallbackType: .dataPlayedBack) { [weak self] _ in
            guard let self else { return }
            self.lock.lock()
            if self.epoch == activeEpoch {
                self.pendingBuffers = max(0, self.pendingBuffers - 1)
                if self.pendingBuffers == 0 {
                    self.outputLevel = 0
                    self.outputPeak = 0
                }
            }
            let lvl = self.outputLevel
            self.lock.unlock()
            self.onLevel?(lvl)
        }
        if !player.isPlaying { player.play() }
    }

    func waitUntilDrained(epoch waitEpoch: Int) async {
        while !isDrained(epoch: waitEpoch) {
            try? await Task.sleep(nanoseconds: 25_000_000)
        }
    }

    private func isDrained(epoch waitEpoch: Int) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return waitEpoch != epoch || pendingBuffers == 0
    }

    func stop(epoch stopEpoch: Int? = nil) {
        lock.lock()
        if let stopEpoch, stopEpoch != epoch {
            lock.unlock()
            return
        }
        epoch += 1
        pendingBuffers = 0
        outputLevel = 0
        outputPeak = 0
        lock.unlock()
        player.stop()
        onLevel?(0)
    }

    func release() {
        stop()
        if engine.isRunning { engine.stop() }
        if attached {
            engine.detach(player)
            attached = false
        }
    }

    private static func windowPeak(_ samples: [Float], rate: Int) -> Float {
        let win = max(1, rate / 20)
        var peak: Float = 0
        var i = 0
        while i < samples.count {
            let end = min(samples.count, i + win)
            peak = max(peak, frameRms(samples, start: i, end: end))
            i = end
        }
        return peak
    }
}
