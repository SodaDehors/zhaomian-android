import AVFoundation
import SwiftUI
import UIKit
import UniformTypeIdentifiers

@main
struct ZhaomianApp: App {
    var body: some Scene {
        WindowGroup {
            ZhaomianView().preferredColorScheme(.light)
                .task {
                    #if DEBUG
                    await IPCVerification.runIfRequested()
                    await FeatureVerification.runIfRequested()
                    #endif
                }
        }
    }
}

private enum Destination: String, CaseIterable, Identifiable {
    case scan = "识别", people = "注册", system = "系统"
    var id: Self { self }
    var title: String {
        switch self {
        case .scan: return "实时识别"
        case .people: return "人员注册"
        case .system: return "系统状态"
        }
    }
}

private enum Theme {
    private struct Tokens: Decodable {
        struct Navigation: Decodable {
            let selectedRadiusDp: CGFloat
            let itemHeightDp: CGFloat
            let labelSizeSp: CGFloat
        }
        let colors: [String: String]
        let navigation: Navigation
    }

    private static let tokens: Tokens? = {
        guard let url = Bundle.main.url(forResource: "tokens", withExtension: "json"),
              let data = try? Data(contentsOf: url) else { return nil }
        return try? JSONDecoder().decode(Tokens.self, from: data)
    }()

    static let tint = color("primary", 0x4335A6)
    static let soft = color("secondaryContainer", 0xEEEAFF)
    static let background = color("background", 0xFAFBFF)
    static let surface = color("surface", 0xFFFFFF)
    static let text = color("onSurface", 0x151A2D)
    static let detail = color("onSurfaceVariant", 0x515C76)
    static let border = color("line", 0xE2E6F2)
    static let camera = color("cameraBackground", 0x141D33)
    static let mint = Color(rgb: 0x86F3CC)
    static let navHeight = tokens?.navigation.itemHeightDp ?? 52
    static let navRadius = tokens?.navigation.selectedRadiusDp ?? 12
    static let navText = tokens?.navigation.labelSizeSp ?? 11

    private static func color(_ key: String, _ fallback: UInt32) -> Color {
        let hex = tokens?.colors[key]
        let value = hex.flatMap { UInt32($0.dropFirst(), radix: 16) }
        return Color(rgb: value ?? fallback)
    }
}

private extension Color {
    init(rgb: UInt32) {
        self.init(red: Double((rgb >> 16) & 255) / 255, green: Double((rgb >> 8) & 255) / 255,
                  blue: Double(rgb & 255) / 255)
    }
}

@MainActor
private struct ZhaomianView: View {
    @Environment(\.scenePhase) private var phase
    @StateObject private var camera = CameraModel()
    @State private var destination = Destination.scan
    @State private var paused = false
    @State private var joint = false
    @State private var threads = 2
    @State private var processMode = InferenceMode.single
    @State private var facing = CameraFacing.front
    @State private var imageTool: ImageTool?
    @State private var retry = 0
    @State private var enrollmentName: String?
    @State private var proposedName = ""
    @State private var consent = false
    @State private var showConsent = false
    @State private var templates: [FaceTemplate] = []
    @State private var templatesLoading = true
    @State private var storageError = false
    @State private var pendingDelete: FaceTemplate?
    @State private var enrollmentError: String?
    @State private var notice: String?
    @State private var showExperiments = false

    private struct CaptureRequest: Equatable {
        let joint: Bool
        let threads: Int
        let enrolling: Bool
        let retry: Int
        let mode: InferenceMode
        let facing: CameraFacing
    }

    private var capture: CaptureRequest? {
        #if DEBUG
        if ProcessInfo.processInfo.arguments.contains("--verify-image-tools") { return nil }
        #endif
        guard phase == .active, camera.permission == .authorized, imageTool == nil else { return nil }
        if destination == .scan && !paused {
            return CaptureRequest(joint: joint, threads: threads, enrolling: false, retry: retry, mode: processMode, facing: facing)
        }
        if destination == .people && enrollmentName != nil {
            return CaptureRequest(joint: true, threads: threads, enrolling: true, retry: retry, mode: processMode, facing: facing)
        }
        return nil
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                header
                switch destination {
                case .scan: scanPage
                case .people: peoplePage
                case .system:
                    SystemPage(metrics: camera.metrics, threads: $threads, mode: $processMode,
                               showBenchmark: { imageTool = .benchmark }) { showExperiments = true }
                }
            }
            .frame(maxWidth: 540)
            .padding(.horizontal, 20)
            .padding(.vertical, 16)
            .frame(maxWidth: .infinity)
        }
        .foregroundStyle(Theme.text)
        .background(Theme.background.ignoresSafeArea())
        .safeAreaInset(edge: .bottom, spacing: 0) { navigation }
        .tint(Theme.tint)
        .onChange(of: phase, initial: true) { _, next in
            if next == .active { camera.refreshPermission() }
            else { camera.stop() }
        }
        .onChange(of: capture, initial: true) { _, request in
            if let request { camera.start(joint: request.joint, threads: request.threads,
                                         enrolling: request.enrolling, mode: request.mode, facing: request.facing) }
            else { camera.stop(keepWarm: phase == .active && imageTool == nil) }
        }
        .onChange(of: destination, initial: true) { _, next in
            if next != .scan { joint = false }
            if next != .people { enrollmentName = nil }
            if next == .people { templatesLoading = true }
        }
        .task(id: destination) {
            guard destination == .people else { return }
            do {
                let loaded = try await Task.detached { try TemplateStore().load() }.value
                try Task.checkCancellation()
                templates = loaded
                storageError = false
                templatesLoading = false
            } catch is CancellationError { }
            catch {
                guard !Task.isCancelled else { return }
                storageError = true
                templatesLoading = false
            }
        }
        .sheet(isPresented: $showConsent) { consentSheet }
        .sheet(isPresented: $showExperiments) {
            ExperimentPage(metrics: camera.metrics)
        }
        .sheet(item: $imageTool) { tool in
            ImageToolsView(tool: tool, mode: processMode, threads: threads)
        }
        .alert("删除本地模板？", isPresented: Binding(get: { pendingDelete != nil }, set: { if !$0 { pendingDelete = nil } }),
               presenting: pendingDelete) { template in
            Button("取消", role: .cancel) { pendingDelete = nil }
            Button("确认删除", role: .destructive) {
                do { templates = try TemplateStore().delete(template.id); storageError = false }
                catch { storageError = true }
                pendingDelete = nil
            }
        } message: { template in
            Text("将删除“\(template.name)”的加密人脸特征。此操作无法撤销。")
        }
    }

    private var header: some View {
        HStack(spacing: 10) {
            DestinationIcon(destination: destination)
                .frame(width: 40, height: 40)
                .background(Theme.soft, in: RoundedRectangle(cornerRadius: 13))
            Text(destination.title).font(.system(size: 23, weight: .bold))
            Spacer()
            if destination == .scan { Badge("离线运行") }
            if destination == .system { Badge(processMode.rawValue) }
        }
        .frame(minHeight: 50)
        .accessibilityAddTraits(.isHeader)
    }

    private var navigation: some View {
        HStack(spacing: 16) {
            ForEach(Destination.allCases) { item in
                Button { destination = item } label: {
                    VStack(spacing: 2) {
                        DestinationIcon(destination: item)
                        Text(item.rawValue).font(.system(size: Theme.navText, weight: .medium))
                    }
                    .foregroundStyle(Theme.tint)
                    .frame(maxWidth: .infinity)
                    .frame(height: Theme.navHeight)
                    .background(destination == item ? Theme.soft : .clear,
                                in: RoundedRectangle(cornerRadius: Theme.navRadius))
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(destination == item ? [.isSelected] : [])
            }
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 10)
        .background(Theme.surface.ignoresSafeArea(edges: .bottom))
    }

    @ViewBuilder private var scanPage: some View {
        preview(paused: paused)
        Card(spacing: 8) {
            HStack {
                Text("当前识别结果").font(.system(size: 16, weight: .semibold))
                Spacer()
                resultBadge
            }
            Text(scanDetail).font(.system(size: 12)).foregroundStyle(Theme.detail)
            if joint, !paused, let result = camera.frame?.detail {
                Text(result).font(.system(size: 13)).foregroundStyle(Theme.text)
            }
        }
        retryButton
        HStack(spacing: 8) {
            UtilityAction("相册图片") { imageTool = .recognition }
            UtilityAction(paused ? "恢复识别" : "暂停识别") { paused.toggle() }
                .disabled(camera.permission != .authorized)
        }
        Card(fill: Theme.soft, outline: false, padding: 14, spacing: 8) {
            Toggle(isOn: $joint) {
                VStack(alignment: .leading, spacing: 3) {
                    Text("活体与身份匹配").font(.system(size: 14, weight: .semibold))
                    Text(joint ? "检测 → 活体门控 → 本地匹配" : "开启后匹配已授权的本地模板")
                        .font(.system(size: 12)).foregroundStyle(Theme.detail)
                }
            }
            DisclosureGroup("实验阈值与使用说明") {
                Text("活体 0.90、连续 3 帧，身份余弦 0.55；尚未校准。只匹配本地授权模板，不保存相机图像。实验匹配不代表身份认证结论。")
                    .font(.system(size: 12)).foregroundStyle(Theme.detail).padding(.top, 6)
            }
            .font(.system(size: 12, weight: .medium))
        }
    }

    private var scanDetail: String {
        if camera.permission != .authorized { return "等待摄像头授权" }
        if paused { return "预览与检测已暂停" }
        switch camera.state {
        case .waiting: return "正在准备人脸检测"
        case .unavailable(let message), .modelError(let message): return message
        case .analyzing:
            guard let frame = camera.frame else { return "正在准备人脸检测" }
            let elapsed = camera.metrics.frames.last.map { " · \(joint ? "联合推理" : "检测") \(Int($0.latency.rounded())) ms" } ?? ""
            switch frame.faces.count {
            case 0: return "未检测到人脸，请正对镜头" + elapsed
            case 1: return "检测到 1 张人脸 · 置信度 \(Int((frame.faces[0].score * 100).rounded()))%" + elapsed
            default: return "检测到 \(frame.faces.count) 张人脸，请只保留一人在画面中" + elapsed
            }
        }
    }

    @ViewBuilder private var resultBadge: some View {
        if camera.permission != .authorized {
            Badge("需授权", fill: Theme.background, ink: Theme.detail)
        } else if paused {
            Badge("已暂停")
        } else {
            switch camera.state {
            case .unavailable, .modelError:
                Badge("需处理", fill: Color(rgb: 0xFCE8EE), ink: Color(rgb: 0x9C3347))
            case .analyzing where camera.frame?.faces.count == 1:
                Badge(joint ? "实验推理中" : "仅人脸检测", fill: Color(rgb: 0xE9EEF8), ink: Theme.detail)
            case .analyzing where camera.frame?.faces.isEmpty == true:
                Badge("无人脸", fill: Color(rgb: 0xE9EEF8), ink: Theme.detail)
            case .analyzing where (camera.frame?.faces.count ?? 0) > 1:
                Badge("多人入镜", fill: Color(rgb: 0xFFF2DC), ink: Color(rgb: 0x805B16))
            default:
                Badge("准备中")
            }
        }
    }

    private func preview(paused: Bool) -> some View {
        ZStack {
            Theme.camera
            if paused {
                Text("预览已暂停").foregroundStyle(.white)
            } else if camera.permission == .authorized {
                CameraPanel(session: camera.session, frame: camera.frame, facing: facing) { facing = facing.reversed }
            } else {
                VStack(spacing: 12) {
                    Text("请允许使用前置摄像头").foregroundStyle(.white)
                    if camera.permission == .notDetermined {
                        PrimaryAction("开启摄像头") { Task { await camera.requestPermission() } }
                            .frame(maxWidth: 160)
                    } else {
                        Button("打开应用设置") {
                            guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
                            UIApplication.shared.open(url)
                        }
                        .foregroundStyle(Color(rgb: 0xE0D9FF))
                    }
                }
                .font(.system(size: 14))
            }
        }
        .frame(height: 320)
        .clipShape(RoundedRectangle(cornerRadius: 24))
    }

    @ViewBuilder private var retryButton: some View {
        switch camera.state {
        case .unavailable, .modelError:
            TextAction("重试检测") { retry += 1 }
        default:
            EmptyView()
        }
    }

    @ViewBuilder private var peoplePage: some View {
        if let name = enrollmentName {
            HStack {
                Text("采集人脸 · \(name)").font(.system(size: 16, weight: .semibold))
                Spacer()
                TextAction("取消") { enrollmentName = nil }
            }
            preview(paused: false)
            retryButton
            Information("采集状态", enrollmentError ?? (camera.frame?.embedding != nil
                        ? "采集完成，确认后加密保存本地模板。"
                        : camera.frame?.detail ?? scanDetail))
            if let embedding = camera.frame?.embedding {
                PrimaryAction("确认保存") {
                    do {
                        templates = try TemplateStore().enroll(name: name, embedding: embedding)
                        notice = "已将“\(name)”的特征模板加密保存在本机。"
                        enrollmentName = nil
                        enrollmentError = nil
                    } catch { enrollmentError = error.localizedDescription }
                }
                TextAction("重新采集") { enrollmentError = nil; retry += 1 }
            }
        } else {
            if let notice { Information("注册完成", notice) }
            Card(fill: Theme.soft, radius: 20, outline: false, padding: 16, spacing: 10) {
                DestinationIcon(destination: .scan).frame(width: 40, height: 40)
                Text("添加人脸模板").font(.system(size: 22, weight: .bold))
                Text("仅在本人明确同意后录入。应用只保存加密后的人脸特征，不保存原始照片。")
                    .font(.system(size: 14)).foregroundStyle(Theme.detail)
                PrimaryAction("开始注册") {
                    proposedName = ""
                    consent = false
                    showConsent = true
                }
                .disabled(storageError || templatesLoading)
            }
            HStack {
                Text("本地模板").font(.system(size: 16, weight: .medium))
                Spacer()
                Text(templatesLoading ? "读取中…" : storageError ? "读取失败" : "\(templates.count) 人")
                    .font(.system(size: 12)).foregroundStyle(Theme.detail)
            }
            if templatesLoading {
                ProgressView("正在读取本地模板…").frame(maxWidth: .infinity)
            } else if storageError {
                Information("本地模板暂时无法读取", "加密数据已保留。重新打开本页可再次读取。")
            } else if templates.isEmpty {
                Card(padding: 16) {
                    VStack(spacing: 4) {
                        Text("还没有本地模板").font(.system(size: 14, weight: .medium))
                        Text("本人同意并完成采集后，可确认保存本地特征模板。")
                            .font(.system(size: 12)).foregroundStyle(Theme.detail)
                    }
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: .infinity, minHeight: 60)
                }
            } else {
                ForEach(templates) { template in
                    Card {
                        HStack(spacing: 12) {
                            Text(String(template.name.prefix(1))).font(.system(size: 17, weight: .medium))
                                .foregroundStyle(Theme.tint).frame(width: 40, height: 40)
                                .background(Theme.soft, in: RoundedRectangle(cornerRadius: 12))
                            VStack(alignment: .leading, spacing: 2) {
                                Text(template.name).font(.system(size: 14, weight: .medium))
                                Text("模型 \(template.model)").font(.system(size: 12)).foregroundStyle(Theme.detail)
                            }
                            Spacer()
                            Button("删除", role: .destructive) { pendingDelete = template }
                                .font(.system(size: 13, weight: .medium))
                                .buttonStyle(.bordered).tint(Color(rgb: 0x9C3347))
                        }
                    }
                }
            }
            Card(fill: Color(rgb: 0xEEF0F8), outline: false) {
                Text("仅保存在本机").font(.system(size: 14, weight: .medium)).foregroundStyle(Theme.tint)
                Text("删除后将无法在本地匹配该模板。原始相机画面不会被保存。")
                    .font(.system(size: 12)).foregroundStyle(Theme.detail)
            }
        }
    }

    private var consentSheet: some View {
        let name = proposedName.trimmingCharacters(in: .whitespacesAndNewlines)
        let duplicate = templates.contains { $0.name.caseInsensitiveCompare(name) == .orderedSame }
        return ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text("注册本地人脸模板").font(.system(size: 23, weight: .bold))
                Text("用于本机离线匹配。仅加密保存名称、模型版本和人脸特征；不保存原始照片，不上传。")
                    .font(.system(size: 14)).foregroundStyle(Theme.detail)
                TextField("名称（1–32 字）", text: $proposedName)
                    .textFieldStyle(.roundedBorder)
                if duplicate {
                    Text("该名称已存在，请使用其他名称。").font(.footnote).foregroundStyle(.red)
                }
                Toggle("我是被采集本人，同意上述用途和本地保存。", isOn: $consent)
                    .font(.system(size: 14))
                PrimaryAction("同意并开始采集") {
                    enrollmentError = nil
                    enrollmentName = name
                    notice = nil
                    showConsent = false
                }
                .disabled(!validTemplateName(name) || duplicate || !consent)
                TextAction("取消") { showConsent = false }
            }
            .padding(24)
        }
        .presentationDetents([.medium, .large])
        .background(Theme.background.ignoresSafeArea())
    }

}

private struct CameraPanel: View {
    let session: AVCaptureSession
    let frame: AnalyzedFrame?
    let facing: CameraFacing
    let flip: () -> Void

    var body: some View {
        PreviewLayer(session: session, mirrored: facing == .front)
            .overlay {
                Canvas { context, size in
                    var grid = Path()
                    for x in stride(from: CGFloat(16), to: size.width, by: 25) {
                        grid.move(to: CGPoint(x: x, y: 0))
                        grid.addLine(to: CGPoint(x: x, y: size.height))
                    }
                    for y in stride(from: CGFloat(17), to: size.height, by: 25) {
                        grid.move(to: CGPoint(x: 0, y: y))
                        grid.addLine(to: CGPoint(x: size.width, y: y))
                    }
                    context.stroke(grid, with: .color(Color(rgb: 0x9CB2D4).opacity(0.14)), lineWidth: 1)
                    guard let frame else { return }
                    let scale = max(size.width / frame.size.width, size.height / frame.size.height)
                    let x = (size.width - frame.size.width * scale) / 2
                    let y = (size.height - frame.size.height * scale) / 2
                    let transform = CGAffineTransform(a: facing == .front ? -scale : scale, b: 0, c: 0, d: scale,
                                                      tx: facing == .front ? size.width - x : x, ty: y)
                    for face in frame.faces {
                        context.stroke(Path(face.box.applying(transform)), with: .color(Theme.mint), lineWidth: 2)
                        for landmark in face.points {
                            let p = landmark.applying(transform)
                            let dot = CGRect(x: p.x - 2.5, y: p.y - 2.5, width: 5, height: 5)
                            context.fill(Path(ellipseIn: dot), with: .color(Theme.mint))
                        }
                    }
                }
                .allowsHitTesting(false)
            }
            .overlay(alignment: .top) {
                HStack {
                    Button(action: flip) {
                        Label(facing.label, systemImage: "arrow.triangle.2.circlepath.camera")
                            .font(.system(size: 12, weight: .medium)).foregroundStyle(.white)
                            .padding(8).background(.black.opacity(0.5), in: Capsule())
                    }
                    .accessibilityLabel("切换前后摄像头，当前\(facing.label)")
                    Spacer()
                    let score = frame?.faces.map(\.score).max()
                    Badge(score.map { "检测 \(Int($0 * 100))%" } ?? "人脸检测",
                          fill: Color(rgb: 0x163A38).opacity(0.88), ink: Theme.mint)
                }
                .padding(14)
            }
    }
}

private final class CameraPreviewView: UIView {
    var mirrored = true
    override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
    var preview: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard let connection = preview.connection else { return }
        if connection.videoRotationAngle != 90, connection.isVideoRotationAngleSupported(90) {
            connection.videoRotationAngle = 90
        }
        if connection.isVideoMirroringSupported {
            if connection.automaticallyAdjustsVideoMirroring { connection.automaticallyAdjustsVideoMirroring = false }
            if connection.isVideoMirrored != mirrored { connection.isVideoMirrored = mirrored }
        }
    }
}

private struct PreviewLayer: UIViewRepresentable {
    let session: AVCaptureSession
    let mirrored: Bool

    func makeUIView(context: Context) -> CameraPreviewView {
        let view = CameraPreviewView()
        view.preview.videoGravity = .resizeAspectFill
        view.preview.session = session
        view.mirrored = mirrored
        view.backgroundColor = .clear
        return view
    }

    func updateUIView(_ view: CameraPreviewView, context: Context) {
        view.mirrored = mirrored
        view.setNeedsLayout()
    }
}

private struct DestinationIcon: View {
    let destination: Destination
    var body: some View {
        Canvas { context, size in
            let unit = size.width / 24
            func rect(_ x: CGFloat, _ y: CGFloat, _ w: CGFloat, _ h: CGFloat) -> CGRect {
                CGRect(x: x * unit, y: y * unit, width: w * unit, height: h * unit)
            }
            switch destination {
            case .scan:
                var corners = Path()
                for (x, y) in [(CGFloat(3), CGFloat(3)), (21, 3), (3, 21), (21, 21)] {
                    corners.move(to: CGPoint(x: x * unit, y: y * unit))
                    corners.addLine(to: CGPoint(x: (x + (x < 12 ? 5 : -5)) * unit, y: y * unit))
                    corners.move(to: CGPoint(x: x * unit, y: y * unit))
                    corners.addLine(to: CGPoint(x: x * unit, y: (y + (y < 12 ? 5 : -5)) * unit))
                }
                context.stroke(corners, with: .color(Theme.tint), lineWidth: 1.8 * unit)
                context.fill(Path(ellipseIn: rect(9, 9, 6, 6)), with: .color(Theme.tint))
            case .people:
                context.fill(Path(ellipseIn: rect(8.5, 3.5, 7, 7)), with: .color(Theme.tint))
                context.fill(Path(ellipseIn: rect(5, 13, 14, 8)), with: .color(Theme.tint))
            case .system:
                for (index, height) in [CGFloat(8), 16, 12].enumerated() {
                    context.fill(Path(rect(4 + CGFloat(index) * 6, 21 - height, 4, height)), with: .color(Theme.tint))
                }
            }
        }
        .frame(width: 22, height: 22)
        .accessibilityHidden(true)
    }
}

private struct Card<Content: View>: View {
    let fill: Color
    let radius: CGFloat
    let outline: Bool
    let padding: CGFloat
    let spacing: CGFloat
    let content: Content

    init(fill: Color = .white, radius: CGFloat = 16, outline: Bool = true, padding: CGFloat = 14,
         spacing: CGFloat = 8, @ViewBuilder content: () -> Content) {
        self.fill = fill
        self.radius = radius
        self.outline = outline
        self.padding = padding
        self.spacing = spacing
        self.content = content()
    }

    var body: some View {
        VStack(alignment: .leading, spacing: spacing) { content }
            .padding(padding)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(fill, in: RoundedRectangle(cornerRadius: radius))
            .overlay(RoundedRectangle(cornerRadius: radius).strokeBorder(outline ? Theme.border : .clear))
    }
}

private struct Information: View {
    let title: String
    let detail: String
    init(_ title: String, _ detail: String) { self.title = title; self.detail = detail }
    var body: some View {
        Card(fill: Theme.surface, padding: 14) {
            Text(title).font(.system(size: 16, weight: .medium))
            Text(detail).font(.system(size: 14)).foregroundStyle(Theme.detail)
        }
    }
}

private struct Badge: View {
    let label: String
    let fill: Color
    let ink: Color
    init(_ label: String, fill: Color = Theme.soft, ink: Color = Theme.tint) {
        self.label = label
        self.fill = fill
        self.ink = ink
    }
    var body: some View {
        HStack(spacing: 6) {
            Circle().fill(ink).frame(width: 5, height: 5)
            Text(label).font(.system(size: 11, weight: .medium))
        }
        .foregroundStyle(ink)
        .padding(.horizontal, 9)
        .padding(.vertical, 4)
        .background(fill, in: Capsule())
    }
}

private struct PrimaryAction: View {
    let title: String
    let action: () -> Void
    @Environment(\.isEnabled) private var enabled
    init(_ title: String, action: @escaping () -> Void) { self.title = title; self.action = action }
    var body: some View {
        Button(action: action) {
            Text(title).font(.system(size: 14, weight: .medium)).foregroundStyle(.white)
                .frame(maxWidth: .infinity, minHeight: 44)
                .background(Theme.tint.opacity(enabled ? 1 : 0.38), in: RoundedRectangle(cornerRadius: 13))
        }
        .buttonStyle(.plain)
    }
}

private struct TextAction: View {
    let title: String
    let action: () -> Void
    init(_ title: String, action: @escaping () -> Void) { self.title = title; self.action = action }
    var body: some View {
        Button(title, action: action)
            .font(.system(size: 14, weight: .medium))
            .buttonStyle(.borderless)
            .frame(minHeight: 44)
    }
}

private struct SystemPage: View {
    let metrics: CaptureMetrics
    @Binding var threads: Int
    @Binding var mode: InferenceMode
    let showBenchmark: () -> Void
    let showExperiments: () -> Void
    @State private var modelStatus: [ModelFile: String] = [:]

    var body: some View {
        VStack(spacing: 10) {
            Picker("下次采集的进程模式", selection: $mode) {
                ForEach(InferenceMode.allCases) { choice in
                    Text(choice.rawValue).tag(choice).disabled(choice == .dual && !InferenceMode.supportsDual)
                }
            }
            .pickerStyle(.segmented)
            Text(metrics.sessionID == nil ? "返回识别页后开始采集；尚无测量数据。"
                 : "最近采集 · \(metrics.mode.rawValue) · \(metrics.threads.map { "\($0) 线程" } ?? "未记录配置")")
                .font(.system(size: 12)).foregroundStyle(Theme.detail)
                .frame(maxWidth: .infinity, alignment: .leading)
            HStack(alignment: .top, spacing: 6) {
                metric("分析帧率", milliseconds(metrics.fps, suffix: ""), "FPS · 分析吞吐量")
                metric("响应 P95", milliseconds(metrics.p95(metrics.frames.map(\.latency)), suffix: ""), "ms · 回调到提交")
                metric("IPC 往返", milliseconds(metrics.frames.last?.execution?.roundTripMs, suffix: ""), "ms · 含服务处理")
            }
            Card {
                DisclosureGroup("怎么看这些数据") {
                    Text("分析帧率越高，单位时间处理的图像越多；响应 P95 表示 95% 的有效提交样本不超过该耗时，越低越及时。两者都不是屏幕预览帧率。IPC 往返包含推理，不能再次加到总耗时中。")
                        .font(.system(size: 12)).foregroundStyle(Theme.detail).padding(.top, 6)
                }
                .font(.system(size: 14, weight: .medium))
            }
            Card(spacing: 10) {
                HStack {
                    Text("推理耗时").font(.system(size: 16, weight: .semibold))
                    Spacer()
                    Text("最近有效帧 · 非均值").font(.system(size: 11)).foregroundStyle(Theme.detail)
                }
                let times = metrics.frames.last?.models ?? [nil, nil, nil]
                let largest = max(times.compactMap { $0 }.max() ?? 1, 0.001)
                ForEach(ModelFile.allCases.indices, id: \.self) { index in
                    StageTiming(ModelFile.allCases[index].rawValue, value: times[index], largest: largest)
                }
            }
            Card {
                Text("进程与线程").font(.system(size: 16, weight: .semibold))
                DetailRow("主进程", "PID \(ProcessInfo.processInfo.processIdentifier)")
                DetailRow("推理进程", metrics.frames.last?.execution.map { "PID \($0.processID)" } ?? "—")
                DetailRow("分析队列", "zhaomian.camera.analysis")
                DetailRow("IPC 已完成请求", metrics.mode == .dual
                          ? metrics.frames.last?.execution.map { String($0.requestID) } ?? "—" : "—")
            }
            Card {
                DisclosureGroup("实验配置 · 下次采集生效") {
                    VStack(alignment: .leading, spacing: 10) {
                        Picker("ONNX 算子内线程", selection: $threads) {
                            Text("1 线程").tag(1)
                            Text("2 线程").tag(2)
                        }.pickerStyle(.segmented)
                        DetailRow("相机背压", "仅保留最新帧")
                        DetailRow("检测输入", "320 × 320")
                        Text("1 / 2 线程指模型算子的并行度，不是应用的总线程数。设置在重新采集后生效，已有记录保持原配置。")
                            .font(.system(size: 12)).foregroundStyle(Theme.detail)
                        if !InferenceMode.supportsDual {
                            Text("双进程需要 iOS 26 或更新系统。")
                                .font(.system(size: 12)).foregroundStyle(Theme.detail)
                        }
                    }.padding(.top, 8)
                }
                .font(.system(size: 14, weight: .medium))
            }
            Card {
                Text("摄像头 I/O").font(.system(size: 16, weight: .semibold))
                Text("采集回调 → 图像分析 → 推理 → UI 提交")
                    .font(.system(size: 12, weight: .medium)).foregroundStyle(Theme.tint)
                Text("相机丢弃过期帧；模型在后台串行队列或独立扩展进程执行。")
                    .font(.system(size: 12)).foregroundStyle(Theme.detail)
            }
            Card {
                DisclosureGroup("单帧时序与模型文件") {
                    VStack(spacing: 8) {
                        if let frame = metrics.frames.last {
                            DetailRow("最新帧", "#\(frame.id)")
                            DetailRow("相机回调（单调秒）", String(format: "%.6f", frame.callback))
                            DetailRow("UI 提交（单调秒）", String(format: "%.6f", frame.submitted))
                            DetailRow("回调到提交", milliseconds(frame.latency))
                        }
                        DetailRow("会话样本", "\(metrics.frames.count) 帧")
                        DetailRow("相机报告丢帧", metrics.frames.isEmpty ? "—" : String(metrics.dropped))
                        ForEach(ModelFile.allCases) { model in
                            DetailRow(model.filename, modelStatus[model] ?? "检查中")
                        }
                    }.padding(.top, 8)
                }
                .font(.system(size: 14, weight: .medium))
            }
            UtilityAction("一键性能对比", action: showBenchmark)
            Button(action: showExperiments) {
                HStack {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("实验对照").font(.system(size: 14, weight: .semibold))
                        Text("进程 · 线程 · 背压 · 模型").font(.system(size: 12)).foregroundStyle(Theme.detail)
                    }
                    Spacer()
                    Text("›").font(.system(size: 24))
                }
                .foregroundStyle(Theme.tint).padding(14).frame(maxWidth: .infinity)
                .background(Theme.soft, in: RoundedRectangle(cornerRadius: 14))
            }.buttonStyle(.plain)
        }
        .task {
            modelStatus = await Task.detached {
                Dictionary(uniqueKeysWithValues: ModelFile.allCases.map { model in
                    do { _ = try model.verifiedURL(); return (model, "哈希已核对") }
                    catch ModelError.missing(_) { return (model, "未打包") }
                    catch { return (model, "文件校验失败") }
                })
            }.value
        }
    }

    private func metric(_ label: String, _ value: String, _ unit: String) -> some View {
        Card(radius: 14, padding: 10, spacing: 4) {
            Text(label).font(.system(size: 11)).foregroundStyle(Theme.detail).lineLimit(1)
            Text(value).font(.system(size: 21, weight: .medium, design: .monospaced))
                .foregroundStyle(Theme.tint).minimumScaleFactor(0.65).lineLimit(1)
            Text(unit).font(.system(size: 10)).foregroundStyle(Theme.detail).lineLimit(2)
        }
    }
}

private struct StageTiming: View {
    let label: String
    let value: Double?
    let largest: Double
    init(_ label: String, value: Double?, largest: Double) {
        self.label = label; self.value = value; self.largest = largest
    }
    var body: some View {
        HStack(spacing: 10) {
            Text(label).font(.system(size: 12)).foregroundStyle(Theme.detail).frame(width: 66, alignment: .leading)
            GeometryReader { geometry in
                Capsule().fill(Theme.soft)
                if let value, value > 0 {
                    Capsule().fill(Theme.tint.opacity(0.7))
                        .frame(width: geometry.size.width * min(value / largest, 1))
                }
            }.frame(height: 5)
            Text(value.map { $0 > 0 ? milliseconds($0) : "未执行" } ?? "—")
                .font(.system(size: 11)).foregroundStyle(Theme.tint)
                .frame(width: 66, alignment: .trailing)
        }
    }
}

private struct UtilityAction: View {
    let title: String
    let action: () -> Void
    init(_ title: String, action: @escaping () -> Void) { self.title = title; self.action = action }
    var body: some View {
        Button(action: action) {
            Text(title).font(.system(size: 14, weight: .medium))
                .frame(maxWidth: .infinity, minHeight: 44)
                .background(.white, in: RoundedRectangle(cornerRadius: 13))
                .overlay(RoundedRectangle(cornerRadius: 13).strokeBorder(Theme.border))
        }.buttonStyle(.plain)
    }
}

private struct Option: View {
    let label: String
    let selected: Bool
    let action: () -> Void
    @Environment(\.isEnabled) private var enabled
    init(_ label: String, selected: Bool, action: @escaping () -> Void) {
        self.label = label
        self.selected = selected
        self.action = action
    }
    var body: some View {
        Button(action: action) {
            Text(label).font(.system(size: 13, weight: .medium))
                .foregroundStyle(selected ? Theme.tint : Theme.detail.opacity(enabled ? 1 : 0.5))
                .frame(maxWidth: .infinity, minHeight: 36)
                .background(selected ? Theme.soft : .clear, in: RoundedRectangle(cornerRadius: 9))
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(selected ? [.isSelected] : [])
    }
}

private struct DetailRow: View {
    let label: String
    let value: String
    init(_ label: String, _ value: String) { self.label = label; self.value = value }
    var body: some View {
        HStack(alignment: .firstTextBaseline) {
            Text(label).foregroundStyle(Theme.detail)
            Spacer(minLength: 8)
            Text(value).multilineTextAlignment(.trailing)
        }
        .font(.system(size: 12))
    }
}

private struct ExperimentPage: View {
    let metrics: CaptureMetrics
    @Environment(\.dismiss) private var dismiss
    @State private var tab = "进程"
    @State private var exporting = false
    @State private var notice: String?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                HStack {
                    Text("实验对照").font(.system(size: 23, weight: .bold))
                    Spacer()
                    TextAction("关闭") { dismiss() }
                }
                HStack(spacing: 3) {
                    ForEach(["进程", "线程", "背压", "模型"], id: \.self) { item in
                        Option(item, selected: tab == item) { tab = item }
                    }
                }
                .padding(4)
                .background(Theme.border, in: RoundedRectangle(cornerRadius: 12))
                switch tab {
                case "进程":
                    Information(metrics.mode.rawValue, metrics.mode == .dual
                        ? "相机与界面留在主进程，三模型在独立扩展进程计算；通过 XPC 交换帧与结果。"
                        : "相机、界面与模型推理运行在同一应用进程。")
                    Card {
                        DetailRow("主进程 PID", String(ProcessInfo.processInfo.processIdentifier))
                        DetailRow("推理进程 PID", metrics.frames.last?.execution.map { String($0.processID) } ?? "—")
                        DetailRow("IPC 往返 P95（含推理）", milliseconds(metrics.p95(
                            metrics.frames.compactMap { $0.execution?.roundTripMs })))
                        Text("双进程的两个 PID 应不同。通信往返包含推理、帧复制与编码时间。")
                            .font(.system(size: 12)).foregroundStyle(Theme.detail)
                    }
                case "线程":
                    Card {
                        DetailRow("本次推理线程", metrics.threads.map { String($0) } ?? "尚无数据")
                        DetailRow("提交 FPS", milliseconds(metrics.fps, suffix: ""))
                        DetailRow("回调到提交 P95", milliseconds(metrics.p95(metrics.frames.map(\.latency))))
                    }
                case "背压":
                    Card {
                        DetailRow("相机背压", "仅保留最新帧")
                        DetailRow("相机报告丢帧", metrics.frames.isEmpty ? "—" : String(metrics.dropped))
                    }
                default:
                    Card {
                        Text("模型阶段 P95").font(.system(size: 16, weight: .medium))
                        ForEach(ModelFile.allCases.indices, id: \.self) { index in
                            let times = metrics.frames.compactMap { $0.models[index] }
                            DetailRow(ModelFile.allCases[index].rawValue, milliseconds(metrics.p95(times)))
                        }
                    }
                }
                PrimaryAction("导出会话 CSV") { exporting = true }.disabled(metrics.frames.isEmpty)
                if let notice { Text(notice).font(.system(size: 12)).foregroundStyle(Theme.detail) }
            }
            .padding(20)
        }
        .foregroundStyle(Theme.text)
        .background(Theme.background.ignoresSafeArea())
        .fileExporter(isPresented: $exporting, document: CSVFile(text: metrics.csv),
                      contentType: .commaSeparatedText, defaultFilename: "zhaomian-ios") { result in
            switch result {
            case .success: notice = "已导出 \(metrics.frames.count) 条最近帧记录"
            case .failure(let error): notice = error.localizedDescription
            }
        }
    }
}

private func milliseconds(_ value: Double?, suffix: String = " ms") -> String {
    value.map { String(format: "%.1f", $0) + suffix } ?? "—"
}

struct CSVFile: FileDocument {
    static var readableContentTypes: [UTType] { [.commaSeparatedText] }
    let text: String
    init(text: String) { self.text = text }
    init(configuration: ReadConfiguration) throws {
        text = String(decoding: configuration.file.regularFileContents ?? Data(), as: UTF8.self)
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: Data(text.utf8))
    }
}
