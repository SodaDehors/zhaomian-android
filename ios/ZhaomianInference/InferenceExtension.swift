import ExtensionFoundation
import Foundation

private func trace(_ message: String) {
    #if DEBUG
    let file = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("inference-debug.log")
    let line = "\(ProcessInfo.processInfo.processIdentifier) \(message)\n"
    if let data = line.data(using: .utf8) {
        if let handle = try? FileHandle(forWritingTo: file) {
            defer { try? handle.close() }
            _ = try? handle.seekToEnd()
            try? handle.write(contentsOf: data)
        } else { try? data.write(to: file) }
    }
    #endif
}

private final class InferenceService: NSObject, InferenceServiceProtocol {
    private let queue = DispatchQueue(label: "zhaomian.inference.service", qos: .userInitiated,
                                      autoreleaseFrequency: .workItem)
    private var models: FaceModels?
    private var threads = 0
    private var joint = false

    func process(_ data: Data, withReply reply: @escaping (Data?, String?) -> Void) {
        guard data.count <= 17_000_000 else { reply(nil, "IPC 请求过大"); return }
        let received = ProcessInfo.processInfo.systemUptime
        queue.async {
            do {
                let request = try PropertyListDecoder().decode(InferenceRequest.self, from: data)
                guard [1, 2].contains(request.threads), request.requestID >= 0 else {
                    throw ModelError.invalid("IPC 实验配置不合法")
                }
                let frame: AnalyzedFrame?
                var verificationOutputs: [[Float]]?
                switch request.command {
                case .configure:
                    // Reuse the same sessions across camera changes; reset the live gate each time.
                    if self.models == nil || self.threads != request.threads {
                        trace("loading models")
                        self.models = nil
                        self.models = try FaceModels(threads: request.threads)
                    }
                    try self.models?.prepareLiveSession(joint: request.joint)
                    self.threads = request.threads
                    self.joint = request.joint
                    frame = nil
                    trace("models ready")
                case .analyze:
                    guard let models = self.models, let pixels = request.pixels,
                          self.threads == request.threads, self.joint == request.joint else {
                        throw ModelError.invalid("推理服务尚未加载相同配置的模型")
                    }
                    frame = try models.analyze(pixels.buffer(), at: request.timestamp, joint: request.joint,
                                               purpose: request.purpose)
                #if DEBUG
                case .modelOutputsForVerification:
                    guard let models = self.models else { throw ModelError.invalid("验证模型未加载") }
                    verificationOutputs = try models.verificationOutputs()
                    frame = nil
                case .terminateForVerification:
                    // Used only by the explicit --verify-ipc device smoke test.
                    exit(90)
                #endif
                }
                var response = InferenceReply(requestID: request.requestID,
                    processID: ProcessInfo.processInfo.processIdentifier,
                    serviceMs: (ProcessInfo.processInfo.systemUptime - received) * 1000, frame: frame)
                response.verificationOutputs = verificationOutputs
                reply(try encodeIPC(response), nil)
            } catch { reply(nil, error.localizedDescription) }
        }
    }
}

private final class InferenceConfiguration: AppExtensionConfiguration, @unchecked Sendable {
    private let lock = NSLock()
    private var connections: [ObjectIdentifier: NSXPCConnection] = [:]

    func accept(connection: NSXPCConnection) -> Bool {
        trace("accepting connection")
        let key = ObjectIdentifier(connection)
        lock.lock()
        connections[key] = connection
        lock.unlock()
        connection.invalidationHandler = { [weak self] in
            guard let self else { return }
            self.lock.lock()
            self.connections.removeValue(forKey: key)
            self.lock.unlock()
        }
        connection.exportedInterface = NSXPCInterface(with: InferenceServiceProtocol.self)
        connection.exportedObject = InferenceService()
        connection.resume()
        return true
    }
}

@main
struct InferenceExtension: AppExtension {
    init() { trace("extension initialized") }
    @AppExtensionPoint.Bind var extensionPoint: AppExtensionPoint {
        AppExtensionPoint.Identifier(host: "com.zhaomian.oslab.ios", name: "FaceInference")
    }

    var configuration: some AppExtensionConfiguration {
        trace("configuration requested")
        return InferenceConfiguration()
    }
}
