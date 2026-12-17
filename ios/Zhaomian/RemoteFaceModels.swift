import CoreVideo
import ExtensionFoundation
import Foundation

@available(iOS 26.0, *)
extension AppExtensionPoint {
    @Definition static var zhaomianInference: AppExtensionPoint {
        Name("FaceInference")
    }
}

// XPC callbacks can arrive after a timeout. Only the first result may win.
private final class IPCResult<Value>: @unchecked Sendable {
    private let lock = NSLock()
    private let semaphore = DispatchSemaphore(value: 0)
    private var result: Result<Value, Error>?

    @discardableResult func finish(_ value: Result<Value, Error>) -> Bool {
        lock.lock()
        guard result == nil else { lock.unlock(); return false }
        result = value
        lock.unlock()
        semaphore.signal()
        return true
    }

    func wait(seconds: Double) throws -> Value {
        if semaphore.wait(timeout: .now() + seconds) == .timedOut {
            finish(.failure(ModelError.invalid("推理进程响应超时，请点重试检测重新连接。")))
        }
        lock.lock()
        let value = result!
        lock.unlock()
        return try value.get()
    }
}

@available(iOS 26.0, *)
private final class InferenceConnection {
    let monitor: AppExtensionPoint.Monitor
    let process: AppExtensionProcess
    let connection: NSXPCConnection

    init(monitor: AppExtensionPoint.Monitor, process: AppExtensionProcess, connection: NSXPCConnection) {
        self.monitor = monitor
        self.process = process
        self.connection = connection
    }

    func close() { connection.invalidate(); process.invalidate() }
    deinit { close() }
}

@available(iOS 26.0, *)
final class RemoteFaceModels: FrameAnalyzing {
    private var channel: InferenceConnection?
    private let threads: Int
    private var joint: Bool
    private var requestID = 0

    // Called only on the camera analysis queue, never on the main/UI thread.
    init(threads: Int, joint: Bool) throws {
        self.threads = threads
        self.joint = joint
        let result = IPCResult<InferenceConnection>()
        Task { @MainActor in
            var stage = "发现推理扩展"
            do {
                let monitor = try await AppExtensionPoint.Monitor(appExtensionPoint: .zhaomianInference)
                guard let identity = monitor.identities.first(where: {
                    $0.bundleIdentifier == "com.zhaomian.oslab.ios.inference"
                }) else {
                    throw ModelError.invalid("未找到已启用的推理扩展，请重新安装应用或切回单进程。")
                }
                stage = "启动推理进程"
                let process = try await AppExtensionProcess(configuration: .init(appExtensionIdentity: identity))
                do {
                    stage = "建立推理连接"
                    let connection = try process.makeXPCConnection()
                    connection.remoteObjectInterface = NSXPCInterface(with: InferenceServiceProtocol.self)
                    connection.resume()
                    let channel = InferenceConnection(monitor: monitor, process: process, connection: connection)
                    if !result.finish(.success(channel)) { channel.close() }
                } catch { process.invalidate(); throw error }
            } catch {
                result.finish(.failure(ModelError.invalid("\(stage)失败：\(error)")))
            }
        }
        channel = try result.wait(seconds: 20)
        do {
            _ = try exchange(.init(command: .configure, requestID: 0, threads: threads, joint: joint,
                                   timestamp: ProcessInfo.processInfo.systemUptime, pixels: nil))
        } catch { close(); throw error }
    }

    private func exchange(_ request: InferenceRequest) throws -> InferenceReply {
        guard let channel else { throw ModelError.invalid("推理进程已断开，请点重试检测。") }
        let result = IPCResult<Data>()
        guard let proxy = channel.connection.remoteObjectProxyWithErrorHandler({ error in
            result.finish(.failure(error))
        }) as? InferenceServiceProtocol else { throw ModelError.invalid("无法建立推理进程通信接口") }
        proxy.process(try encodeIPC(request)) { data, error in
            if let data { result.finish(.success(data)) }
            else { result.finish(.failure(ModelError.invalid(error ?? "推理进程未返回结果"))) }
        }
        do {
            let reply = try PropertyListDecoder().decode(InferenceReply.self, from: result.wait(seconds: 20))
            guard reply.requestID == request.requestID, reply.processID > 0,
                  reply.processID != ProcessInfo.processInfo.processIdentifier else {
                throw ModelError.invalid("IPC 请求编号或推理进程 PID 异常")
            }
            return reply
        } catch { close(); throw error }
    }

    func analyze(_ buffer: CVPixelBuffer, at time: TimeInterval, joint: Bool,
                 purpose: AnalysisPurpose = .live) throws -> AnalyzedFrame {
        guard joint == self.joint else { throw ModelError.invalid("推理会话配置不一致") }
        requestID += 1
        let start = ProcessInfo.processInfo.systemUptime
        let pixels = try FramePixels(buffer)
        let reply = try exchange(.init(command: .analyze, requestID: requestID, threads: threads,
                                       joint: joint, timestamp: time, pixels: pixels, purpose: purpose))
        guard var frame = reply.frame else { throw ModelError.invalid("推理进程没有返回画面分析结果") }
        frame.execution = InferenceExecution(processID: reply.processID, requestID: requestID,
            roundTripMs: (ProcessInfo.processInfo.systemUptime - start) * 1000, serviceMs: reply.serviceMs)
        return frame
    }

    func prepareLiveSession(joint: Bool) throws {
        requestID += 1
        _ = try exchange(.init(command: .configure, requestID: requestID, threads: threads, joint: joint,
                               timestamp: ProcessInfo.processInfo.systemUptime, pixels: nil))
        self.joint = joint
    }

    func close() { channel?.close(); channel = nil }
    deinit { close() }

    #if DEBUG
    func verificationOutputs() throws -> [[Float]] {
        let reply = try exchange(.init(command: .modelOutputsForVerification, requestID: requestID + 1,
                                       threads: threads, joint: joint,
                                       timestamp: ProcessInfo.processInfo.systemUptime, pixels: nil))
        guard let outputs = reply.verificationOutputs else { throw ModelError.invalid("验证输出为空") }
        return outputs
    }

    func terminateForVerification() throws {
        _ = try exchange(.init(command: .terminateForVerification, requestID: requestID + 1,
                               threads: threads, joint: joint,
                               timestamp: ProcessInfo.processInfo.systemUptime, pixels: nil))
    }
    #endif
}
