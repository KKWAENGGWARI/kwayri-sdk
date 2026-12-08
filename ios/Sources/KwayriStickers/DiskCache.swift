import Foundation
import CryptoKit

final class URLSessionTransport: KwayriHTTPTransport, @unchecked Sendable {
    private let session: URLSession
    private let timeout: TimeInterval

    /// Pictures are kept once, by the client's own disk LRU (64MB) — no URLCache layer beside it,
    /// and catalog JSON is kept by the client store. So the session caches nothing.
    init(cacheDirectory: URL?, maxDiskBytes: Int64, timeout: TimeInterval) {
        _ = (cacheDirectory, maxDiskBytes)
        self.timeout = timeout
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = timeout
        cfg.timeoutIntervalForResource = max(timeout * 2, 30)
        cfg.urlCache = nil
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        self.session = URLSession(configuration: cfg)
    }

    func get(url: URL, headers: [String: String]) async throws -> KwayriHTTPResponse {
        var req = URLRequest(url: url, timeoutInterval: timeout)
        req.httpMethod = "GET"
        // The root is revalidated with the stored ETag (`If-None-Match`); with no URLCache the 304 reaches the client.
        req.cachePolicy = .reloadIgnoringLocalCacheData
        for (k, v) in headers {
            req.setValue(v, forHTTPHeaderField: k)
        }
        do {
            let (data, response) = try await session.data(for: req)
            guard let http = response as? HTTPURLResponse else {
                throw KwayriError.network("Non-HTTP response for \(url.absoluteString)")
            }
            var respHeaders: [String: String] = [:]
            for (k, v) in http.allHeaderFields {
                respHeaders[String(describing: k).lowercased()] = String(describing: v)
            }
            return KwayriHTTPResponse(statusCode: http.statusCode, body: data, headers: respHeaders)
        } catch let e as KwayriError {
            throw e
        } catch {
            throw KwayriError.network("Network error requesting \(url.absoluteString): \(error.localizedDescription)")
        }
    }

    func removeCachedResponse(for url: URL) {
        session.configuration.urlCache?.removeCachedResponse(for: URLRequest(url: url))
    }

    func clearURLCache() {
        session.configuration.urlCache?.removeAllCachedResponses()
    }
}

final class MemoryLRUCache<Key: Hashable, Value>: @unchecked Sendable {
    private let lock = NSLock()
    private let maxEntries: Int
    private var values: [Key: Value] = [:]
    private var order: [Key] = []

    init(maxEntries: Int) {
        self.maxEntries = maxEntries
    }

    func get(_ key: Key) -> Value? {
        guard maxEntries > 0 else { return nil }
        lock.lock()
        defer { lock.unlock() }
        guard let val = values[key] else { return nil }
        if let idx = order.firstIndex(of: key) {
            order.remove(at: idx)
            order.append(key)
        }
        return val
    }

    func put(_ key: Key, value: Value) {
        guard maxEntries > 0 else { return }
        lock.lock()
        defer { lock.unlock() }
        values[key] = value
        if let idx = order.firstIndex(of: key) {
            order.remove(at: idx)
        }
        order.append(key)
        while order.count > maxEntries {
            let oldest = order.removeFirst()
            values.removeValue(forKey: oldest)
        }
    }

    func remove(_ key: Key) {
        lock.lock()
        defer { lock.unlock() }
        values.removeValue(forKey: key)
        if let idx = order.firstIndex(of: key) {
            order.remove(at: idx)
        }
    }

    func clear() {
        lock.lock()
        defer { lock.unlock() }
        values.removeAll()
        order.removeAll()
    }
}

/// Storage that can report a failed write (disk full, read-only) and answer existence without reading the value.
protocol KwayriCheckedStorage {
    func trySet(_ key: String, value: String) -> Bool
    func contains(_ key: String) -> Bool
}

final class FileKwayriStorage: KwayriStorage, KwayriCheckedStorage, @unchecked Sendable {
    private let lock = NSLock()
    private let dir: URL

    /// No disk work here (the client may be created on the main thread); the folder is made on first write.
    init(dir: URL) {
        self.dir = dir
    }

    private func fileURL(for key: String) -> URL {
        let safe = key.replacingOccurrences(of: ":", with: "_")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "?", with: "_")
            .replacingOccurrences(of: "&", with: "_")
        let prefix = String(safe.prefix(64))
        let hash = String(kwayriSHA256Hex(key).prefix(12))
        return dir.appendingPathComponent("\(prefix)_\(hash).json")
    }

    func get(_ key: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        let url = fileURL(for: key)
        return try? String(contentsOf: url, encoding: .utf8)
    }

    func set(_ key: String, value: String) {
        _ = trySet(key, value: value)
    }

    /// One atomic write (temporary file + replace). On failure the previous file is left untouched.
    func trySet(_ key: String, value: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try Data(value.utf8).write(to: fileURL(for: key), options: .atomic)
            return true
        } catch {
            return false
        }
    }

    func contains(_ key: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return FileManager.default.fileExists(atPath: fileURL(for: key).path)
    }

    /// Removes files written under an old key scheme (e.g. `kw1:` → file names containing `kw1_`).
    func removeLegacy(marker: String) {
        lock.lock()
        defer { lock.unlock() }
        guard let items = try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil) else { return }
        for item in items where item.lastPathComponent.hasPrefix(marker) || item.lastPathComponent.contains("|\(marker)") {
            try? FileManager.default.removeItem(at: item)
        }
    }

    func delete(_ key: String) {
        lock.lock()
        defer { lock.unlock() }
        try? FileManager.default.removeItem(at: fileURL(for: key))
    }

    func clearAll() {
        lock.lock()
        defer { lock.unlock() }
        if let items = try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil) {
            for item in items {
                try? FileManager.default.removeItem(at: item)
            }
        }
    }
}

final class PrefixKwayriStorage: KwayriStorage, KwayriCheckedStorage, @unchecked Sendable {
    private let delegate: KwayriStorage
    private let prefix: String

    init(delegate: KwayriStorage, prefix: String) {
        self.delegate = delegate
        self.prefix = prefix
    }

    func get(_ key: String) -> String? {
        delegate.get(prefix + key)
    }

    func set(_ key: String, value: String) {
        delegate.set(prefix + key, value: value)
    }

    func delete(_ key: String) {
        delegate.delete(prefix + key)
    }

    func trySet(_ key: String, value: String) -> Bool {
        if let checked = delegate as? KwayriCheckedStorage {
            return checked.trySet(prefix + key, value: value)
        }
        delegate.set(prefix + key, value: value)
        return true
    }

    func contains(_ key: String) -> Bool {
        if let checked = delegate as? KwayriCheckedStorage {
            return checked.contains(prefix + key)
        }
        return delegate.get(prefix + key) != nil
    }

    func clearIfFileBacked() {
        (delegate as? FileKwayriStorage)?.clearAll()
    }
}

final class DiskMediaLRUCache: @unchecked Sendable {
    private let lock = NSLock()
    private let dir: URL
    private let maxBytes: Int64
    private var sizes: [String: Int64] = [:]
    private var order: [String] = []
    private var totalBytes: Int64 = 0
    private var initialized = false

    init(dir: URL, maxBytes: Int64) {
        self.dir = dir
        self.maxBytes = maxBytes
    }

    private func ensureInitializedLocked() {
        guard !initialized else { return }
        initialized = true
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let keys: [URLResourceKey] = [.isRegularFileKey, .fileSizeKey, .contentModificationDateKey]
        guard let urls = try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: keys) else {
            return
        }
        var entries: [(name: String, size: Int64, date: Date)] = []
        for u in urls {
            guard !u.lastPathComponent.hasSuffix(".tmp") else { continue }
            guard let rv = try? u.resourceValues(forKeys: Set(keys)), rv.isRegularFile == true else { continue }
            let sz = Int64(rv.fileSize ?? 0)
            let dt = rv.contentModificationDate ?? .distantPast
            entries.append((u.lastPathComponent, sz, dt))
        }
        entries.sort { $0.date < $1.date }
        for e in entries {
            sizes[e.name] = e.size
            order.append(e.name)
            totalBytes += e.size
        }
        evictLocked()
    }

    private func fileName(for url: String) -> String {
        "\(kwayriSHA256Hex(url)).bin"
    }

    func get(_ url: String) -> Data? {
        guard maxBytes > 0 else { return nil }
        lock.lock()
        defer { lock.unlock() }
        ensureInitializedLocked()
        let name = fileName(for: url)
        let file = dir.appendingPathComponent(name)
        guard let data = try? Data(contentsOf: file) else {
            if let old = sizes.removeValue(forKey: name) {
                totalBytes = max(0, totalBytes - old)
            }
            if let idx = order.firstIndex(of: name) { order.remove(at: idx) }
            return nil
        }
        try? FileManager.default.setAttributes([.modificationDate: Date()], ofItemAtPath: file.path)
        if let idx = order.firstIndex(of: name) { order.remove(at: idx) }
        order.append(name)
        sizes[name] = Int64(data.count)
        return data
    }

    func put(_ url: String, data: Data) {
        let len = Int64(data.count)
        guard maxBytes > 0, len <= maxBytes else { return }
        lock.lock()
        defer { lock.unlock() }
        ensureInitializedLocked()
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let name = fileName(for: url)
        let file = dir.appendingPathComponent(name)
        do {
            try data.write(to: file, options: .atomic)
            try? FileManager.default.setAttributes([.modificationDate: Date()], ofItemAtPath: file.path)
            if let prev = sizes[name] {
                totalBytes = max(0, totalBytes - prev)
            }
            sizes[name] = len
            totalBytes += len
            if let idx = order.firstIndex(of: name) { order.remove(at: idx) }
            order.append(name)
            evictLocked()
        } catch {
            // Silently ignore disk errors per CACHE.md
        }
    }

    func delete(_ url: String) {
        lock.lock()
        defer { lock.unlock() }
        ensureInitializedLocked()
        let name = fileName(for: url)
        try? FileManager.default.removeItem(at: dir.appendingPathComponent(name))
        if let prev = sizes.removeValue(forKey: name) {
            totalBytes = max(0, totalBytes - prev)
        }
        if let idx = order.firstIndex(of: name) { order.remove(at: idx) }
    }

    func contains(_ url: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        ensureInitializedLocked()
        let name = fileName(for: url)
        return sizes[name] != nil && FileManager.default.fileExists(atPath: dir.appendingPathComponent(name).path)
    }

    func currentBytes() -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        ensureInitializedLocked()
        return totalBytes
    }

    func clear() {
        lock.lock()
        defer { lock.unlock() }
        ensureInitializedLocked()
        if let items = try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil) {
            for item in items { try? FileManager.default.removeItem(at: item) }
        }
        sizes.removeAll()
        order.removeAll()
        totalBytes = 0
    }

    private func evictLocked() {
        while totalBytes > maxBytes, !order.isEmpty {
            let oldest = order.removeFirst()
            try? FileManager.default.removeItem(at: dir.appendingPathComponent(oldest))
            if let sz = sizes.removeValue(forKey: oldest) {
                totalBytes = max(0, totalBytes - sz)
            }
        }
    }
}

func kwayriSHA256Hex(_ input: String) -> String {
    kwayriSHA256Hex(Data(input.utf8))
}

func kwayriSHA256Hex(_ data: Data) -> String {
    let digest = SHA256.hash(data: data)
    return digest.map { String(format: "%02x", $0) }.joined()
}
