import AVFoundation
import Combine
import CoreVideo
import UIKit

enum CameraState: Equatable {
    case waiting
    case unavailable(String)
    case modelError(String)
    case analyzing
}

struct FrameSample {
    let id: Int
    let callback: TimeInterval
    let submitted: TimeInterval
    let models: [Double?]
    var latency: Double { (submitted - callback) * 1000 }
}

struct CaptureMetrics {
    let threads: Int?
    let sessionID: UUID?
    private(set) var frames: [FrameSample] = []
    private(set) var dropped = 0

    init(threads: Int? = nil, sessionID: UUID? = nil) {
        self.threads = threads
        self.sessionID = sessionID
    }

    mutating func append(_ frame: FrameSample, dropped: Int) {
        frames.append(frame)
        if frames.count > 240 { frames.removeFirst() }
        self.dropped = dropped
    }

    var fps: Double? {
        guard let first = frames.first, let last = frames.last, last.submitted > first.submitted else { return nil }
        return Double(frames.count - 1) / (last.submitted - first.submitted)
    }

    func p95(_ values: [Double]) -> Double? {
        let sorted = values.sorted()
        return sorted.isEmpty ? nil : sorted[Int(ceil(Double(sorted.count) * 0.95)) - 1]
    }

    var csv: String {
        let header = "session_id,frame_id,threads,callback_uptime_s,ui_submit_uptime_s,callback_to_ui_ms,scrfd_ms,minifas_ms,edgeface_ms"
        guard let sessionID, let threads else { return header }
        let rows = frames.map { f in
            let values: [Double?] = [f.callback, f.submitted, f.latency] + f.models
            let numbers = values.map { value in value.map { String(format: "%.6f", $0) } ?? "" }
            return ([sessionID.uuidString, String(f.id), String(threads)] + numbers).joined(separator: ",")
        }
        return ([header] + rows).joined(separator: "\n") + "\n"
    }
}

private final class CameraWorker: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate {
    let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "zhaomian.camera.analysis", qos: .userInitiated)
    private var configured = false
    private var generation: UUID?
    private var joint = false
    private var models: FaceModels?
    private var frameID = 0
    private var dropped = 0
    var onState: ((UUID, CameraState) -> Void)?
    var onFrame: ((UUID, AnalyzedFrame, TimeInterval, Int, Int) -> Void)?

    func start(id: UUID, joint: Bool, threads: Int) {
        queue.async {
            self.generation = id
            self.joint = joint
            self.frameID = 0
            self.dropped = 0
            self.models = nil
            do {
                try self.configure()
                if !self.session.isRunning { self.session.startRunning() }
            } catch {
                self.onState?(id, .unavailable(error.localizedDescription))
                return
            }
            do {
                let models = try FaceModels(threads: threads)
                if joint { try models.prepareJoint() }
                self.models = models
            } catch {
                self.onState?(id, .modelError(error.localizedDescription))
            }
        }
    }

    func stop() {
        queue.async {
            self.generation = nil
            self.models = nil
            if self.session.isRunning { self.session.stopRunning() }
        }
    }

    private func configure() throws {
        guard !configured else { return }
        guard let camera = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .front) else {
            throw ModelError.invalid("当前设备没有可用前摄。")
        }
        let input = try AVCaptureDeviceInput(device: camera)
        let output = AVCaptureVideoDataOutput()
        output.alwaysDiscardsLateVideoFrames = true
        output.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA]

        session.beginConfiguration()
        defer { session.commitConfiguration() }
        if session.canSetSessionPreset(.vga640x480) { session.sessionPreset = .vga640x480 }
        guard session.canAddInput(input) else { throw ModelError.invalid("无法接入前置摄像头。") }
        session.addInput(input)
        guard session.canAddOutput(output) else {
            session.removeInput(input)
            throw ModelError.invalid("无法配置相机图像输出。")
        }
        session.addOutput(output)
        if let connection = output.connection(with: .video) {
            if connection.isVideoRotationAngleSupported(90) { connection.videoRotationAngle = 90 }
            if connection.isVideoMirroringSupported {
                connection.automaticallyAdjustsVideoMirroring = false
                connection.isVideoMirrored = false
            }
        }
        output.setSampleBufferDelegate(self, queue: queue)
        configured = true
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer,
                       from connection: AVCaptureConnection) {
        let started = ProcessInfo.processInfo.systemUptime
        guard let generation, let models, let buffer = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        do {
            let frame = try models.analyze(buffer, at: started, joint: joint)
            frameID += 1
            onFrame?(generation, frame, started, frameID, dropped)
        } catch {
            self.models = nil
            onState?(generation, .modelError(error.localizedDescription))
        }
    }

    func captureOutput(_ output: AVCaptureOutput, didDrop sampleBuffer: CMSampleBuffer,
                       from connection: AVCaptureConnection) {
        dropped += 1
    }
}

@MainActor
final class CameraModel: ObservableObject {
    @Published private(set) var permission = AVCaptureDevice.authorizationStatus(for: .video)
    @Published private(set) var state = CameraState.waiting
    @Published private(set) var frame: AnalyzedFrame?
    @Published private(set) var metrics = CaptureMetrics()
    private let worker = CameraWorker()
    private var active: UUID?
    private var enrolling = false
    private var templates: [FaceTemplate]?
    var session: AVCaptureSession { worker.session }

    init() {
        worker.onState = { [weak self] generation, state in
            DispatchQueue.main.async {
                guard let self, self.active == generation else { return }
                self.frame = nil
                self.state = state
            }
        }
        worker.onFrame = { [weak self] generation, frame, callback, id, dropped in
            DispatchQueue.main.async {
                guard let self, self.active == generation else { return }
                self.receive(frame, at: callback, id: id, dropped: dropped)
            }
        }
    }

    private func receive(_ source: AnalyzedFrame, at callback: TimeInterval, id: Int, dropped: Int) {
        var frame = source
        if !enrolling, let embedding = frame.embedding {
            frame.detail = templates.map { matchDetail(embedding, $0) } ?? "本地模板暂时无法读取"
            frame.embedding = nil
        }
        if state != .analyzing { state = .analyzing }
        let submitted = ProcessInfo.processInfo.systemUptime
        if !enrolling {
            var updated = metrics
            updated.append(FrameSample(id: id, callback: callback, submitted: submitted,
                                       models: frame.modelTimes), dropped: dropped)
            metrics = updated
        }
        self.frame = frame
        if enrolling, frame.embedding != nil {
            stop(clearFrame: false)
        }
    }

    func refreshPermission() { permission = AVCaptureDevice.authorizationStatus(for: .video) }

    func requestPermission() async {
        _ = await AVCaptureDevice.requestAccess(for: .video)
        refreshPermission()
    }

    func start(joint: Bool, threads: Int, enrolling: Bool = false) {
        refreshPermission()
        guard permission == .authorized else { return }
        let id = UUID()
        active = id
        self.enrolling = enrolling
        templates = enrolling ? nil : (try? TemplateStore().load())
        frame = nil
        state = .waiting
        if !enrolling { metrics = CaptureMetrics(threads: threads, sessionID: id) }
        worker.start(id: id, joint: joint, threads: threads)
    }

    func stop(clearFrame: Bool = true) {
        active = nil
        worker.stop()
        if clearFrame {
            frame = nil
            state = .waiting
        }
    }
}
