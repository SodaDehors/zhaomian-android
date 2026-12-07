import CoreVideo
import Foundation

enum InferenceMode: String, CaseIterable, Identifiable, Codable {
    case single = "单进程"
    case dual = "双进程"
    var id: Self { self }
    static var supportsDual: Bool {
        if #available(iOS 26.0, *) { return true }
        return false
    }
}

enum AnalysisPurpose: String, Codable { case live, photo, benchmark }

struct InferenceExecution: Codable {
    let processID: Int32
    let requestID: Int
    let roundTripMs: Double?
    let serviceMs: Double?
}

@objc(ZhaomianInferenceService)
protocol InferenceServiceProtocol {
    func process(_ request: Data, withReply reply: @escaping (Data?, String?) -> Void)
}

struct InferenceRequest: Codable {
    enum Command: String, Codable {
        case configure, analyze
        #if DEBUG
        case terminateForVerification, modelOutputsForVerification
        #endif
    }
    let command: Command
    let requestID: Int
    let threads: Int
    let joint: Bool
    let timestamp: TimeInterval
    let pixels: FramePixels?
    var purpose: AnalysisPurpose = .live
}

struct InferenceReply: Codable {
    let requestID: Int
    let processID: Int32
    let serviceMs: Double
    let frame: AnalyzedFrame?
    var verificationOutputs: [[Float]]? = nil
}

struct FramePixels: Codable {
    let width: Int
    let height: Int
    let bytes: Data

    init(_ buffer: CVPixelBuffer) throws {
        guard CVPixelBufferGetPixelFormatType(buffer) == kCVPixelFormatType_32BGRA,
              CVPixelBufferLockBaseAddress(buffer, .readOnly) == kCVReturnSuccess else {
            throw ModelError.invalid("无法读取待发送的相机帧")
        }
        defer { CVPixelBufferUnlockBaseAddress(buffer, .readOnly) }
        let width = CVPixelBufferGetWidth(buffer)
        let height = CVPixelBufferGetHeight(buffer)
        self.width = width
        self.height = height
        guard (1...2048).contains(width), (1...2048).contains(height),
              let base = CVPixelBufferGetBaseAddress(buffer) else {
            throw ModelError.invalid("相机帧尺寸异常")
        }
        let stride = CVPixelBufferGetBytesPerRow(buffer)
        var packed = Data(count: width * height * 4)
        packed.withUnsafeMutableBytes { destination in
            guard let address = destination.baseAddress else { return }
            for row in 0..<height {
                memcpy(address.advanced(by: row * width * 4), base.advanced(by: row * stride), width * 4)
            }
        }
        bytes = packed
    }

    func buffer() throws -> CVPixelBuffer {
        guard (1...2048).contains(width), (1...2048).contains(height), bytes.count == width * height * 4 else {
            throw ModelError.invalid("IPC 帧数据尺寸不符")
        }
        var result: CVPixelBuffer?
        guard CVPixelBufferCreate(kCFAllocatorDefault, width, height, kCVPixelFormatType_32BGRA,
                                  nil, &result) == kCVReturnSuccess, let result,
              CVPixelBufferLockBaseAddress(result, []) == kCVReturnSuccess else {
            throw ModelError.invalid("推理进程无法创建图像缓冲区")
        }
        defer { CVPixelBufferUnlockBaseAddress(result, []) }
        guard let base = CVPixelBufferGetBaseAddress(result) else {
            throw ModelError.invalid("推理进程无法访问图像缓冲区")
        }
        let stride = CVPixelBufferGetBytesPerRow(result)
        bytes.withUnsafeBytes { source in
            guard let address = source.baseAddress else { return }
            for row in 0..<height {
                memcpy(base.advanced(by: row * stride), address.advanced(by: row * width * 4), width * 4)
            }
        }
        return result
    }
}

func encodeIPC<T: Encodable>(_ value: T) throws -> Data {
    let encoder = PropertyListEncoder()
    encoder.outputFormat = .binary
    return try encoder.encode(value)
}
