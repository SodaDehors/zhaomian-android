import CryptoKit
import Foundation
import Security

struct FaceTemplate: Codable, Identifiable {
    static let version = "edgeface-xxs:dc674de4cbc77fa0"
    let id: UUID
    let name: String
    let model: String
    let embedding: [Float]
}

func validTemplateName(_ name: String) -> Bool {
    !name.isEmpty && name.utf16.count <= 32 &&
        !name.unicodeScalars.contains { CharacterSet.controlCharacters.contains($0) }
}

private func rankedMatches(_ embedding: [Float], _ templates: [FaceTemplate]) -> [(Float, FaceTemplate)] {
    templates.filter { $0.model == FaceTemplate.version && $0.embedding.count == embedding.count }
        .map { template in
            let score = zip(embedding, template.embedding).reduce(Float.zero) { $0 + $1.0 * $1.1 }
            return (score, template)
        }
        .sorted { $0.0 > $1.0 }
}

func matchDetail(_ embedding: [Float], _ templates: [FaceTemplate]) -> String {
    guard !templates.isEmpty else { return "活体达到实验阈值 · 尚无本地模板，请先注册" }
    let ranked = rankedMatches(embedding, templates)
    guard let best = ranked.first else { return "模板模型版本不兼容，请重新注册" }
    guard best.0 >= 0.55 else { return String(format: "活体达到实验阈值 · 未知身份 · 余弦 %.3f", best.0) }
    if ranked.count > 1 && best.0 - ranked[1].0 < 0.05 {
        return "活体达到实验阈值 · 模板结果接近，暂不确认身份"
    }
    return "实验匹配：\(best.1.name) · 余弦 \(String(format: "%.3f", best.0))"
}

enum TemplateError: LocalizedError {
    case duplicateName, similarFace(String), invalidData
    case keychain(OSStatus)

    var errorDescription: String? {
        switch self {
        case .duplicateName: return "该名称已存在，请使用其他名称。"
        case .similarFace(let name): return "已存在相近模板“\(name)”。"
        case .invalidData: return "本地模板数据无法读取。"
        case .keychain(let status): return "无法访问本机加密密钥（\(status)）。"
        }
    }
}

struct TemplateStore {
    private let keys: [String: Any] = [
        kSecClass as String: kSecClassGenericPassword,
        kSecAttrService as String: "com.zhaomian.oslab.ios.templates",
        kSecAttrAccount as String: "aes-gcm-v1"
    ]

    func load() throws -> [FaceTemplate] {
        let url = try location()
        guard FileManager.default.fileExists(atPath: url.path) else { return [] }
        let data = try Data(contentsOf: url)
        let opened = try AES.GCM.open(AES.GCM.SealedBox(combined: data), using: key(create: false))
        return try JSONDecoder().decode([FaceTemplate].self, from: opened)
    }

    func enroll(name: String, embedding: [Float]) throws -> [FaceTemplate] {
        var templates = try load()
        guard validTemplateName(name), embedding.count == 512, embedding.allSatisfy(\.isFinite) else {
            throw TemplateError.invalidData
        }
        guard !templates.contains(where: { $0.name.caseInsensitiveCompare(name) == .orderedSame }) else {
            throw TemplateError.duplicateName
        }
        if let closest = rankedMatches(embedding, templates).first, closest.0 >= 0.55 {
            throw TemplateError.similarFace(closest.1.name)
        }
        templates.append(FaceTemplate(id: UUID(), name: name, model: FaceTemplate.version, embedding: embedding))
        try save(templates)
        return templates
    }

    func delete(_ id: UUID) throws -> [FaceTemplate] {
        let templates = try load().filter { $0.id != id }
        try save(templates)
        return templates
    }

    private func save(_ templates: [FaceTemplate]) throws {
        let data = try JSONEncoder().encode(templates)
        let sealed = try AES.GCM.seal(data, using: key(create: true))
        guard let combined = sealed.combined else { throw TemplateError.invalidData }
        try combined.write(to: location(), options: [.atomic, .completeFileProtection])
    }

    private func location() throws -> URL {
        var directory = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                                    appropriateFor: nil, create: true)
            .appendingPathComponent("ZhaomianTemplates", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try directory.setResourceValues(values)
        return directory.appendingPathComponent("templates.aesgcm")
    }

    private func key(create: Bool) throws -> SymmetricKey {
        var query = keys
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        if status == errSecSuccess, let data = item as? Data, data.count == 32 {
            return SymmetricKey(data: data)
        }
        guard create, status == errSecItemNotFound else { throw TemplateError.keychain(status) }
        let newKey = SymmetricKey(size: .bits256)
        var attributes = keys
        attributes[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        attributes[kSecValueData as String] = newKey.withUnsafeBytes { Data($0) }
        let added = SecItemAdd(attributes as CFDictionary, nil)
        if added == errSecDuplicateItem { return try key(create: false) }
        guard added == errSecSuccess else { throw TemplateError.keychain(added) }
        return newKey
    }
}
