import CoreGraphics
import CoreVideo
import CryptoKit
import Foundation
import onnxruntime_objc

enum ModelFile: String, CaseIterable, Identifiable {
    case detector = "det_500m", liveness = "minifasnet_v2", recognizer = "edgeface_xxs"
    var id: String { rawValue }
    var filename: String { rawValue + ".onnx" }

    private var expected: (Int, String) {
        switch self {
        case .detector: return (2524817, "5e4447f50245bbd7966bd6c0fa52938c61474a04ec7def48753668a9d8b4ea3a")
        case .liveness: return (1744116, "d7b3cd9ba8a7ceb13baa8c4720902e27ca3112eff52f926c08804af6b6eecc7b")
        case .recognizer: return (5133128, "dc674de4cbc77fa0bf9a82d5149558ab8581d82a2cd3bb60f28fd1a5d3ff8a2f")
        }
    }

    func verifiedURL() throws -> URL {
        guard let url = Bundle.main.url(forResource: rawValue, withExtension: "onnx", subdirectory: "Models") else {
            throw ModelError.missing(filename)
        }
        let data = try Data(contentsOf: url, options: .mappedIfSafe)
        let digest = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
        guard data.count == expected.0, digest == expected.1 else { throw ModelError.changed(filename) }
        return url
    }
}

private final class ModelSession {
    private let session: ORTSession
    private let input: String
    private let outputs: [String]

    init(_ file: ModelFile, env: ORTEnv, threads: Int32) throws {
        let options = try ORTSessionOptions()
        try options.setIntraOpNumThreads(threads)
        let runtime = try ORTSession(env: env, modelPath: file.verifiedURL().path, sessionOptions: options)
        let names = try runtime.inputNames()
        guard names.count == 1, let name = names.first else {
            throw ModelError.invalid("\(file.filename) 输入数量异常")
        }
        session = runtime
        input = name
        outputs = try runtime.outputNames()
    }

    func run(_ values: [Float], side: Int) throws -> [[Float]] {
        let bytes = values.withUnsafeBufferPointer { buffer in
            NSMutableData(bytes: buffer.baseAddress, length: buffer.count * MemoryLayout<Float>.stride)
        }
        let tensor = try ORTValue(tensorData: bytes, elementType: .float,
                                  shape: [1, 3, NSNumber(value: side), NSNumber(value: side)])
        let result = try session.run(withInputs: [input: tensor], outputNames: Set(outputs), runOptions: nil)
        return try outputs.map { name in
            guard let tensor = result[name] else { throw ModelError.invalid("缺少模型输出 \(name)") }
            let data = try tensor.tensorData()
            guard data.length.isMultiple(of: MemoryLayout<Float>.stride) else {
                throw ModelError.invalid("输出数据长度异常")
            }
            return Array(UnsafeBufferPointer(start: data.bytes.assumingMemoryBound(to: Float.self),
                                             count: data.length / MemoryLayout<Float>.stride))
        }
    }
}

private struct BGRAPixels {
    let bytes: UnsafePointer<UInt8>
    let width: Int
    let height: Int
    let stride: Int

    func tensor(side: Int, inverse: CGAffineTransform, bounds: CGRect, blueFirst: Bool,
                offset: Float, divisor: Float) -> [Float] {
        let area = side * side
        var result = [Float](repeating: -offset / divisor, count: area * 3)
        let minX = Int(bounds.minX), maxX = Int(bounds.maxX) - 1
        let minY = Int(bounds.minY), maxY = Int(bounds.maxY) - 1
        let order = blueFirst ? [0, 1, 2] : [2, 1, 0]
        for row in 0..<side {
            for col in 0..<side {
                let source = CGPoint(x: CGFloat(col) + 0.5, y: CGFloat(row) + 0.5).applying(inverse)
                guard bounds.contains(source) else { continue }
                let x = min(max(CGFloat(minX), source.x - 0.5), CGFloat(maxX))
                let y = min(max(CGFloat(minY), source.y - 0.5), CGFloat(maxY))
                let x0 = Int(x), y0 = Int(y)
                let x1 = min(x0 + 1, maxX), y1 = min(y0 + 1, maxY)
                let dx = Float(x - CGFloat(x0)), dy = Float(y - CGFloat(y0))
                let index = row * side + col
                for (channel, offsetInPixel) in order.enumerated() {
                    let a = Float(bytes[y0 * stride + x0 * 4 + offsetInPixel])
                    let b = Float(bytes[y0 * stride + x1 * 4 + offsetInPixel])
                    let c = Float(bytes[y1 * stride + x0 * 4 + offsetInPixel])
                    let d = Float(bytes[y1 * stride + x1 * 4 + offsetInPixel])
                    let top = a + dx * (b - a), bottom = c + dx * (d - c)
                    result[index + channel * area] = ((top + dy * (bottom - top)).rounded() - offset) / divisor
                }
            }
        }
        return result
    }
}

struct AnalyzedFrame: Codable {
    let size: CGSize
    let faces: [Detection]
    var detail: String?
    var embedding: [Float]?
    var modelTimes: [Double?]
    var execution: InferenceExecution? = nil
}

protocol FrameAnalyzing: AnyObject {
    func analyze(_ buffer: CVPixelBuffer, at time: TimeInterval, joint: Bool, purpose: AnalysisPurpose) throws -> AnalyzedFrame
    func prepareLiveSession(joint: Bool) throws
    func close()
}

extension FrameAnalyzing {
    func analyze(_ buffer: CVPixelBuffer, at time: TimeInterval, joint: Bool) throws -> AnalyzedFrame {
        try analyze(buffer, at: time, joint: joint, purpose: .live)
    }
}

final class FaceModels: FrameAnalyzing {
    // Use the same dynamic SCRFD input in both modes for comparable measurements.
    // A 640 input exceeds the generic iOS extension's memory budget on the test device.
    static let detectorInputSide = 320
    private let env: ORTEnv
    private let threads: Int32
    private let detectorSide: Int
    private let detector: ModelSession
    private var liveness: ModelSession?
    private var recognizer: ModelSession?
    private var gate = LiveGate()

    init(threads: Int, detectorSide: Int = FaceModels.detectorInputSide) throws {
        let environment = try ORTEnv(loggingLevel: .warning)
        let count = Int32(threads)
        env = environment
        self.threads = count
        self.detectorSide = detectorSide
        detector = try ModelSession(.detector, env: environment, threads: count)
    }

    func prepareJoint() throws {
        if liveness == nil { liveness = try ModelSession(.liveness, env: env, threads: threads) }
        if recognizer == nil { recognizer = try ModelSession(.recognizer, env: env, threads: threads) }
    }

    func prepareLiveSession(joint: Bool) throws {
        if joint { try prepareJoint() }
        gate = LiveGate()
    }

    func close() {}

    #if DEBUG
    func verificationOutputs() throws -> [[Float]] {
        try prepareJoint()
        guard let liveness, let recognizer else { throw ModelError.invalid("验证模型未加载") }
        let live = try liveness.run([Float](repeating: 127, count: 3 * 80 * 80), side: 80)
        let identity = try recognizer.run([Float](repeating: 0, count: 3 * 112 * 112), side: 112)
        return live + identity
    }
    #endif

    func analyze(_ buffer: CVPixelBuffer, at time: TimeInterval, joint: Bool,
                 purpose: AnalysisPurpose = .live) throws -> AnalyzedFrame {
        guard CVPixelBufferGetPixelFormatType(buffer) == kCVPixelFormatType_32BGRA,
              CVPixelBufferLockBaseAddress(buffer, .readOnly) == kCVReturnSuccess else {
            throw ModelError.invalid("无法读取相机帧")
        }
        defer { CVPixelBufferUnlockBaseAddress(buffer, .readOnly) }
        guard let address = CVPixelBufferGetBaseAddress(buffer) else {
            throw ModelError.invalid("相机图像或检测模型未就绪")
        }
        let pixels = BGRAPixels(bytes: address.assumingMemoryBound(to: UInt8.self),
                                width: CVPixelBufferGetWidth(buffer), height: CVPixelBufferGetHeight(buffer),
                                stride: CVPixelBufferGetBytesPerRow(buffer))
        let size = CGSize(width: pixels.width, height: pixels.height)
        let bounds = CGRect(origin: .zero, size: size)
        let scale = min(CGFloat(detectorSide) / size.width, CGFloat(detectorSide) / size.height)
        let input = pixels.tensor(side: detectorSide, inverse: .init(scaleX: 1 / scale, y: 1 / scale),
                                  bounds: bounds, blueFirst: false, offset: 127.5, divisor: 128)
        let (outputs, detectionMs) = try measured { try detector.run(input, side: detectorSide) }
        let faces = try decodeSCRFD(outputs, scale: scale, side: detectorSide)
        var frame = AnalyzedFrame(size: size, faces: faces, detail: nil, embedding: nil,
                                  modelTimes: [detectionMs, nil, nil])
        guard joint else { return frame }
        guard faces.count == 1, let face = faces.first else {
            gate = LiveGate()
            frame.detail = faces.isEmpty ? "等待正对镜头的人脸" : "请只保留一人在画面中"
            return frame
        }
        guard bounds.contains(face.box), face.box.width > 1, face.box.height > 1,
              face.points.allSatisfy({ bounds.contains($0) }) else {
            gate = LiveGate()
            frame.detail = "请将整张人脸移回取景框内"
            return frame
        }
        guard let liveness, let recognizer else { throw ModelError.invalid("联合推理模型未就绪") }
        if purpose != .photo {
        let crop = livenessCrop(face.box, width: pixels.width, height: pixels.height)
        let cropInverse = CGAffineTransform(a: crop.width / 80, b: 0, c: 0, d: crop.height / 80,
                                           tx: crop.minX, ty: crop.minY)
        let liveInput = pixels.tensor(side: 80, inverse: cropInverse, bounds: crop,
                                      blueFirst: true, offset: 0, divisor: 1)
        let (liveOutputs, livenessMs) = try measured { try liveness.run(liveInput, side: 80) }
        frame.modelTimes[1] = livenessMs
        guard liveOutputs.count == 1, let logits = liveOutputs.first, logits.count == 3,
              logits.allSatisfy(\.isFinite), let peak = logits.max() else {
            throw ModelError.invalid("MiniFASNet 输出异常")
        }
        let exponentials = logits.map { exp($0 - peak) }
        let total = exponentials.reduce(0, +)
        let live = exponentials[1] / total
        if purpose == .live && !gate.update(box: face.box, time: time, score: live, attack: max(exponentials[0], exponentials[2]) / total) {
            frame.detail = gate.count == 0 ? String(format: "活体未通过实验阈值 · %.3f", live) :
                "保持正对镜头 · 活体连续 \(gate.count)/3 帧"
            return frame
        }
        }

        let inverse = try sourceToArcFace(face.points).inverted()
        let identityInput = pixels.tensor(side: 112, inverse: inverse, bounds: bounds,
                                          blueFirst: false, offset: 127.5, divisor: 127.5)
        let (identityOutputs, featureMs) = try measured { try recognizer.run(identityInput, side: 112) }
        frame.modelTimes[2] = featureMs
        guard identityOutputs.count == 1, let raw = identityOutputs.first, raw.count == 512,
              raw.allSatisfy(\.isFinite) else { throw ModelError.invalid("EdgeFace 输出异常") }
        let length = sqrt(raw.reduce(0.0) { $0 + Double($1) * Double($1) })
        guard length.isFinite, length > 0 else { throw ModelError.invalid("EdgeFace 特征无法归一化") }
        frame.embedding = raw.map { Float(Double($0) / length) }
        frame.detail = purpose == .live ? "活体达到实验阈值" : "图片测试 · 不作活体判断"
        return frame
    }
}

private func measured<T>(_ work: () throws -> T) rethrows -> (T, Double) {
    let time = ProcessInfo.processInfo.systemUptime
    let value = try work()
    return (value, (ProcessInfo.processInfo.systemUptime - time) * 1000)
}
