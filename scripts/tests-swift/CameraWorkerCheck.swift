// Compile with the production Camera.swift, FaceGeometry.swift and TemplateStore.swift.
// Only the capture-device boundary and ONNX backend are replaced; no phone or camera permission is needed.
import AVFoundation
import Foundation

enum InferenceMode { case single, dual }
struct InferenceExecution {
    let processID: Int32
    let requestID: Int
    let roundTripMs: Double?
    let serviceMs: Double?
}
struct AnalyzedFrame {
    let size: CGSize
    let faces: [Detection]
    var detail: String?
    var embedding: [Float]?
    var modelTimes: [Double?]
    var execution: InferenceExecution?
}
protocol FrameAnalyzing: AnyObject {
    func analyze(_ buffer: CVPixelBuffer, at time: TimeInterval, joint: Bool) throws -> AnalyzedFrame
    func prepareLiveSession(joint: Bool) throws
    func close()
}

// Defaults are never used: each check injects a backend with observable lifetime.
class FaceModels: FrameAnalyzing {
    static let detectorInputSide = 320
    init(threads: Int) throws { }
    func analyze(_ buffer: CVPixelBuffer, at time: TimeInterval, joint: Bool) throws -> AnalyzedFrame {
        fatalError("Tests do not call ONNX")
    }
    func prepareLiveSession(joint: Bool) throws { }
    func close() { }
}
final class RemoteFaceModels: FaceModels {
    init(threads: Int, joint: Bool) throws { try super.init(threads: threads) }
}

final class Recorder {
    private let lock = NSLock()
    private var values: [String] = []
    func append(_ value: String) {
        lock.lock(); defer { lock.unlock() }
        values.append(value)
    }
    var events: [String] {
        lock.lock(); defer { lock.unlock() }
        return values
    }
}

final class MockModels: FaceModels {
    let log: Recorder
    var failReset = false
    let closed = DispatchSemaphore(value: 0)
    init(_ log: Recorder) throws { self.log = log; try super.init(threads: 1) }
    override func prepareLiveSession(joint: Bool) throws {
        log.append("reset:\(joint)")
        if failReset { throw ModelError.invalid("injected reset failure") }
    }
    override func close() { log.append("close"); closed.signal() }
}

@main
enum CameraWorkerCheck {
    static func require(_ condition: @autoclosure () -> Bool, _ message: String) throws {
        if !condition() { throw ModelError.invalid(message) }
    }

    static func worker(_ log: Recorder, retention: TimeInterval = 2,
                       configure: ((CameraFacing) throws -> Void)? = nil,
                       build: @escaping () throws -> MockModels) -> CameraWorker {
        CameraWorker(warmRetention: retention, makeModels: { _, _, _ in
            try require(!Thread.isMainThread, "model initialization ran on main thread")
            log.append("build")
            return try build()
        }, loadTemplates: {
            try require(!Thread.isMainThread, "template read ran on main thread")
            log.append("templates")
            return []
        }, configureCapture: { facing in
            log.append("camera:\(facing.rawValue)")
            try configure?(facing)
        },
        changeCaptureRunning: { log.append("running:\($0)") })
    }

    static func start(_ worker: CameraWorker, facing: CameraFacing = .front,
                      threads: Int = 1, joint: Bool = false, enrolling: Bool = false) {
        worker.start(id: UUID(), joint: joint, threads: threads, mode: .single,
                     facing: facing, enrolling: enrolling)
    }

    static func main() throws {
        var count = 0
        func check(_ name: String, _ body: () throws -> Void) throws {
            try body(); count += 1; print("PASS \(name)")
        }

        try check("camera and joint changes reuse models but reset the live gate") {
            let log = Recorder()
            let camera = worker(log) { try MockModels(log) }
            start(camera); camera.waitUntilIdleForVerification()
            start(camera, facing: .back); camera.waitUntilIdleForVerification()
            start(camera, joint: true, enrolling: true); camera.waitUntilIdleForVerification()
            try require(log.events.filter { $0 == "build" }.count == 1, "camera switch rebuilt models")
            try require(log.events.contains("reset:false") && log.events.contains("reset:true"), "missing gate reset")
            try require(log.events.filter { $0 == "templates" }.count == 2, "enrollment read matching templates")
            camera.stop(); camera.waitUntilIdleForVerification()
            try require(log.events.last == "close", "stop did not release backend")
        }

        try check("rapid camera requests skip obsolete work during slow initialization") {
            let log = Recorder(), entered = DispatchSemaphore(value: 0), resume = DispatchSemaphore(value: 0)
            let camera = worker(log) {
                entered.signal()
                guard resume.wait(timeout: .now() + 3) == .success else { throw ModelError.invalid("test timeout") }
                return try MockModels(log)
            }
            start(camera)
            try require(entered.wait(timeout: .now() + 3) == .success, "backend did not start")
            start(camera, facing: .front)
            start(camera, facing: .back)
            resume.signal(); camera.waitUntilIdleForVerification()
            try require(log.events.filter { $0.hasPrefix("camera:") } == ["camera:front", "camera:back"],
                        "obsolete queued camera was configured")
            try require(log.events.filter { $0 == "build" }.count == 1, "obsolete request rebuilt backend")
            try require(log.events.filter { $0 == "templates" }.count == 1, "obsolete request read templates")
            camera.stop(); camera.waitUntilIdleForVerification()
        }

        try check("stop during slow initialization releases its result without reading templates") {
            let log = Recorder(), entered = DispatchSemaphore(value: 0), resume = DispatchSemaphore(value: 0)
            let camera = worker(log) {
                entered.signal()
                guard resume.wait(timeout: .now() + 3) == .success else { throw ModelError.invalid("test timeout") }
                return try MockModels(log)
            }
            start(camera)
            try require(entered.wait(timeout: .now() + 3) == .success, "backend did not start")
            camera.stop(); resume.signal(); camera.waitUntilIdleForVerification()
            try require(!log.events.contains("templates"), "stopped request read templates")
            try require(log.events.suffix(2) == ["running:false", "close"], "stopped backend remained active")
        }

        try check("short page visit stops capture and reuses backend; stale eviction cannot close it") {
            let log = Recorder()
            let camera = worker(log, retention: 0.05) { try MockModels(log) }
            start(camera); camera.waitUntilIdleForVerification()
            camera.stop(keepWarm: true); camera.waitUntilIdleForVerification()
            try require(log.events.last == "running:false", "warm stop did not stop capture")
            start(camera); camera.waitUntilIdleForVerification()
            let elapsed = DispatchSemaphore(value: 0)
            DispatchQueue.global().asyncAfter(deadline: .now() + 0.1) { elapsed.signal() }
            try require(elapsed.wait(timeout: .now() + 3) == .success, "test timeout")
            camera.waitUntilIdleForVerification()
            try require(log.events.filter { $0 == "build" }.count == 1 && !log.events.contains("close"),
                        "returning page lost its warm backend")
            camera.stop(); camera.waitUntilIdleForVerification()
        }

        try check("warm backend expires and background stop releases immediately") {
            let log = Recorder(), models = try MockModels(Recorder())
            let camera = worker(log, retention: 0.05) { models }
            start(camera); camera.waitUntilIdleForVerification()
            camera.stop(keepWarm: true)
            try require(models.closed.wait(timeout: .now() + 3) == .success, "warm backend never expired")
            camera.waitUntilIdleForVerification()
            let backgroundLog = Recorder()
            let background = worker(backgroundLog) { try MockModels(backgroundLog) }
            start(background); background.waitUntilIdleForVerification()
            background.stop(); background.waitUntilIdleForVerification()
            try require(backgroundLog.events.last == "close", "background retained backend")
        }

        try check("thread changes replace the backend and reset failures do not reuse broken models") {
            let log = Recorder()
            var backend = try MockModels(log)
            let camera = worker(log) { backend }
            start(camera); camera.waitUntilIdleForVerification()
            let original = backend
            backend = try MockModels(log)
            start(camera, threads: 2); camera.waitUntilIdleForVerification()
            try require(original.closed.wait(timeout: .now()) == .success, "thread change kept old model")
            backend.failReset = true
            start(camera, threads: 2); camera.waitUntilIdleForVerification()
            try require(backend.closed.wait(timeout: .now()) == .success, "failed reset kept broken model")
            backend = try MockModels(log)
            start(camera, threads: 2); camera.waitUntilIdleForVerification()
            try require(log.events.filter { $0 == "build" }.count == 3, "retry did not rebuild models")
            camera.stop(); camera.waitUntilIdleForVerification()
        }

        try check("camera reconfiguration failure releases the previously warm backend") {
            let log = Recorder()
            let camera = worker(log, configure: { facing in
                if facing == .back { throw ModelError.invalid("injected camera failure") }
            }) { try MockModels(log) }
            start(camera); camera.waitUntilIdleForVerification()
            start(camera, facing: .back); camera.waitUntilIdleForVerification()
            try require(log.events.last == "close", "failed camera switch retained old backend")
            start(camera); camera.waitUntilIdleForVerification()
            try require(log.events.filter { $0 == "build" }.count == 2, "camera retry reused invalid backend")
            camera.stop(); camera.waitUntilIdleForVerification()
        }
        print("\(count)/\(count) camera lifecycle checks passed")
    }
}
