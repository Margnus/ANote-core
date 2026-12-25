import CryptoKit
import Foundation
import ImageIO
import NoteCanvasPrototype
import PhotosUI
import SwiftUI
import UIKit
import UniformTypeIdentifiers

enum ImageResourceError: LocalizedError, Equatable {
    case invalidSize
    case oversized(maxBytes: Int)
    case unsupportedFormat
    case unreadableMetadata
    case corruptImage
    case pixelCapacityExceeded
    case existingDigestMismatch
    case readFailed(String)

    var errorDescription: String? {
        switch self {
        case .invalidSize:
            return "图片大小无效，未导入"
        case .oversized(let maxBytes):
            let mb = max(1, maxBytes / (1024 * 1024))
            return "图片超过 \(mb) MB 上限，未导入"
        case .unsupportedFormat:
            return "仅支持 PNG 或 JPEG 图片"
        case .unreadableMetadata:
            return "无法解析图片元数据"
        case .corruptImage:
            return "图片数据已损坏或被截断，未导入"
        case .pixelCapacityExceeded:
            return "图片像素尺寸超过上限，未导入"
        case .existingDigestMismatch:
            return "已存在同名但摘要不匹配的资源文件，已拒绝复用"
        case .readFailed(let message):
            return message
        }
    }
}

/// Parallel iOS immutable content-addressed PNG/JPEG store (OBJ-03/05 MVP), compiled in `NoteCorePreview`.
/// Decodes subsampled thumbnails with `kCGImageSourceCreateThumbnailWithTransform = false`
/// so `ImageSceneObject.transform` applies EXIF orientation strictly once.
final class ImageResourceStore {
    enum Format: String, Equatable { case png = "PNG", jpeg = "JPEG" }

    struct StoredMeta: Equatable {
        let sha256: String
        let byteCount: Int
        let format: Format
        let pixelWidth: Int
        let pixelHeight: Int
        let exifOrientation: Int
    }

    struct ImportReceipt: Equatable {
        let meta: StoredMeta
        let createdNewResource: Bool
    }

    static let defaultMaxBytes = 20 * 1024 * 1024
    static let defaultMaxSourcePixels: Int64 = 32_000_000

    private let resourcesDir: URL
    let maxBytes: Int
    let maxSourcePixels: Int64
    private let cache = NSCache<NSString, UIImage>()

    init(
        baseDirectory: URL,
        maxBytes: Int = ImageResourceStore.defaultMaxBytes,
        maxSourcePixels: Int64 = ImageResourceStore.defaultMaxSourcePixels
    ) {
        self.resourcesDir = baseDirectory.appendingPathComponent("resources", isDirectory: true)
        self.maxBytes = maxBytes
        self.maxSourcePixels = maxSourcePixels
        cache.totalCostLimit = 16 * 1024 * 1024
    }

    func resourceURL(sha256: String) -> URL {
        resourcesDir.appendingPathComponent("\(sha256).bin")
    }

    func validateData(_ data: Data) throws -> StoredMeta {
        guard !data.isEmpty else {
            throw ImageResourceError.invalidSize
        }
        guard data.count <= maxBytes else {
            throw ImageResourceError.oversized(maxBytes: maxBytes)
        }
        guard let format = Self.detectFormat(data) else {
            throw ImageResourceError.unsupportedFormat
        }
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = props[kCGImagePropertyPixelWidth] as? Int,
              let height = props[kCGImagePropertyPixelHeight] as? Int,
              width > 0, height > 0 else {
            throw ImageResourceError.unreadableMetadata
        }
        guard Int64(width) * Int64(height) <= maxSourcePixels else {
            throw ImageResourceError.pixelCapacityExceeded
        }
        guard CGImageSourceGetStatusAtIndex(source, 0) == .statusComplete else {
            throw ImageResourceError.corruptImage
        }
        guard Self.hasCompleteContainerStructure(data, format: format) else {
            throw ImageResourceError.corruptImage
        }
        // Verify decode succeeds for source bytes (catches truncated streams carrying valid headers).
        let probeOpts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: min(max(width, height), 256),
            kCGImageSourceCreateThumbnailWithTransform: false,
            kCGImageSourceShouldCacheImmediately: true,
        ]
        guard CGImageSourceCreateThumbnailAtIndex(source, 0, probeOpts as CFDictionary) != nil else {
            throw ImageResourceError.corruptImage
        }
        let rawOrientation = (props[kCGImagePropertyOrientation] as? Int) ?? 1
        let orientation = (1...8).contains(rawOrientation) ? rawOrientation : 1
        let sha = Self.sha256Hex(data)
        return StoredMeta(
            sha256: sha,
            byteCount: data.count,
            format: format,
            pixelWidth: width,
            pixelHeight: height,
            exifOrientation: orientation
        )
    }

    @discardableResult
    func importData(_ data: Data) throws -> StoredMeta {
        try importDataWithReceipt(data).meta
    }

    func importDataWithReceipt(_ data: Data) throws -> ImportReceipt {
        let meta = try validateData(data)
        let target = resourceURL(sha256: meta.sha256)
        if FileManager.default.fileExists(atPath: target.path) {
            let existingData = try Data(contentsOf: target)
            guard Self.sha256Hex(existingData) == meta.sha256 else {
                throw ImageResourceError.existingDigestMismatch
            }
            return ImportReceipt(meta: meta, createdNewResource: false)
        }
        try FileManager.default.createDirectory(at: resourcesDir, withIntermediateDirectories: true)
        try data.write(to: target, options: .atomic)
        return ImportReceipt(meta: meta, createdNewResource: true)
    }

    func importFromFileURL(_ url: URL) throws -> StoredMeta {
        let data = try Self.readBoundedData(from: url, maxBytes: maxBytes)
        return try importData(data)
    }

    func importFromFileURLWithReceipt(_ url: URL) throws -> ImportReceipt {
        let data = try Self.readBoundedData(from: url, maxBytes: maxBytes)
        return try importDataWithReceipt(data)
    }

    func removeUnreferencedNewResource(sha256: String) {
        let target = resourceURL(sha256: sha256)
        try? FileManager.default.removeItem(at: target)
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
            kCGImageSourceCreateThumbnailWithTransform: false,
            kCGImageSourceShouldCacheImmediately: true,
        ]
        guard let cgImage = CGImageSourceCreateThumbnailAtIndex(source, 0, opts as CFDictionary) else { return nil }
        let image = UIImage(cgImage: cgImage)
        let cost = cgImage.bytesPerRow * cgImage.height
        cache.setObject(image, forKey: key, cost: cost)
        return image
    }

    func decodeSubsampled(
        sha256: String,
        pixelWidth: Int,
        pixelHeight: Int,
        exifOrientation: Int,
        requiredWidth: Int,
        requiredHeight: Int
    ) -> UIImage? {
        guard let sizing = ImageOrderSessionFacade.shared.planDecodeSampleSize(
            pixelWidth: Int32(pixelWidth),
            pixelHeight: Int32(pixelHeight),
            exifOrientation: Int32(exifOrientation),
            requiredWidth: Int32(max(1, requiredWidth)),
            requiredHeight: Int32(max(1, requiredHeight)),
            maxSourcePixels: maxSourcePixels,
            maxDecodedBytes: 16 * 1024 * 1024
        ) else { return nil }
        let maxPixelSize = max(1, max(Int(sizing.maxWidth), Int(sizing.maxHeight)))
        return decodeSubsampled(sha256: sha256, maxPixelSize: maxPixelSize)
    }

    static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    static func readBoundedData(from url: URL, maxBytes: Int) throws -> Data {
        let accessed = url.startAccessingSecurityScopedResource()
        defer {
            if accessed { url.stopAccessingSecurityScopedResource() }
        }
        guard let stream = InputStream(url: url) else {
            throw ImageResourceError.readFailed("无法读取图片文件")
        }
        stream.open()
        defer { stream.close() }
        var data = Data()
        let chunkSize = 64 * 1024
        var buffer = [UInt8](repeating: 0, count: chunkSize)
        while stream.hasBytesAvailable {
            let count = stream.read(&buffer, maxLength: chunkSize)
            if count < 0 {
                throw ImageResourceError.readFailed("读取图片文件失败")
            }
            if count == 0 { break }
            if data.count + count > maxBytes {
                throw ImageResourceError.oversized(maxBytes: maxBytes)
            }
            data.append(buffer, count: count)
        }
        if stream.streamError != nil {
            throw ImageResourceError.readFailed("读取图片文件失败")
        }
        return data
    }

    private static func hasCompleteContainerStructure(_ data: Data, format: Format) -> Bool {
        data.withUnsafeBytes { raw in
            guard let bytes = raw.bindMemory(to: UInt8.self).baseAddress else { return false }
            let total = raw.count
            switch format {
            case .png:
                // Walk PNG chunk framing from byte 8 to verify every chunk fits and ends with a complete IEND chunk.
                var offset = 8
                while offset <= total - 12 {
                    let len = (UInt64(bytes[offset]) << 24)
                        | (UInt64(bytes[offset + 1]) << 16)
                        | (UInt64(bytes[offset + 2]) << 8)
                        | UInt64(bytes[offset + 3])
                    let remaining = UInt64(total - offset - 12)
                    guard len <= remaining else { return false }
                    let isIEND = bytes[offset + 4] == 0x49 && bytes[offset + 5] == 0x45 &&
                        bytes[offset + 6] == 0x4E && bytes[offset + 7] == 0x44
                    offset += 12 + Int(len)
                    if isIEND { return len == 0 }
                }
                return false
            case .jpeg:
                // Require a complete JPEG ending with the EOI marker (0xFF 0xD9).
                guard total >= 4 else { return false }
                return bytes[total - 2] == 0xFF && bytes[total - 1] == 0xD9
            }
        }
    }

    private static func detectFormat(_ data: Data) -> Format? {
        let bytes = [UInt8](data.prefix(8))
        if bytes.count >= 8 &&
            bytes[0] == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47 &&
            bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A {
            return .png
        }
        if bytes.count >= 3 &&
            bytes[0] == 0xFF && bytes[1] == 0xD8 && bytes[2] == 0xFF {
            return .jpeg
        }
        return nil
    }
}

/// System Files picker restricted to PNG and JPEG single selection (OBJ-03).
struct SystemImageDocumentPicker: UIViewControllerRepresentable {
    let onPick: (URL) -> Void
    let onCancel: () -> Void

    func makeCoordinator() -> Coordinator { Coordinator(onPick: onPick, onCancel: onCancel) }

    func makeConfiguredController(delegate: UIDocumentPickerDelegate) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.png, .jpeg], asCopy: true)
        picker.allowsMultipleSelection = false
        picker.delegate = delegate
        return picker
    }

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        makeConfiguredController(delegate: context.coordinator)
    }

    func updateUIViewController(_ uiViewController: UIDocumentPickerViewController, context: Context) {}

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        private let onPick: (URL) -> Void
        private let onCancel: () -> Void

        init(onPick: @escaping (URL) -> Void, onCancel: @escaping () -> Void) {
            self.onPick = onPick
            self.onCancel = onCancel
        }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            guard let url = urls.first else { onCancel(); return }
            onPick(url)
        }

        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
            onCancel()
        }
    }
}

/// System Photos picker preserving original encoded PNG/JPEG bytes and EXIF metadata (OBJ-03).
struct SystemPhotoLibraryPicker: UIViewControllerRepresentable {
    let maxBytes: Int
    let onResult: (Result<Data, Error>) -> Void
    let onCancel: () -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(maxBytes: maxBytes, onResult: onResult, onCancel: onCancel)
    }

    func makeConfiguredController(delegate: PHPickerViewControllerDelegate) -> PHPickerViewController {
        var config = PHPickerConfiguration(photoLibrary: .shared())
        config.filter = .images
        config.selectionLimit = 1
        config.preferredAssetRepresentationMode = .current
        let picker = PHPickerViewController(configuration: config)
        picker.delegate = delegate
        return picker
    }

    func makeUIViewController(context: Context) -> PHPickerViewController {
        makeConfiguredController(delegate: context.coordinator)
    }

    func updateUIViewController(_ uiViewController: PHPickerViewController, context: Context) {}

    final class Coordinator: NSObject, PHPickerViewControllerDelegate {
        private let maxBytes: Int
        private let onResult: (Result<Data, Error>) -> Void
        private let onCancel: () -> Void

        init(maxBytes: Int, onResult: @escaping (Result<Data, Error>) -> Void, onCancel: @escaping () -> Void) {
            self.maxBytes = maxBytes
            self.onResult = onResult
            self.onCancel = onCancel
        }

        func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
            picker.dismiss(animated: true)
            guard let result = results.first else {
                onCancel()
                return
            }
            let provider = result.itemProvider
            let typeIdentifier: String?
            if provider.hasItemConformingToTypeIdentifier(UTType.png.identifier) {
                typeIdentifier = UTType.png.identifier
            } else if provider.hasItemConformingToTypeIdentifier(UTType.jpeg.identifier) {
                typeIdentifier = UTType.jpeg.identifier
            } else {
                typeIdentifier = provider.registeredTypeIdentifiers.first
            }
            guard let typeIdentifier else {
                onResult(.failure(ImageResourceError.unsupportedFormat))
                return
            }
            let limit = maxBytes
            let callback = onResult
            provider.loadFileRepresentation(forTypeIdentifier: typeIdentifier) { url, error in
                if let error {
                    DispatchQueue.main.async {
                        callback(.failure(ImageResourceError.readFailed("读取相册图片失败：\(error.localizedDescription)")))
                    }
                    return
                }
                guard let url else {
                    DispatchQueue.main.async {
                        callback(.failure(ImageResourceError.readFailed("未能获取相册图片文件")))
                    }
                    return
                }
                do {
                    let data = try ImageResourceStore.readBoundedData(from: url, maxBytes: limit)
                    DispatchQueue.main.async { callback(.success(data)) }
                } catch {
                    DispatchQueue.main.async { callback(.failure(error)) }
                }
            }
        }
    }
}
