import CoreVideo
import ImageIO
import PhotosUI
import SwiftUI
import UIKit
import UniformTypeIdentifiers

enum ImageTool: String, Identifiable {
    case recognition, benchmark
    var id: Self { self }
    var title: String { self == .recognition ? "图片识别" : "一键性能对比" }
}

struct PhotoAsset {
    let image: UIImage
    let buffer: CVPixelBuffer

    init(data: Data) throws {
        guard data.count <= 32 * 1024 * 1024,
              let source = CGImageSourceCreateWithData(data as CFData, nil),
              let thumbnail = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: 640,
                kCGImageSourceShouldCacheImmediately: true
              ] as CFDictionary) else {
            throw ModelError.invalid("图片无法读取，或文件超过 32 MB。请换一张图片。")
        }
        image = UIImage(cgImage: thumbnail)
        let width = thumbnail.width, height = thumbnail.height
        var output: CVPixelBuffer?
        guard CVPixelBufferCreate(kCFAllocatorDefault, width, height, kCVPixelFormatType_32BGRA,
                                  nil, &output) == kCVReturnSuccess, let output else {
            throw ModelError.invalid("无法准备图片缓冲区")
        }
        CVPixelBufferLockBaseAddress(output, [])
        defer { CVPixelBufferUnlockBaseAddress(output, []) }
        guard let context = CGContext(data: CVPixelBufferGetBaseAddress(output), width: width, height: height,
            bitsPerComponent: 8, bytesPerRow: CVPixelBufferGetBytesPerRow(output),
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue) else {
            throw ModelError.invalid("无法解码图片像素")
        }
        context.translateBy(x: 0, y: CGFloat(height))
        context.scaleBy(x: 1, y: -1)
        UIGraphicsPushContext(context)
        image.draw(in: CGRect(x: 0, y: 0, width: width, height: height))
        UIGraphicsPopContext()
        buffer = output
    }
}

struct BenchmarkRow: Identifiable {
    let mode: InferenceMode
    let threads: Int
    var samples: [String] = []
    var times: [Double] = []
    var error: String?
    var id: String { "\(mode.rawValue)-\(threads)" }
    var mean: Double? { times.isEmpty ? nil : times.reduce(0, +) / Double(times.count) }
    var p95: Double? {
        let sorted = times.sorted()
        return sorted.isEmpty ? nil : sorted[Int(ceil(Double(sorted.count) * 0.95)) - 1]
    }
    var label: String { "\(mode.rawValue) · \(threads) 线程" }
}

private enum ImageWorkResult {
    case photo(AnalyzedFrame, String, Double)
    case benchmark([BenchmarkRow])
}

@MainActor
final class ImageToolsModel: ObservableObject {
    @Published var asset: PhotoAsset?
    @Published var frame: AnalyzedFrame?
    @Published var message = "选择一张清晰、完整的单人正脸照片。图片仅在本机内存中处理。"
    @Published var busy = false
    @Published var progress = ""
    @Published var rows: [BenchmarkRow] = []
    private var task: Task<Void, Never>?
    private var work: Task<ImageWorkResult, Error>?
    private var generation = UUID()

    var csv: String {
        let header = "mode,threads,sample,latency_ms,scrfd_ms,minifas_ms,edgeface_ms,host_pid,worker_pid,ipc_request_id,ipc_round_trip_ms,detector_input_side"
        return ([header] + rows.flatMap(\.samples)).joined(separator: "\n") + "\n"
    }

    func cancel() {
        generation = UUID()
        task?.cancel()
        work?.cancel()
        busy = false
        progress = "已停止"
    }

    func load(_ selection: PhotosPickerItem, tool: ImageTool, mode: InferenceMode, threads: Int) {
        cancel()
        let token = generation
        busy = true
        frame = nil
        rows = []
        asset = nil
        progress = "正在读取图片…"
        task = Task {
            do {
                guard let data = try await selection.loadTransferable(type: Data.self) else {
                    throw ModelError.invalid("没有读到图片数据，请重试。")
                }
                let decoded = try await Task.detached { try PhotoAsset(data: data) }.value
                guard !Task.isCancelled, generation == token else { return }
                asset = decoded
                busy = false
                progress = "图片已就绪"
                if tool == .recognition { run(tool: tool, mode: mode, threads: threads) }
            } catch {
                guard generation == token else { return }
                busy = false
                message = error.localizedDescription
            }
        }
    }

    func run(tool: ImageTool, mode: InferenceMode, threads: Int) {
        guard let asset, !busy else { return }
        cancel()
        let token = generation
        busy = true
        rows = []
        frame = nil
        progress = tool == .benchmark ? "正在准备四组测试…" : "正在识别图片…"
        let worker = Task.detached(priority: .userInitiated) { [self] () throws -> ImageWorkResult in
            func backend(_ mode: InferenceMode, _ threads: Int) throws -> FrameAnalyzing {
                try Task.checkCancellation()
                if mode == .dual {
                    guard #available(iOS 26.0, *) else { throw ModelError.invalid("此系统不支持双进程") }
                    return try RemoteFaceModels(threads: threads, joint: true)
                }
                let local = try FaceModels(threads: threads)
                try local.prepareJoint()
                return local
            }
            if tool == .recognition {
                let models = try backend(mode, threads)
                defer { models.close() }
                try Task.checkCancellation()
                let start = ProcessInfo.processInfo.systemUptime
                var result = try models.analyze(asset.buffer, at: start, joint: true, purpose: .photo)
                let elapsed = (ProcessInfo.processInfo.systemUptime - start) * 1000
                let detail: String
                if let embedding = result.embedding {
                    detail = try matchDetail(embedding, TemplateStore().load())
                        .replacingOccurrences(of: "活体达到实验阈值 · ", with: "")
                        .replacingOccurrences(of: "实验匹配：", with: "图片匹配：")
                } else { detail = result.detail ?? "未提取到可匹配的人脸特征" }
                result.embedding = nil
                return .photo(result, detail, elapsed)
            }
            var results: [BenchmarkRow] = []
            for mode in InferenceMode.allCases {
                for count in [1, 2] {
                    try Task.checkCancellation()
                    var row = BenchmarkRow(mode: mode, threads: count)
                    do {
                        let models = try backend(mode, count)
                        defer { models.close() }
                        for iteration in 0..<12 {
                            try Task.checkCancellation()
                            let start = ProcessInfo.processInfo.systemUptime
                            let result = try autoreleasepool {
                                try models.analyze(asset.buffer, at: start, joint: true, purpose: .benchmark)
                            }
                            let elapsed = (ProcessInfo.processInfo.systemUptime - start) * 1000
                            guard result.faces.count == 1, result.modelTimes.allSatisfy({ ($0 ?? 0) > 0 }) else {
                                throw ModelError.invalid("需完整单人正脸，才能比较三模型。请换一张图片。")
                            }
                            if iteration >= 2 {
                                row.times.append(elapsed)
                                let execution = result.execution
                                let values = [elapsed] + result.modelTimes.map { $0 ?? 0 }
                                let numbers = values.map { String(format: "%.6f", locale: Locale(identifier: "en_US_POSIX"), $0) }
                                row.samples.append(([mode == .dual ? "dual" : "single", String(count), String(iteration - 1)]
                                    + numbers + [String(ProcessInfo.processInfo.processIdentifier),
                                        String(execution?.processID ?? ProcessInfo.processInfo.processIdentifier),
                                        execution.map { String($0.requestID) } ?? "",
                                        execution?.roundTripMs.map { String(format: "%.6f", locale: Locale(identifier: "en_US_POSIX"), $0) } ?? "",
                                        String(FaceModels.detectorInputSide)]).joined(separator: ","))
                            }
                            let message = "\(row.label) · \(iteration < 2 ? "预热 \(iteration + 1)/2" : "测试 \(iteration - 1)/10")"
                            await MainActor.run {
                                guard self.generation == token else { return }
                                self.progress = message
                            }
                        }
                    } catch is CancellationError { throw CancellationError() }
                    catch { row.error = error.localizedDescription; row.times = []; row.samples = [] }
                    results.append(row)
                    let finished = results
                    await MainActor.run {
                        guard self.generation == token else { return }
                        self.rows = finished
                    }
                }
            }
            return .benchmark(results)
        }
        work = worker
        task = Task {
            do {
                let result = try await worker.value
                guard !Task.isCancelled, generation == token else { return }
                switch result {
                case let .photo(result, detail, elapsed):
                    frame = result
                    message = "\(detail)\n检测 \(result.faces.count) 张人脸 · \(Int(elapsed.rounded())) ms · \(mode.rawValue) · \(threads) 线程"
                case .benchmark(let results):
                    rows = results
                    if let fastest = results.filter({ $0.error == nil }).min(by: { ($0.mean ?? .infinity) < ($1.mean ?? .infinity) }) {
                        message = "本轮 \(fastest.label) 平均耗时最低。结果受温度和后台负载影响，可重复测试。"
                    } else { message = "本轮没有完成有效对比，请查看各组原因并更换图片。" }
                }
                busy = false
                progress = "已完成"
            } catch {
                guard generation == token else { return }
                busy = false
                message = error.localizedDescription
            }
        }
    }
}

struct ImageToolsView: View {
    let tool: ImageTool
    let mode: InferenceMode
    let threads: Int
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @StateObject private var model = ImageToolsModel()
    @State private var selection: PhotosPickerItem?
    @State private var exporting = false

    var body: some View {
        let hasImage = model.asset != nil
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    Text(tool == .benchmark
                        ? "四组使用同一张图片；每组预热 2 次、计时 10 次。检测输入 320×320，执行三模型，不含选图与模型加载时间。"
                        : "从已授权的本地模板中匹配。请选择清晰、完整的单人正脸照片。")
                        .font(.subheadline).foregroundStyle(.secondary)
                    Text("图片测试 · 不作活体判断 · 不保存图片或新增模板")
                        .font(.caption).foregroundStyle(.secondary)
                    PhotosPicker(selection: $selection, matching: .images, photoLibrary: .shared()) {
                        Label(hasImage ? "更换图片" : "选择图片", systemImage: "photo.on.rectangle")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent).disabled(model.busy)
                    if let asset = model.asset {
                        PhotoPreview(image: asset.image, frame: model.frame)
                        if !model.busy {
                            Button(tool == .benchmark ? "开始四组对比" : "重新识别") {
                                model.run(tool: tool, mode: mode, threads: threads)
                            }.buttonStyle(.borderedProminent)
                        }
                    }
                    if model.busy {
                        HStack { ProgressView(); Text(model.progress).font(.subheadline) }
                        Button("停止测试") { model.cancel() }
                    }
                    Text(model.message).font(.subheadline).textSelection(.enabled)
                    ForEach(model.rows) { row in
                        VStack(alignment: .leading, spacing: 8) {
                            Text(row.label).font(.headline)
                            if let error = row.error { Text(error).font(.subheadline).foregroundStyle(.secondary) }
                            else {
                                Text("平均 \(number(row.mean)) ms  ·  P95 \(number(row.p95)) ms")
                                Text("每秒可分析约 \(number(row.mean.map { 1000 / $0 })) 次 · \(row.times.count) 次样本")
                                    .font(.caption).foregroundStyle(.secondary)
                            }
                        }.padding().frame(maxWidth: .infinity, alignment: .leading)
                            .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16))
                    }
                    if !model.busy, !model.rows.flatMap(\.samples).isEmpty {
                        Button { exporting = true } label: {
                            Label("导出本轮 CSV", systemImage: "square.and.arrow.up")
                        }
                        Text("每秒分析次数是固定图片串行吞吐，不是相机预览 FPS。P95 表示 95% 的样本耗时不超过此值，越低越好。")
                            .font(.caption).foregroundStyle(.secondary)
                    }
                }.padding(20)
            }
            .background(Color(.systemGroupedBackground))
            .navigationTitle(tool.title).navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("完成") { model.cancel(); dismiss() } } }
        }
        .onChange(of: selection) { _, item in
            if let item { model.load(item, tool: tool, mode: mode, threads: threads) }
        }
        .onChange(of: phase) { _, value in if value != .active { model.cancel() } }
        .onDisappear { model.cancel() }
        .fileExporter(isPresented: $exporting, document: CSVFile(text: model.csv),
                      contentType: .commaSeparatedText, defaultFilename: "zhaomian-benchmark") { result in
            if case .failure(let error) = result { model.message = "导出失败：\(error.localizedDescription)" }
        }
    }

    private func number(_ value: Double?) -> String { value.map { String(format: "%.1f", $0) } ?? "—" }
}

private struct PhotoPreview: View {
    let image: UIImage
    let frame: AnalyzedFrame?
    var body: some View {
        Image(uiImage: image).resizable().scaledToFit()
            .overlay {
                GeometryReader { geometry in
                    Canvas { context, size in
                        guard let frame else { return }
                        let scale = min(size.width / frame.size.width, size.height / frame.size.height)
                        let transform = CGAffineTransform(a: scale, b: 0, c: 0, d: scale,
                            tx: (size.width - frame.size.width * scale) / 2,
                            ty: (size.height - frame.size.height * scale) / 2)
                        for face in frame.faces {
                            context.stroke(Path(face.box.applying(transform)), with: .color(.green), lineWidth: 2)
                            for point in face.points {
                                let p = point.applying(transform)
                                context.fill(Path(ellipseIn: CGRect(x: p.x - 2, y: p.y - 2, width: 4, height: 4)), with: .color(.green))
                            }
                        }
                    }
                }
            }.clipShape(RoundedRectangle(cornerRadius: 16))
    }
}
