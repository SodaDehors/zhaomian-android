#if DEBUG
import AVFoundation
import ImageIO
import UIKit

enum FeatureVerification {
    @MainActor static func runIfRequested() async {
        guard ProcessInfo.processInfo.arguments.contains("--verify-image-tools") else { return }
        var report: [String: Any] = ["timestamp": ISO8601DateFormatter().string(from: Date())]
        do {
            // An asymmetric image catches accidental vertical flips during BGRA conversion.
            let format = UIGraphicsImageRendererFormat()
            format.scale = 1
            let image = UIGraphicsImageRenderer(size: CGSize(width: 8, height: 12), format: format).image { context in
                UIColor.red.setFill(); context.fill(CGRect(x: 0, y: 0, width: 8, height: 6))
                UIColor.blue.setFill(); context.fill(CGRect(x: 0, y: 6, width: 8, height: 6))
            }
            let asset = try PhotoAsset(data: image.pngData()!)
            let pixels = try FramePixels(asset.buffer)
            guard pixels.bytes[2] > 240, pixels.bytes[0] < 10,
                  pixels.bytes[(pixels.height - 1) * pixels.width * 4] > 240 else {
                throw ModelError.invalid("图片像素方向不正确")
            }
            let rotatedData = NSMutableData()
            guard let destination = CGImageDestinationCreateWithData(rotatedData, "public.jpeg" as CFString, 1, nil) else {
                throw ModelError.invalid("无法创建方向测试图片")
            }
            CGImageDestinationAddImage(destination, image.cgImage!, [kCGImagePropertyOrientation: 6] as CFDictionary)
            guard CGImageDestinationFinalize(destination) else { throw ModelError.invalid("方向测试图片编码失败") }
            let rotated = try PhotoAsset(data: rotatedData as Data)
            guard rotated.image.size == CGSize(width: 12, height: 8) else { throw ModelError.invalid("EXIF 方向未校正") }
            report["pixel_orientation_passed"] = true

            guard let fixture = Bundle.main.url(forResource: "verification-face", withExtension: "jpg") else {
                throw ModelError.invalid("缺少可选的 Debug 测试照片")
            }
            let portrait = try PhotoAsset(data: Data(contentsOf: fixture))
            let model = ImageToolsModel()
            model.asset = portrait
            model.run(tool: .recognition, mode: .single, threads: 1)
            try await wait(model)
            guard let frame = model.frame, frame.faces.count == 1, frame.modelTimes[1] == nil,
                  (frame.modelTimes[2] ?? 0) > 0, frame.embedding == nil else {
                throw ModelError.invalid("图片匹配或静态模式隔离未通过：\(model.message)")
            }
            report["photo_faces"] = frame.faces.count
            report["photo_skips_liveness"] = true
            model.run(tool: .benchmark, mode: .single, threads: 1)
            try await wait(model)
            guard model.rows.count == 4, model.rows.allSatisfy({ $0.error == nil && $0.times.count == 10 }) else {
                throw ModelError.invalid("四组测试未完成：\(model.rows.compactMap(\.error))")
            }
            let lines = model.csv.split(separator: "\n")
            guard lines.count == 41, lines.allSatisfy({ $0.split(separator: ",", omittingEmptySubsequences: false).count == 12 }) else {
                throw ModelError.invalid("性能 CSV 列或样本数量不正确")
            }
            report["groups"] = model.rows.map { ["mode": $0.mode.rawValue, "threads": $0.threads,
                "samples": $0.times.count, "mean_ms": $0.mean ?? -1, "p95_ms": $0.p95 ?? -1] as [String: Any] }
            let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            try Data(model.csv.utf8).write(to: documents.appendingPathComponent("feature-benchmark.csv"), options: .atomic)
            model.run(tool: .benchmark, mode: .single, threads: 1)
            model.cancel()
            guard !model.busy else { throw ModelError.invalid("停止测试失败") }
            report["cancel_passed"] = true

            let camera = CameraModel()
            var cameras: [[String: Any]] = []
            for facing in [CameraFacing.front, .back, .front] {
                camera.start(joint: false, threads: 1, facing: facing)
                let deadline = ProcessInfo.processInfo.systemUptime + 15
                while camera.frame == nil && ProcessInfo.processInfo.systemUptime < deadline {
                    try await Task.sleep(nanoseconds: 100_000_000)
                }
                guard let frame = camera.frame,
                      let device = (camera.session.inputs.first as? AVCaptureDeviceInput)?.device,
                      device.position == facing.position else {
                    camera.stop()
                    throw ModelError.invalid("\(facing.label)切换或检测失败")
                }
                cameras.append(["facing": facing.rawValue, "width": frame.size.width, "height": frame.size.height])
                camera.stop()
            }
            report["cameras"] = cameras
            report["passed"] = true
        } catch { report["passed"] = false; report["error"] = error.localizedDescription }
        let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        if let data = try? JSONSerialization.data(withJSONObject: report, options: [.prettyPrinted, .sortedKeys]) {
            try? data.write(to: documents.appendingPathComponent("feature-verification.json"), options: .atomic)
            print("FEATURE_VERIFICATION " + String(decoding: data, as: UTF8.self))
        }
    }

    @MainActor private static func wait(_ model: ImageToolsModel) async throws {
        let deadline = ProcessInfo.processInfo.systemUptime + 120
        while model.busy && ProcessInfo.processInfo.systemUptime < deadline {
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        if model.busy { model.cancel(); throw ModelError.invalid("图片工具验证超时") }
    }
}
#endif
