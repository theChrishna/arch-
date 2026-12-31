import AVFoundation
import Foundation

/// Plays decrypted 48 kHz stereo 16-bit PCM audio from the mirrored phone/tablet
/// through macOS's currently selected default output device (speakers, AirPods, etc.)
/// using AVAudioEngine (zero extra permissions; automatically follows output switches).
final class ScreenMirrorAudioPlayer: @unchecked Sendable {
    private let queue = DispatchQueue(label: "com.instanthotspot.mac.mirror.audio", qos: .userInteractive)
    private var engine: AVAudioEngine?
    private var playerNode: AVAudioPlayerNode?
    private var activeSampleRate: Double = 0
    private var activeChannels: AVAudioChannelCount = 0
    private var pcmFormat: AVAudioFormat?
    private var scheduledBuffers = 0
    private let maxScheduledBuffers = 24 // ~150 ms max latency cap
    private var currentVolume: Float = 1.0
    private var configObserver: NSObjectProtocol?
    private var playedCount = 0
    private var droppedCount = 0
    private var lastStatTime = CFAbsoluteTimeGetCurrent()
    var logTrace: ((String) -> Void)?

    func setVolume(_ volume: Float) {
        let clamped = max(0.0, min(1.0, volume))
        queue.async { [weak self] in
            guard let self else { return }
            self.currentVolume = clamped
            self.engine?.mainMixerNode.outputVolume = clamped
        }
    }

    func start(sampleRate: Double = 48_000, channels: AVAudioChannelCount = 2) {
        queue.async { [weak self] in
            self?.ensureEngine(sampleRate: sampleRate, channels: channels)
        }
    }

    func stop() {
        queue.async { [weak self] in
            guard let self else { return }
            if let obs = self.configObserver {
                NotificationCenter.default.removeObserver(obs)
                self.configObserver = nil
            }
            self.playerNode?.stop()
            self.engine?.stop()
            self.playerNode = nil
            self.engine = nil
            self.pcmFormat = nil
            self.activeSampleRate = 0
            self.activeChannels = 0
            self.scheduledBuffers = 0
            self.playedCount = 0
            self.droppedCount = 0
        }
    }

    func enqueuePcm16(data: Data, sampleRate: Double, channels: Int) {
        guard !data.isEmpty, channels > 0 else { return }
        let ch = AVAudioChannelCount(channels)
        let bytesPerFrame = channels * 2
        let frameCount = data.count / bytesPerFrame
        guard frameCount > 0 else { return }

        queue.async { [weak self] in
            guard let self else { return }
            self.ensureEngine(sampleRate: sampleRate, channels: ch)
            guard let node = self.playerNode, let fmt = self.pcmFormat, let eng = self.engine, eng.isRunning else {
                return
            }
            // Drop excess buffers if jitter spikes so audio never drifts far behind video.
            if self.scheduledBuffers >= self.maxScheduledBuffers {
                self.droppedCount += 1
                return
            }
            guard let buffer = AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: AVAudioFrameCount(frameCount)) else {
                return
            }
            buffer.frameLength = AVAudioFrameCount(frameCount)
            guard let dst = buffer.floatChannelData else { return }

            data.withUnsafeBytes { raw in
                guard let samples = raw.bindMemory(to: Int16.self).baseAddress else { return }
                let scale: Float = 1.0 / 32768.0
                if channels == 2 {
                    let left = dst[0]
                    let right = dst[1]
                    for i in 0..<frameCount {
                        left[i] = Float(Int16(littleEndian: samples[i * 2])) * scale
                        right[i] = Float(Int16(littleEndian: samples[i * 2 + 1])) * scale
                    }
                } else {
                    let mono = dst[0]
                    for i in 0..<frameCount {
                        mono[i] = Float(Int16(littleEndian: samples[i])) * scale
                    }
                }
            }

            self.scheduledBuffers += 1
            node.scheduleBuffer(buffer) { [weak self] in
                self?.queue.async {
                    guard let self else { return }
                    if self.scheduledBuffers > 0 {
                        self.scheduledBuffers -= 1
                    }
                }
            }
            if !node.isPlaying {
                node.play()
            }
            self.playedCount += 1
            let now = CFAbsoluteTimeGetCurrent()
            if now - self.lastStatTime >= 3.0 {
                let p = self.playedCount
                let d = self.droppedCount
                self.playedCount = 0
                self.droppedCount = 0
                self.lastStatTime = now
                self.logTrace?("MIRROR audio play=\(p) drop=\(d) q=\(self.scheduledBuffers) vol=\(String(format: "%.2f", self.currentVolume))")
            }
        }
    }

    private func ensureEngine(sampleRate: Double, channels: AVAudioChannelCount) {
        if let eng = engine, eng.isRunning, activeSampleRate == sampleRate, activeChannels == channels {
            return
        }
        if let obs = configObserver {
            NotificationCenter.default.removeObserver(obs)
            configObserver = nil
        }
        playerNode?.stop()
        engine?.stop()

        let eng = AVAudioEngine()
        let node = AVAudioPlayerNode()
        guard let fmt = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: sampleRate,
            channels: channels,
            interleaved: false
        ) else { return }

        eng.attach(node)
        eng.connect(node, to: eng.mainMixerNode, format: fmt)
        eng.mainMixerNode.outputVolume = currentVolume
        eng.prepare()
        do {
            try eng.start()
            node.play()
            self.engine = eng
            self.playerNode = node
            self.pcmFormat = fmt
            self.activeSampleRate = sampleRate
            self.activeChannels = channels
            self.scheduledBuffers = 0
            // Rebuild cleanly if user connects/disconnects Bluetooth headphones (e.g. AirPods / CMF Buds).
            self.configObserver = NotificationCenter.default.addObserver(
                forName: .AVAudioEngineConfigurationChange,
                object: eng,
                queue: nil
            ) { [weak self] _ in
                self?.queue.async {
                    guard let self else { return }
                    self.logTrace?("MIRROR audio route changed -> restarting AVAudioEngine")
                    self.engine?.stop()
                    self.engine = nil
                    self.playerNode = nil
                    self.scheduledBuffers = 0
                }
            }
            self.logTrace?("MIRROR audio engine started \(Int(sampleRate))Hz ch=\(channels)")
        } catch {
            self.logTrace?("WARN: MIRROR audio engine start failed: \(error.localizedDescription)")
            self.engine = nil
            self.playerNode = nil
        }
    }
}
