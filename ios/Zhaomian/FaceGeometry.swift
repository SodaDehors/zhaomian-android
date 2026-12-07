import CoreGraphics
import Foundation

struct Detection: Codable {
    let box: CGRect
    let points: [CGPoint]
    let score: Float
}

enum ModelError: LocalizedError {
    case missing(String), changed(String), invalid(String)

    var errorDescription: String? {
        switch self {
        case .missing(let name): return "安装包缺少 \(name)。"
        case .changed(let name): return "\(name) 的大小或 SHA-256 与项目规范不符。"
        case .invalid(let detail): return detail
        }
    }
}

func overlap(_ a: CGRect, _ b: CGRect) -> CGFloat {
    let intersection = a.intersection(b)
    guard !intersection.isNull else { return 0 }
    let area = intersection.width * intersection.height
    let union = a.width * a.height + b.width * b.height - area
    return union > 0 ? area / union : 0
}

func decodeSCRFD(_ outputs: [[Float]], scale: CGFloat, side: Int = 640) throws -> [Detection] {
    var candidates: [Detection] = []
    guard outputs.count == 9, scale > 0 else { throw ModelError.invalid("SCRFD 输出数量异常") }
    for (index, stride) in [8, 16, 32].enumerated() {
        let columns = side / stride
        let count = columns * columns * 2
        let scores = outputs[index], boxes = outputs[index + 3], points = outputs[index + 6]
        guard scores.count == count, boxes.count == count * 4, points.count == count * 10 else {
            throw ModelError.invalid("SCRFD 步长 \(stride) 的张量形状异常")
        }
        let step = CGFloat(stride)
        for anchor in scores.indices where scores[anchor].isFinite && scores[anchor] >= 0.5 {
            let cell = anchor / 2
            let x = CGFloat(cell % columns) * step
            let y = CGFloat(cell / columns) * step
            let b = anchor * 4
            let left = (x - CGFloat(boxes[b]) * step) / scale
            let top = (y - CGFloat(boxes[b + 1]) * step) / scale
            let right = (x + CGFloat(boxes[b + 2]) * step) / scale
            let bottom = (y + CGFloat(boxes[b + 3]) * step) / scale
            guard [left, top, right, bottom].allSatisfy(\.isFinite), right > left, bottom > top else { continue }
            let landmarks = (0..<5).map { index in
                let p = anchor * 10 + index * 2
                return CGPoint(x: (x + CGFloat(points[p]) * step) / scale,
                               y: (y + CGFloat(points[p + 1]) * step) / scale)
            }
            guard landmarks.allSatisfy({ $0.x.isFinite && $0.y.isFinite }) else { continue }
            candidates.append(Detection(box: CGRect(x: left, y: top, width: right - left, height: bottom - top),
                                        points: landmarks, score: scores[anchor]))
        }
    }
    var selected: [Detection] = []
    for face in candidates.sorted(by: { $0.score > $1.score }) {
        if !selected.contains(where: { overlap($0.box, face.box) > 0.4 }) {
            selected.append(face)
        }
    }
    return selected
}

func livenessCrop(_ box: CGRect, width: Int, height: Int) -> CGRect {
    let maxX = CGFloat(width - 1), maxY = CGFloat(height - 1)
    let scale = min(2.7, min(maxX / box.width, maxY / box.height))
    let cropWidth = box.width * scale, cropHeight = box.height * scale
    let left = min(max(0, box.midX - cropWidth / 2), max(0, maxX - cropWidth))
    let top = min(max(0, box.midY - cropHeight / 2), max(0, maxY - cropHeight))
    return CGRect(x: Int(left), y: Int(top),
                  width: min(width, Int(left + cropWidth) + 1) - Int(left),
                  height: min(height, Int(top + cropHeight) + 1) - Int(top))
}

private let arcface = [
    CGPoint(x: 38.2946, y: 51.6963), CGPoint(x: 73.5318, y: 51.5014),
    CGPoint(x: 56.0252, y: 71.7366), CGPoint(x: 41.5493, y: 92.3655),
    CGPoint(x: 70.7299, y: 92.2041)
]

func sourceToArcFace(_ points: [CGPoint]) throws -> CGAffineTransform {
    guard points.count == 5 else { throw ModelError.invalid("EdgeFace 需要五点坐标") }
    // Both target coordinates use the same normal matrix, so eliminate them together.
    var matrix = Array(repeating: Array(repeating: CGFloat.zero, count: 5), count: 3)
    for (source, target) in zip(points, arcface) {
        let row: [CGFloat] = [source.x, source.y, 1]
        for r in 0..<3 {
            for c in 0..<3 { matrix[r][c] += row[r] * row[c] }
            matrix[r][3] += row[r] * target.x
            matrix[r][4] += row[r] * target.y
        }
    }
    for pivot in 0..<3 {
        let best = (pivot..<3).max { abs(matrix[$0][pivot]) < abs(matrix[$1][pivot]) } ?? pivot
        guard abs(matrix[best][pivot]) > 1e-9 else { throw ModelError.invalid("五点无法确定仿射变换") }
        matrix.swapAt(pivot, best)
        let divisor = matrix[pivot][pivot]
        for col in pivot..<5 { matrix[pivot][col] /= divisor }
        for row in 0..<3 where row != pivot {
            let factor = matrix[row][pivot]
            for col in pivot..<5 { matrix[row][col] -= factor * matrix[pivot][col] }
        }
    }
    let transform = CGAffineTransform(a: matrix[0][3], b: matrix[0][4],
                                      c: matrix[1][3], d: matrix[1][4],
                                      tx: matrix[2][3], ty: matrix[2][4])
    guard abs(transform.a * transform.d - transform.b * transform.c) > 1e-9 else {
        throw ModelError.invalid("五点对齐变换不可逆")
    }
    return transform
}

struct LiveGate {
    private var previous: (box: CGRect, time: TimeInterval)?
    private(set) var count = 0

    mutating func update(box: CGRect, time: TimeInterval, score: Float, attack: Float) -> Bool {
        if let previous {
            if time <= previous.time || time - previous.time > 1.5 || overlap(previous.box, box) < 0.5 {
                count = 0
            }
        }
        previous = (box, time)
        count = score >= 0.90 && score > attack ? min(3, count + 1) : 0
        return count == 3
    }
}
