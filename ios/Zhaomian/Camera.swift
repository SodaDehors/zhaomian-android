import AVFoundation
import Combine
import CoreVideo
import Foundation

enum CameraFacing: String, CaseIterable {
    case front, back
    var position: AVCaptureDevice.Position { self == .front ? .front : .back }
    var label: String { self == .front ? "前置摄像头" : "后置摄像头" }
    var reversed: Self { self == .front ? .back : .front }
}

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
    let execution: InferenceExecution?
    var latency: Double { (submitted - callback) * 1000 }
}

struct CaptureMetrics {
    let threads: Int?
    let sessionID: UUID?
    let mode: InferenceMode
    private(set) var frames: [FrameSample] = []
    private(set) var dropped = 0

    init(threads: Int? = nil, sessionID: UUID? = nil, mode: InferenceMode = .single) {
        self.threads = threads
        self.sessionID = sessionID
        self.mode = mode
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
        let header = "session_id,frame_id,threads,callback_uptime_s,ui_submit_uptime_s,callback_to_ui_ms,scrfd_ms,minifas_ms,edgeface_ms,process_mode,host_pid,inference_pid,ipc_request_id,ipc_round_trip_ms,worker_service_ms,detector_input_side"
        guard let sessionID, let threads else { return header }
        let rows = frames.map { f in
            let values: [Double?] = [f.callback, f.submitted, f.latency] + f.models
            let numbers = values.map { value in value.map { String(format: "%.6f", $0) } ?? "" }
            let ipc = f.execution
            let execution = [mode == .dual ? "dual" : "single", String(ProcessInfo.processInfo.processIdentifier),
                ipc.map { String($0.processID) } ?? "", ipc.map { String($0.requestID) } ?? "",
                ipc?.roundTripMs.map { String(format: "%.6f", $0) } ?? "",
                ipc?.serviceMs.map { String(format: "%.6f", $0) } ?? ""]
            return ([sessionID.uuidString, String(f.id), String(threads)] + numbers + execution
                    + [String(FaceModels.detectorInputSide)]).joined(separator: ",")
        }
        return ([header] + rows).joined(separator: "\n") + "\n"
    }
}

final class CameraWorker: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate {
    let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "zhaomian.camera.analysis", qos: .userInitiated,
                                      autoreleaseFrequency: .workItem)
    private let intentLock = NSLock()
    private var latestIntent = UUID()
    private struct BackendConfiguration: Equatable {
        let threads: Int
        let mode: InferenceMode
    }
    private var backendConfiguration: BackendConfiguration?
    private var templates: [FaceTemplate]?
    private var enrolling = false
    private let makeModels: (Int, InferenceMode, Bool) throws -> FrameAnalyzing
    private let loadTemplates: () throws -> [FaceTemplate]
    private let configureCapture: ((CameraFacing) throws -> Void)?
    private let changeCaptureRunning: ((Bool) -> Void)?
    private let warmRetention: TimeInterval
    private var configured = false
    private var facing: CameraFacing?
    private var generation: UUID?
    private var joint = false
    private var models: FrameAnalyzing?
    private var frameID = 0
    private var dropped = 0
    var onState: ((UUID, CameraState) -> Void)?
    var onFrame: ((UUID, AnalyzedFrame, TimeInterval, Int, Int) -> Void)?

    init(warmRetention: TimeInterval = 2,
         makeModels: @escaping (Int, InferenceMode, Bool) throws -> FrameAnalyzing = CameraWorker.openModels,
         loadTemplates: @escaping () throws -> [FaceTemplate] = { try TemplateStore().load() },
         configureCapture: ((CameraFacing) throws -> Void)? = nil,
         changeCaptureRunning: ((Bool) -> Void)? = nil) {
        self.warmRetention = warmRetention
        self.makeModels = makeModels
        self.loadTemplates = loadTemplates
        self.configureCapture = configureCapture
        self.changeCaptureRunning = changeCaptureRunning
        super.init()
    }

    private static func openModels(threads: Int, mode: InferenceMode, joint: Bool) throws -> FrameAnalyzing {
        if mode == .dual {
            if #available(iOS 26.0, *) { return try RemoteFaceModels(threads: threads, joint: joint) }
            throw ModelError.invalid("双进程需要 iOS 26 或更新系统")
        }
        let models = try FaceModels(threads: threads)
        try models.prepareLiveSession(joint: joint)
        return models
    }

    private func setIntent(_ id: UUID) {
        intentLock.lock()
        latestIntent = id
        intentLock.unlock()
    }

    private func isCurrent(_ id: UUID) -> Bool {
        intentLock.lock()
        defer { intentLock.unlock() }
        return latestIntent == id
    }

    private func releaseModels() {
        models?.close()
        models = nil
        backendConfiguration = nil
    }

    private func setRunning(_ running: Bool) {
        if let changeCaptureRunning { changeCaptureRunning(running) }
        else if running && !session.isRunning { session.startRunning() }
        else if !running && session.isRunning { session.stopRunning() }
    }

    func start(id: UUID, joint: Bool, threads: Int, mode: InferenceMode, facing: CameraFacing,
               enrolling: Bool = false) {
        // Invalidate obsolete queued work immediately, even while an old model call is finishing.
        setIntent(id)
        queue.async {
            guard self.isCurrent(id) else { return }
            self.generation = nil
            self.joint = joint
            self.enrolling = enrolling
            self.templates = nil
            self.frameID = 0
            self.dropped = 0
            do {
                if let configure = self.configureCapture { try configure(facing) }
                else { try self.configure(facing: facing) }
                guard self.isCurrent(id) else { return }
                self.setRunning(true)
            } catch {
                self.releaseModels()
                if self.isCurrent(id) { self.onState?(id, .unavailable(error.localizedDescription)) }
                return
            }
            do {
                guard self.isCurrent(id) else { return }
                let configuration = BackendConfiguration(threads: threads, mode: mode)
                if self.backendConfiguration == configuration, let models = self.models {
                    try models.prepareLiveSession(joint: joint)
                } else {
                    self.releaseModels()
                    self.models = try self.makeModels(threads, mode, joint)
                    self.backendConfiguration = configuration
                }
                guard self.isCurrent(id) else { return }
                self.templates = enrolling ? nil : (try? self.loadTemplates())
                guard self.isCurrent(id) else { return }
                self.generation = id
            } catch {
                self.releaseModels()
                if self.isCurrent(id) { self.onState?(id, .modelError(error.localizedDescription)) }
            }
        }
    }

    func stop(keepWarm: Bool = false) {
        let id = UUID()
        setIntent(id)
        queue.async {
            guard self.isCurrent(id) else { return }
            self.generation = nil
            self.templates = nil
            self.setRunning(false)
            if keepWarm {
                // A short page visit can reuse the backend, but never keep a background camera running.
                self.queue.asyncAfter(deadline: .now() + self.warmRetention) {
                    guard self.isCurrent(id) else { return }
                    self.releaseModels()
                }
            } else { self.releaseModels() }
        }
    }

    #if DEBUG
    func waitUntilIdleForVerification() { queue.sync {} }
    #endif

    private func configure(facing: CameraFacing) throws {
        guard !configured || self.facing != facing else { return }
        guard let camera = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: facing.position) else {
            throw ModelError.invalid("当前设备没有可用的\(facing.label)。")
        }
        let input = try AVCaptureDeviceInput(device: camera)
        let output = AVCaptureVideoDataOutput()
        output.alwaysDiscardsLateVideoFrames = true
        output.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA]

        session.beginConfiguration()
        defer { session.commitConfiguration() }
        let previousInputs = session.inputs
        let previousOutputs = session.outputs
        previousInputs.forEach { session.removeInput($0) }
        previousOutputs.forEach { session.removeOutput($0) }
        func restore() {
            session.inputs.forEach { session.removeInput($0) }
            session.outputs.forEach { session.removeOutput($0) }
            previousInputs.forEach { if session.canAddInput($0) { session.addInput($0) } }
            previousOutputs.forEach { if session.canAddOutput($0) { session.addOutput($0) } }
        }
        if session.canSetSessionPreset(.vga640x480) { session.sessionPreset = .vga640x480 }
        guard session.canAddInput(input) else {
            restore()
            throw ModelError.invalid("无法接入\(facing.label)。")
        }
        session.addInput(input)
        guard session.canAddOutput(output) else {
            restore()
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
        self.facing = facing
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer,
                       from connection: AVCaptureConnection) {
        let started = ProcessInfo.processInfo.systemUptime
        guard let generation, isCurrent(generation), let models,
              let buffer = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        do {
            var frame = try autoreleasepool { try models.analyze(buffer, at: started, joint: joint) }
            guard isCurrent(generation) else { return }
            if !enrolling, let embedding = frame.embedding {
                frame.detail = templates.map { matchDetail(embedding, $0) } ?? "本地模板暂时无法读取"
                frame.embedding = nil
            }
            frameID += 1
            if frame.execution == nil {
                frame.execution = InferenceExecution(processID: ProcessInfo.processInfo.processIdentifier,
                    requestID: frameID, roundTripMs: nil, serviceMs: nil)
            }
            onFrame?(generation, frame, started, frameID, dropped)
        } catch {
            self.releaseModels()
            if isCurrent(generation) { onState?(generation, .modelError(error.localizedDescription)) }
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
        let frame = source
        if state != .analyzing { state = .analyzing }
        let submitted = ProcessInfo.processInfo.systemUptime
        if !enrolling {
            var updated = metrics
            updated.append(FrameSample(id: id, callback: callback, submitted: submitted,
                                       models: frame.modelTimes, execution: frame.execution), dropped: dropped)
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

    func start(joint: Bool, threads: Int, enrolling: Bool = false, mode: InferenceMode = .single,
               facing: CameraFacing = .front) {
        refreshPermission()
        guard permission == .authorized else { return }
        let id = UUID()
        active = id
        self.enrolling = enrolling
        frame = nil
        state = .waiting
        if !enrolling { metrics = CaptureMetrics(threads: threads, sessionID: id, mode: mode) }
        worker.start(id: id, joint: joint, threads: threads, mode: mode, facing: facing, enrolling: enrolling)
    }

    func stop(clearFrame: Bool = true, keepWarm: Bool = false) {
        active = nil
        worker.stop(keepWarm: keepWarm)
        if clearFrame {
            frame = nil
            state = .waiting
        }
    }
}
