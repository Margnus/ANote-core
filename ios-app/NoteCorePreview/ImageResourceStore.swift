import CryptoKit
import Foundation
import ImageIO
import UIKit

/// Parallel iOS immutable content-addressed PNG/JPEG store (OBJ-03/05 MVP).
/// Decodes subsampled thumbnails with `kCGImageSourceCreateThumbnailWithTransform = false`
/// so `ImageSceneObject.transform` applies EXIF orientation strictly once.
/// NOTE: Authored on Windows; requires macOS / Xcode compilation & `project.pbxproj` registration.
final class ImageResourceStore {
    enum Format: String { case png = "PNG", jpeg = "JPEG" }

    struct StoredMeta {
        let sha256: String
        let byteCount: Int
        let format: Format
        let pixelWidth: Int
        let pixelHeight: Int
        let exifOrientation: Int
    }

    private let resourcesDir: URL
    private let maxBytes = 20 * 1024 * 1024
    private let cache = NSCache<NSString, UIImage>()

    init(baseDirectory: URL) {
        self.resourcesDir = baseDirectory.appendingPathComponent("resources", isDirectory: true)
        cache.totalCostLimit = 16 * 1024 * 1024
    }

    func resourceURL(sha256: String) -> URL {
        resourcesDir.appendingPathComponent("\(sha256).bin")
    }

    func importData(_ data: Data) throws -> StoredMeta {
        guard !data.isEmpty, data.count <= maxBytes else {
            throw NSError(domain: "NoteCoreImage", code: 1, userInfo: [NSLocalizedDescriptionKey: "图片大小无效或超限"])
        }
        guard let format = Self.detectFormat(data) else {
            throw NSError(domain: "NoteCoreImage", code: 2, userInfo: [NSLocalizedDescriptionKey: "仅支持 PNG 或 JPEG 图片"])
        }
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = props[kCGImagePropertyPixelWidth] as? Int,
              let height = props[kCGImagePropertyPixelHeight] as? Int,
              width > 0, height > 0 else {
            throw NSError(domain: "NoteCoreImage", code: 3, userInfo: [NSLocalizedDescriptionKey: "无法解析图片元数据"])
        }
        let rawOrientation = (props[kCGImagePropertyOrientation] as? Int) ?? 1
        let orientation = (1...8).contains(rawOrientation) ? rawOrientation : 1
        let sha = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()

        try FileManager.default.createDirectory(at: resourcesDir, withIntermediateDirectories: true)
        let target = resourceURL(sha256: sha)
        if !FileManager.default.fileExists(atPath: target.path) {
            try data.write(to: target, options: .atomic)
        }
        return StoredMeta(
            sha256: sha,
            byteCount: data.count,
            format: format,
            pixelWidth: width,
            pixelHeight: height,
            exifOrientation: orientation
        )
    }

    func decodeSubsampled(sha256: String, maxPixelSize: Int) -> UIImage? {
        let clamped = max(1, maxPixelSize)
        let key = "\(sha256):\(clamped)" as NSString
        if let cached = cache.object(forKey: key) { return cached }
        let url = resourceURL(sha256: sha256)
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return nil }
        let opts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: clamped,
            // Never auto-apply EXIF here; ImageSceneObject.transform already encodes sourceToDisplay.
            kCGImageSourceCreateThumbnailWithTransform: false
        ]
        guard let cgImage = CGImageSourceCreateThumbnailAtIndex(source, 0, opts as CFDictionary) else { return nil }
        let image = UIImage(cgImage: cgImage)
        let cost = cgImage.bytesPerRow * cgImage.height
        cache.setObject(image, forKey: key, cost: cost)
        return image
    }

    private static func detectFormat(_ data: Data) -> Format? {
        let bytes = [UInt8](data.prefix(8))
        if bytes.count >= 8 &&
            bytes[0] == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47 &&
            bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A {
            return .png
        }
        if bytes.count >= 3 && bytes[0] == 0xFF && bytes[1] == 0xD8 && bytes[2] == 0xFF {
            return .jpeg
        }
        return nil
    }
}
