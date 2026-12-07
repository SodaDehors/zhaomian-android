#if DEBUG
import CoreVideo
import Foundation

enum IPCVerification {
    @MainActor static func runIfRequested() async {
        guard ProcessInfo.processInfo.arguments.contains("--verify-ipc") else { return }
        let report = await Task.detached(priority: .userInitiated) { () -> Data in
            var result: [String: Any] = ["host_pid": ProcessInfo.processInfo.processIdentifier,
                "timestamp": ISO8601DateFormatter().string(from: Date()),
                "detector_input_side": FaceModels.detectorInputSide]
            do {
                guard #available(iOS 26.0, *) else { throw ModelError.invalid("iOS 26 required") }
                var buffer: CVPixelBuffer?
                guard CVPixelBufferCreate(kCFAllocatorDefault, 640, 480, kCVPixelFormatType_32BGRA,
                                          nil, &buffer) == kCVReturnSuccess, let buffer else {
                    throw ModelError.invalid("Unable to create verification frame")
                }
                CVPixelBufferLockBaseAddress(buffer, [])
                if let base = CVPixelBufferGetBaseAddress(buffer) {
                    memset(base, 127, CVPixelBufferGetDataSize(buffer))
                }
                CVPixelBufferUnlockBaseAddress(buffer, [])

                let local = try FaceModels(threads: 1)
                try local.prepareJoint()
                let baseline = try local.analyze(buffer, at: ProcessInfo.processInfo.systemUptime, joint: true)
                let expectedOutputs = try local.verificationOutputs()
                let remote = try RemoteFaceModels(threads: 1, joint: true)
                defer { remote.close() }
                var samples: [[String: Any]] = []
                var originalPID: Int32 = 0
                for request in 1...3 {
                    let frame = try remote.analyze(buffer, at: ProcessInfo.processInfo.systemUptime, joint: true)
                    guard let execution = frame.execution, execution.requestID == request,
                          frame.faces.count == baseline.faces.count,
                          frame.modelTimes[0].map({ $0 > 0 }) == true else {
                        throw ModelError.invalid("IPC inference or request sequence mismatch")
                    }
                    originalPID = execution.processID
                    samples.append(["request_id": execution.requestID, "worker_pid": execution.processID,
                                    "round_trip_ms": execution.roundTripMs ?? -1,
                                    "service_ms": execution.serviceMs ?? -1,
                                    "detector_ms": frame.modelTimes[0] ?? -1,
                                    "faces": frame.faces.count])
                }
                let modelOutputs = try remote.verificationOutputs()
                guard modelOutputs.map(\.count) == expectedOutputs.map(\.count),
                      modelOutputs.count == 2, modelOutputs[0].count == 3, modelOutputs[1].count == 512,
                      modelOutputs.allSatisfy({ $0.allSatisfy(\.isFinite) }) else {
                    throw ModelError.invalid("活体或特征模型输出维度不符")
                }
                let maxDifference = zip(modelOutputs.flatMap { $0 }, expectedOutputs.flatMap { $0 })
                    .map { abs($0 - $1) }.max() ?? .infinity
                guard maxDifference.isFinite, maxDifference < 0.0001 else {
                    throw ModelError.invalid("跨进程模型输出与单进程基线不一致")
                }
                result["model_output_max_difference"] = maxDifference
                result["model_output_counts"] = modelOutputs.map(\.count)
                for _ in 0..<30 {
                    let frame = try remote.analyze(buffer, at: ProcessInfo.processInfo.systemUptime, joint: true)
                    guard frame.execution?.processID == originalPID else {
                        throw ModelError.invalid("连续推理期间子进程发生变化")
                    }
                    _ = try remote.verificationOutputs()
                }
                result["sustained_frames"] = 30
                result["liveness_and_feature_runs"] = 31
                var disconnected = false
                do { try remote.terminateForVerification() }
                catch { disconnected = true; result["disconnect_error"] = error.localizedDescription }
                guard disconnected else { throw ModelError.invalid("Unexpectedly survived worker termination") }
                let recovered = try RemoteFaceModels(threads: 2, joint: true)
                defer { recovered.close() }
                let frame = try recovered.analyze(buffer, at: ProcessInfo.processInfo.systemUptime, joint: true)
                guard let execution = frame.execution, execution.processID != originalPID,
                      frame.faces.count == baseline.faces.count else {
                    throw ModelError.invalid("Worker restart did not recover inference")
                }
                result["samples"] = samples
                result["recovered_worker_pid"] = execution.processID
                result["recovered_threads"] = 2
                result["models_loaded"] = 3
                result["baseline_faces"] = baseline.faces.count
                result["passed"] = true
            } catch {
                result["passed"] = false
                result["error"] = error.localizedDescription
                result["diagnostic"] = String(reflecting: error)
                result["error_info"] = String(describing: (error as NSError).userInfo)
            }
            return (try? JSONSerialization.data(withJSONObject: result, options: [.prettyPrinted, .sortedKeys])) ?? Data()
        }.value
        do {
            let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            try report.write(to: documents.appendingPathComponent("ipc-verification.json"), options: .atomic)
            print("IPC_VERIFICATION " + String(decoding: report, as: UTF8.self))
        } catch { print("IPC_VERIFICATION_WRITE_ERROR \(error)") }
    }
}
#endif
