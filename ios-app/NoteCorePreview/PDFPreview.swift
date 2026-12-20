import CryptoKit
import Foundation
import PDFKit
import SwiftUI
import UIKit
import UniformTypeIdentifiers

struct PDFDocumentRecord: Identifiable, Codable, Equatable {
    let id: String
    let title: String
    let sha256: String
    let pageCount: Int
    let byteCount: Int64
    let importedAt: Double
}

struct PDFInkPoint: Codable, Equatable {
    let x: Double
    let y: Double

    init(_ x: Double, _ y: Double) {
        self.x = x
        self.y = y
    }

    init(from decoder: Decoder) throws {
        var values = try decoder.unkeyedContainer()
        x = try values.decode(Double.self)
        y = try values.decode(Double.self)
        guard values.isAtEnd else {
            throw DecodingError.dataCorruptedError(in: values, debugDescription: "A PDF ink point must contain exactly two numbers")
        }
    }

    func encode(to encoder: Encoder) throws {
        var values = encoder.unkeyedContainer()
        try values.encode(x)
        try values.encode(y)
    }
}

struct PDFInkStroke: Codable, Equatable {
    var points: [PDFInkPoint]
    var color = PDFAnnotationStyle.color
    var width = PDFAnnotationStyle.width
}

enum PDFAnnotationStyle {
    static let color = "#1D4ED8"
    static let width = 0.012
}

enum PDFAnnotationValidationError: Error {
    case invalidStroke
}

enum PDFRangeFailure: Error {
    case empty, format, reversed, outOfBounds, capacity

    func message(pageCount: Int) -> String {
        switch self {
        case .empty: return "请输入至少一个页码或范围"
        case .format: return "页码格式无效，请使用如 1-3,5"
        case .reversed: return "范围起点不能大于终点"
        case .outOfBounds: return "页码超出范围，请输入 1-\(pageCount)"
        case .capacity: return "一次最多导出 4096 页"
        }
    }
}

/// One-based inclusive ranges, normalized in source-page order without duplicates.
enum PDFPageRangeParser {
    static let maxSelectedPages = 4096
    private static let tokenPattern = try! NSRegularExpression(pattern: "^([0-9]+)(?:-([0-9]+))?$")

    static func parse(_ input: String, pageCount: Int) throws -> [Int] {
        if input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { throw PDFRangeFailure.empty }
        var ranges: [(first: Int, last: Int)] = []
        for rawToken in input.split(separator: ",", omittingEmptySubsequences: false) {
            let token = rawToken.trimmingCharacters(in: .whitespacesAndNewlines)
            let range = NSRange(token.startIndex..., in: token)
            guard let match = tokenPattern.firstMatch(in: token, range: range),
                  match.numberOfRanges == 3 else {
                throw PDFRangeFailure.format
            }
            guard let first = integer(in: token, at: match.range(at: 1)) else {
                throw PDFRangeFailure.outOfBounds
            }
            let lastRange = match.range(at: 2)
            let last = lastRange.location == NSNotFound
                ? first : integer(in: token, at: lastRange)
            guard let last else { throw PDFRangeFailure.outOfBounds }
            if last < first { throw PDFRangeFailure.reversed }
            guard first >= 1, last <= Int64(pageCount) else { throw PDFRangeFailure.outOfBounds }
            ranges.append((Int(first), Int(last)))
        }
        ranges.sort { $0.first < $1.first }
        var merged: [(first: Int, last: Int)] = []
        for range in ranges {
            if let previous = merged.last, range.first <= previous.last + 1 {
                merged[merged.count - 1].last = max(previous.last, range.last)
            } else {
                merged.append(range)
            }
        }
        guard merged.reduce(0, { $0 + $1.last - $1.first + 1 }) <= maxSelectedPages else {
            throw PDFRangeFailure.capacity
        }
        return merged.flatMap { Array(($0.first - 1)..<$0.last) }
    }

    private static func integer(in token: String, at range: NSRange) -> Int64? {
        guard let swiftRange = Range(range, in: token) else { return nil }
        return Int64(token[swiftRange])
    }
}

struct PDFExportDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.pdf] }
    let data: Data

    init(data: Data) { self.data = data }

    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
        self.data = data
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: data)
    }
}

enum PDFExportQuality: String, Equatable {
    case standard, high

    var label: String {
        switch self {
        case .standard: return "标准"
        case .high: return "高清"
        }
    }

    var scale: Double {
        switch self {
        case .standard: return 1.5
        case .high: return 2.0
        }
    }

    static let maxPagePixels = 12_000_000
    static let maxRetainedARGBBytes = 48_000_000

    func pixelSize(width: Double, height: Double) throws -> CGSize {
        guard width.isFinite, height.isFinite, width > 0, height > 0 else {
            throw PDFCompositeExportFailure.sourceGeometry
        }
        let scaledWidth = ceil(width * scale)
        let scaledHeight = ceil(height * scale)
        let pixels = scaledWidth * scaledHeight
        guard scaledWidth.isFinite, scaledHeight.isFinite,
              scaledWidth >= 1, scaledHeight >= 1,
              pixels.isFinite, pixels <= Double(Self.maxPagePixels),
              pixels * 4 <= Double(Self.maxRetainedARGBBytes) else {
            throw PDFCompositeExportFailure.pixelCapacity
        }
        return CGSize(width: scaledWidth, height: scaledHeight)
    }

    func displayedSize(mediaBox: CGSize, rotation: Int) -> CGSize {
        let normalizedRotation = ((rotation % 360) + 360) % 360
        if normalizedRotation == 90 || normalizedRotation == 270 {
            return CGSize(width: mediaBox.height, height: mediaBox.width)
        }
        return mediaBox
    }
}

enum PDFCompositeExportFailure: Error, Equatable {
    case sourceChanged, invalidDocument, rendering
    case pixelCapacity, sourceGeometry, cancelled
}

private struct PDFAnnotationPage: Codable {
    let pageIndex: Int
    let strokes: [PDFInkStroke]

    enum CodingKeys: String, CodingKey {
        case pageIndex = "page_index"
        case strokes
    }
}

private struct PDFAnnotationFile: Codable {
    let schema: Int
    let id: String
    let sourceSHA256: String
    let pageCount: Int
    let pages: [PDFAnnotationPage]

    enum CodingKeys: String, CodingKey {
        case schema, id, pages
        case sourceSHA256 = "source_sha256"
        case pageCount = "page_count"
    }
}

enum PDFImportFailure: LocalizedError {
    case sourceUnavailable, io, tooLarge, encrypted, invalid

    var message: String {
        switch self {
        case .sourceUnavailable: return "无法读取所选 PDF，原文件未修改"
        case .tooLarge: return "PDF 超过 internal 预览的 256 MiB 导入上限，原文件未修改"
        case .encrypted: return "PDF 已加密或需要密码，当前预览不支持解锁；原文件未修改"
        case .invalid: return "PDF 已损坏、页数无效或不受支持，原文件未修改"
        case .io: return "PDF 复制或校验失败，原文件未修改，请重试"
        }
    }
}

/// Internal preview-only copy store, separate from the NCP note authority and production resources.
final class PDFLibraryStore {
    static let maxImportBytes: Int64 = 256 * 1024 * 1024
    let directory: URL
    private let copyItem: (URL, URL) throws -> Void
    private let writeAnnotationData: (Data, URL) throws -> Void

    init(directory: URL? = nil,
         copyItem: @escaping (URL, URL) throws -> Void = { source, destination in
             try FileManager.default.copyItem(at: source, to: destination)
         },
         writeAnnotationData: @escaping (Data, URL) throws -> Void = { data, destination in
             try data.write(to: destination, options: .atomic)
         }) {
        self.directory = directory ?? FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("PDFlibrary", isDirectory: true)
        self.copyItem = copyItem
        self.writeAnnotationData = writeAnnotationData
    }

    func list() throws -> [PDFDocumentRecord] {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let urls = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "json" && Self.isLocalID($0.deletingPathExtension().lastPathComponent) }
        let decoder = JSONDecoder()
        return try urls.map { url in
            let record = try decoder.decode(PDFDocumentRecord.self, from: Data(contentsOf: url))
            guard Self.isLocalID(record.id), url == metadataURL(record.id),
                  record.title.count <= 120, !record.title.isEmpty,
                  record.sha256.count == 64, record.sha256.allSatisfy({ $0.isHexDigit }),
                  record.pageCount > 0, record.byteCount > 0,
                  FileManager.default.fileExists(atPath: fileURL(record.id).path) else {
                throw CocoaError(.fileReadCorruptFile)
            }
            return record
        }.sorted { $0.importedAt > $1.importedAt }
    }

    func record(id: String) throws -> PDFDocumentRecord {
        guard Self.isLocalID(id) else { throw CocoaError(.fileReadInvalidFileName) }
        let data = try Data(contentsOf: metadataURL(id))
        let record = try JSONDecoder().decode(PDFDocumentRecord.self, from: data)
        guard record.id == id, FileManager.default.fileExists(atPath: fileURL(id).path) else {
            throw CocoaError(.fileReadCorruptFile)
        }
        return record
    }

    func fileURL(_ id: String) -> URL {
        precondition(Self.isLocalID(id))
        return directory.appendingPathComponent(id).appendingPathExtension("pdf")
    }

    func annotationsURL(_ id: String) -> URL {
        precondition(Self.isLocalID(id))
        return directory.appendingPathComponent(id).appendingPathExtension("annotations.json")
    }

    func loadAnnotations(for record: PDFDocumentRecord) throws -> [[PDFInkStroke]] {
        var pages = Array(repeating: [PDFInkStroke](), count: record.pageCount)
        let target = annotationsURL(record.id)
        guard FileManager.default.fileExists(atPath: target.path) else { return pages }
        let data = try Data(contentsOf: target)
        let decoded = try JSONDecoder().decode(PDFAnnotationFile.self, from: data)
        guard decoded.schema == 1, decoded.id == record.id,
              decoded.sourceSHA256 == record.sha256, decoded.pageCount == record.pageCount else {
            throw CocoaError(.fileReadCorruptFile)
        }
        var seen = Set<Int>()
        for page in decoded.pages {
            guard page.pageIndex >= 0, page.pageIndex < record.pageCount,
                  seen.insert(page.pageIndex).inserted else {
                throw CocoaError(.fileReadCorruptFile)
            }
            for stroke in page.strokes {
                guard stroke.color == PDFAnnotationStyle.color,
                      stroke.width == PDFAnnotationStyle.width,
                      (1...100_000).contains(stroke.points.count) else {
                    throw CocoaError(.fileReadCorruptFile)
                }
                for point in stroke.points {
                    guard point.x.isFinite, point.y.isFinite,
                          (0...1).contains(point.x), (0...1).contains(point.y) else {
                        throw CocoaError(.fileReadCorruptFile)
                    }
                }
            }
            pages[page.pageIndex] = page.strokes
        }
        return pages
    }

    func saveAnnotations(for record: PDFDocumentRecord, pages: [[PDFInkStroke]]) throws {
        guard pages.count == record.pageCount else { throw CocoaError(.fileReadInvalidFileName) }
        for page in pages {
            for stroke in page {
                guard stroke.color == PDFAnnotationStyle.color,
                      stroke.width == PDFAnnotationStyle.width,
                      (1...100_000).contains(stroke.points.count),
                      stroke.points.allSatisfy({ point in
                          point.x.isFinite && point.y.isFinite &&
                          (0...1).contains(point.x) && (0...1).contains(point.y)
                      }) else {
                    throw PDFAnnotationValidationError.invalidStroke
                }
            }
        }
        let encodedPages = pages.enumerated().compactMap { index, strokes -> PDFAnnotationPage? in
            strokes.isEmpty ? nil : PDFAnnotationPage(pageIndex: index, strokes: strokes)
        }
        let encoded = PDFAnnotationFile(schema: 1, id: record.id, sourceSHA256: record.sha256,
                                        pageCount: record.pageCount, pages: encodedPages)
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let data = try encoder.encode(encoded)
        let target = annotationsURL(record.id)
        let staging = target.appendingPathExtension("tmp")
        defer { try? FileManager.default.removeItem(at: staging) }
        try writeAnnotationData(data, staging)
        if FileManager.default.fileExists(atPath: target.path) {
            _ = try FileManager.default.replaceItemAt(target, withItemAt: staging)
        } else {
            try FileManager.default.moveItem(at: staging, to: target)
        }
    }

    func exportComposite(for record: PDFDocumentRecord, selectedPages: [Int],
                         pages: [[PDFInkStroke]], quality: PDFExportQuality = .standard,
                         isCancelled: () -> Bool = { false }) throws -> Data {
        guard pages.count == record.pageCount, !selectedPages.isEmpty,
              selectedPages.allSatisfy({ $0 >= 0 && $0 < record.pageCount }) else {
            throw PDFCompositeExportFailure.invalidDocument
        }
        func checkCancelled() throws {
            if isCancelled() { throw PDFCompositeExportFailure.cancelled }
        }
        try checkCancelled()
        let source = fileURL(record.id)
        guard try sha256(source, expectedSize: record.byteCount) == record.sha256 else {
            throw PDFCompositeExportFailure.sourceChanged
        }
        guard let document = PDFDocument(url: source), !document.isEncrypted, !document.isLocked,
              document.pageCount == record.pageCount else {
            throw PDFCompositeExportFailure.invalidDocument
        }
        var renderingFailure: Error?
        let renderer = UIGraphicsPDFRenderer(bounds: CGRect(x: 0, y: 0, width: 400, height: 300))
        let data = renderer.pdfData { context in
            for sourceIndex in selectedPages {
                do {
                    try checkCancelled()
                    try autoreleasepool {
                        guard let page = document.page(at: sourceIndex) else {
                            throw PDFCompositeExportFailure.invalidDocument
                        }
                        let media = page.bounds(for: .mediaBox)
                        guard media.width.isFinite, media.height.isFinite,
                              media.width > 0, media.height > 0 else {
                            throw PDFCompositeExportFailure.sourceGeometry
                        }
                        let displayedSize = quality.displayedSize(
                            mediaBox: media.size, rotation: page.rotation)
                        let thumbnailSize = try quality.pixelSize(
                            width: Double(displayedSize.width),
                            height: Double(displayedSize.height))
                        guard let image = page.thumbnail(of: thumbnailSize, for: .mediaBox).cgImage else {
                            throw PDFCompositeExportFailure.rendering
                        }
                        let uiImage = UIImage(cgImage: image)
                        guard uiImage.size.width > 0, uiImage.size.height > 0 else {
                            throw PDFCompositeExportFailure.rendering
                        }
                        let imageBounds = CGRect(origin: .zero, size: uiImage.size)
                        let imageFormat = UIGraphicsImageRendererFormat()
                        imageFormat.scale = 1
                        imageFormat.opaque = true
                        let flattened = UIGraphicsImageRenderer(size: uiImage.size, format: imageFormat).image { _ in
                            UIColor.white.setFill()
                            UIRectFill(imageBounds)
                            uiImage.draw(in: imageBounds)
                            drawExportStrokes(pages[sourceIndex], in: imageBounds)
                        }
                        // Output page points stay independent of the selected raster
                        // scale; normalized ink remains bound to the displayed page.
                        let bounds = CGRect(origin: .zero, size: displayedSize)
                        context.beginPage(withBounds: bounds, pageInfo: [:])
                        flattened.draw(in: bounds)
                    }
                    try checkCancelled()
                } catch {
                    renderingFailure = error
                    return
                }
            }
        }
        if let renderingFailure { throw renderingFailure }
        try checkCancelled()
        guard let exported = PDFDocument(data: data), !exported.isEncrypted,
              exported.pageCount == selectedPages.count else {
            throw PDFCompositeExportFailure.rendering
        }
        guard try sha256(source, expectedSize: record.byteCount) == record.sha256 else {
            throw PDFCompositeExportFailure.sourceChanged
        }
        try checkCancelled()
        return data
    }

    private func drawExportStrokes(_ strokes: [PDFInkStroke], in bounds: CGRect) {
        let ink = UIColor(red: 29 / 255, green: 78 / 255, blue: 216 / 255, alpha: 1)
        ink.setStroke()
        ink.setFill()
        for stroke in strokes {
            guard !stroke.points.isEmpty else { continue }
            func point(_ value: PDFInkPoint) -> CGPoint {
                CGPoint(x: bounds.minX + CGFloat(value.x) * bounds.width,
                        y: bounds.minY + CGFloat(value.y) * bounds.height)
            }
            if stroke.points.count == 1 {
                let center = point(stroke.points[0])
                let radius = CGFloat(stroke.width) * min(bounds.width, bounds.height) / 2
                UIBezierPath(ovalIn: CGRect(x: center.x - radius, y: center.y - radius,
                                            width: radius * 2, height: radius * 2)).fill()
                continue
            }
            let path = UIBezierPath()
            path.move(to: point(stroke.points[0]))
            for value in stroke.points.dropFirst() { path.addLine(to: point(value)) }
            path.lineWidth = CGFloat(stroke.width) * min(bounds.width, bounds.height)
            path.lineCapStyle = .round
            path.lineJoinStyle = .round
            path.stroke()
        }
    }

    func importPDF(from source: URL, displayName: String? = nil) throws -> PDFDocumentRecord {
        let id = UUID().uuidString.lowercased()
        let staging = directory.appendingPathComponent(id).appendingPathExtension("import")
        let target = fileURL(id)
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            if let attributes = try? FileManager.default.attributesOfItem(atPath: source.path),
               let size = attributes[.size] as? NSNumber, size.int64Value > Self.maxImportBytes {
                throw PDFImportFailure.tooLarge
            }
            do {
                try copyItem(source, staging)
            } catch {
                throw Self.copyFailure(error, source: source)
            }
            let attributes = try FileManager.default.attributesOfItem(atPath: staging.path)
            let size = (attributes[.size] as? NSNumber)?.int64Value ?? 0
            guard size > 0 else { throw PDFImportFailure.invalid }
            guard size <= Self.maxImportBytes else { throw PDFImportFailure.tooLarge }
            let pageCount = try inspectFirstPage(staging)
            let hash = try sha256(staging, expectedSize: size)
            try FileManager.default.moveItem(at: staging, to: target)
            let record = PDFDocumentRecord(id: id, title: Self.title(displayName ?? source.lastPathComponent),
                sha256: hash, pageCount: pageCount, byteCount: size,
                importedAt: Date().timeIntervalSince1970)
            do {
                let encoder = JSONEncoder()
                encoder.outputFormatting = [.sortedKeys]
                try encoder.encode(record).write(to: metadataURL(id), options: .atomic)
            } catch {
                // Best-effort compensation before the row becomes visible. No crash-safe GC claim.
                try? FileManager.default.removeItem(at: target)
                throw PDFImportFailure.io
            }
            return record
        } catch let failure as PDFImportFailure {
            // copyItem may have created a partial destination before throwing.
            try? FileManager.default.removeItem(at: staging)
            throw failure
        } catch {
            try? FileManager.default.removeItem(at: staging)
            throw PDFImportFailure.io
        }
    }

    private static func copyFailure(_ error: Error, source: URL) -> PDFImportFailure {
        let nsError = error as NSError
        if nsError.domain == NSCocoaErrorDomain, (256..<512).contains(nsError.code) {
            return .sourceUnavailable
        }
        if !FileManager.default.fileExists(atPath: source.path) ||
            !FileManager.default.isReadableFile(atPath: source.path) {
            return .sourceUnavailable
        }
        return .io
    }

    private func inspectFirstPage(_ url: URL) throws -> Int {
        guard let document = PDFDocument(url: url) else { throw PDFImportFailure.invalid }
        if document.isEncrypted || document.isLocked { throw PDFImportFailure.encrypted }
        guard document.pageCount > 0, let page = document.page(at: 0) else {
            throw PDFImportFailure.invalid
        }
        let bounds = page.bounds(for: .mediaBox)
        guard bounds.width.isFinite, bounds.height.isFinite, bounds.width > 0, bounds.height > 0 else {
            throw PDFImportFailure.invalid
        }
        _ = page.thumbnail(of: CGSize(width: 32, height: 32), for: .mediaBox)
        return document.pageCount
    }

    func sha256(_ url: URL, expectedSize: Int64) throws -> String {
        guard let stream = InputStream(url: url) else { throw PDFImportFailure.io }
        stream.open()
        defer { stream.close() }
        var digest = SHA256()
        var buffer = [UInt8](repeating: 0, count: 64 * 1024)
        var bytesHashed: Int64 = 0
        while stream.hasBytesAvailable {
            let count = stream.read(&buffer, maxLength: buffer.count)
            if count < 0 { throw PDFImportFailure.io }
            if count == 0 { break }
            bytesHashed += Int64(count)
            digest.update(data: Data(buffer[0..<count]))
        }
        guard stream.streamError == nil, bytesHashed == expectedSize else {
            throw PDFImportFailure.io
        }
        return digest.finalize().map { String(format: "%02x", $0) }.joined()
    }

    private func metadataURL(_ id: String) -> URL {
        directory.appendingPathComponent(id).appendingPathExtension("json")
    }

    private static func isLocalID(_ id: String) -> Bool {
        guard let uuid = UUID(uuidString: id) else { return false }
        return uuid.uuidString.lowercased() == id.lowercased() && id.count == 36
    }

    private static func title(_ value: String) -> String {
        let name = URL(fileURLWithPath: value).deletingPathExtension().lastPathComponent
        let cleaned = name.replacingOccurrences(of: "\n", with: " ")
            .replacingOccurrences(of: "\r", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return String((cleaned.isEmpty ? "PDF 笔记" : cleaned).prefix(120))
    }
}

final class PDFLibraryModel: ObservableObject {
    @Published private(set) var records: [PDFDocumentRecord] = []
    @Published private(set) var status = "选择 PDF 后复制到本机并校验；不会修改原文件。"
    @Published private(set) var importing = false
    let store: PDFLibraryStore

    init(store: PDFLibraryStore = PDFLibraryStore()) {
        self.store = store
        refresh()
    }

    func refresh(finalStatus: String? = nil) {
        do {
            records = try store.list()
            status = finalStatus ?? (records.isEmpty ? "导入成功后会显示在这里。" : "共 \(records.count) 份 PDF；可翻页、批注、保存并导出合成 PDF。")
        } catch {
            status = "PDF 列表读取失败，原文件仍保留"
        }
    }

    func importPDF(_ url: URL) {
        guard !importing else { return }
        importing = true
        status = "正在复制、计算 SHA-256 并检查页数…"
        let scoped = url.startAccessingSecurityScopedResource()
        let store = store
        DispatchQueue.global(qos: .userInitiated).async {
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            let result = Result { try store.importPDF(from: url) }
            DispatchQueue.main.async {
                self.importing = false
                switch result {
                case .success(let record):
                    self.refresh(finalStatus: "已导入：\(record.pageCount) 页，SHA-256 \(record.sha256.prefix(12))…")
                case .failure(let failure):
                    self.status = (failure as? PDFImportFailure)?.message ?? PDFImportFailure.io.message
                    self.refreshKeepingFailure()
                }
            }
        }
    }

    private func refreshKeepingFailure() {
        do { records = try store.list() } catch { }
    }

    func selectionFailed() {
        status = "PDF 选择已取消或失败，现有文件未更改"
    }
}

struct PDFLibraryView: View {
    @StateObject private var model: PDFLibraryModel
    @State private var picking = false

    init(store: PDFLibraryStore = PDFLibraryStore()) {
        _model = StateObject(wrappedValue: PDFLibraryModel(store: store))
    }

    var body: some View {
        List {
            Section {
                Button(model.importing ? "正在导入…" : "导入 PDF") { picking = true }
                    .disabled(model.importing)
                    .accessibilityIdentifier("import-pdf")
                Text(model.status).font(.caption).foregroundStyle(.secondary)
                    .accessibilityIdentifier("pdf-status")
            }
            Section("本机 PDF") {
                ForEach(model.records) { record in
                    NavigationLink {
                        PDFReaderView(record: record, store: model.store)
                    } label: {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(record.title).font(.headline)
                            Text("\(record.pageCount) 页 · \(record.sha256.prefix(12))")
                                .font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    .accessibilityIdentifier("pdf-document-\(record.id)")
                }
                if model.records.isEmpty { Text("还没有导入 PDF。").foregroundStyle(.secondary) }
            }
        }
        .navigationTitle("PDF 笔记（internal）")
        .fileImporter(isPresented: $picking, allowedContentTypes: [UTType.pdf]) { result in
            switch result {
            case .success(let url): model.importPDF(url)
            case .failure: model.selectionFailed()
            }
        }
    }
}

private final class PDFExportCancellation {
    private let lock = NSLock()
    private var cancelled = false

    func cancel() {
        lock.lock()
        cancelled = true
        lock.unlock()
    }

    var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return cancelled
    }
}

final class PDFReaderModel: ObservableObject {
    @Published private(set) var pageIndex = 0
    @Published private(set) var image: UIImage?
    @Published private(set) var renderedPageIndex: Int?
    @Published private(set) var renderStatus = "正在打开 PDF…"
    @Published private(set) var pageStrokes: [PDFInkStroke] = []
    @Published private(set) var annotationStatus = "第 1 页 0 笔"
    @Published private(set) var saveEnabled = false
    @Published private(set) var canAnnotate = false
    @Published private(set) var exporting = false
    @Published var exportDocument: PDFExportDocument?
    let record: PDFDocumentRecord
    private let store: PDFLibraryStore
    private let document: PDFDocument?
    private var strokesByPage: [[PDFInkStroke]] = []
    private var annotationsLoaded = false
    private var dirty = false
    private var activeStrokeIndex: Int?
    private let queue: OperationQueue = {
        let queue = OperationQueue()
        queue.name = "NoteCore-pdf-reader"
        queue.maxConcurrentOperationCount = 1
        queue.qualityOfService = .userInitiated
        return queue
    }()
    private var generation = 0
    private(set) var exportSession = 0
    private var exportQuality = PDFExportQuality.standard
    private var exportCancellation: PDFExportCancellation?
    private var started = false
    private var closed = false

    init(record: PDFDocumentRecord, store: PDFLibraryStore) {
        self.record = record
        self.store = store
        self.document = PDFDocument(url: store.fileURL(record.id))
        strokesByPage = Array(repeating: [], count: record.pageCount)
        do {
            strokesByPage = try store.loadAnnotations(for: record)
            annotationsLoaded = true
        } catch {
            annotationStatus = "批注读取失败或与 PDF 不匹配；为避免覆盖，暂不能编辑"
        }
        pageStrokes = strokesByPage[0]
        if annotationsLoaded { updateAnnotationPageStatus() }
    }

    var pageCount: Int { record.pageCount }
    var pageLabel: String { "\(pageIndex + 1)/\(pageCount)" }
    var hasUnsavedChanges: Bool { dirty }
    var isDrawing: Bool { activeStrokeIndex != nil }

    func start() {
        guard !started else { return }
        started = true
        renderCurrentPage()
    }

    func previous() { select(pageIndex - 1) }
    func next() { select(pageIndex + 1) }

    private func select(_ index: Int) {
        guard index >= 0, index < pageCount, index != pageIndex else { return }
        activeStrokeIndex = nil
        pageIndex = index
        generation += 1
        image = nil
        renderedPageIndex = nil
        canAnnotate = false
        pageStrokes = strokesByPage[index]
        saveEnabled = dirty
        updateAnnotationPageStatus()
        renderCurrentPage()
    }

    private func renderCurrentPage() {
        guard started else { return }
        guard let document else {
            image = nil
            renderedPageIndex = nil
            canAnnotate = false
            renderStatus = "无法打开本机 PDF 副本，请返回资料库重试"
            return
        }
        let index = pageIndex, token = generation
        renderStatus = "正在渲染第 \(index + 1) 页…"
        queue.cancelAllOperations()
        let operation = BlockOperation()
        operation.addExecutionBlock { [weak operation] in
            guard operation?.isCancelled == false else { return }
            let page = document.page(at: index)
            var rendered: UIImage?
            if let page {
                let bounds = page.bounds(for: .mediaBox)
                let scale = min(2.0, 1800.0 / max(bounds.width, bounds.height))
                let size = CGSize(width: max(1, bounds.width * scale), height: max(1, bounds.height * scale))
                rendered = page.thumbnail(of: size, for: .mediaBox)
            }
            DispatchQueue.main.async { self.finishRender(rendered, index: index, token: token) }
        }
        queue.addOperation(operation)
    }

    internal func finishRender(_ rendered: UIImage?, index: Int, token: Int) {
        guard token == generation, index == pageIndex else { return }
        if let rendered {
            image = rendered
            renderedPageIndex = index
            canAnnotate = annotationsLoaded
            renderStatus = "第 \(index + 1) 页已渲染"
        } else {
            image = nil
            renderedPageIndex = nil
            canAnnotate = false
            renderStatus = "第 \(index + 1) 页渲染失败，请重试或返回"
        }
        updateAnnotationPageStatus()
    }

    func pagePoint(at location: CGPoint, in size: CGSize) -> PDFInkPoint? {
        guard let image, size.width > 0, size.height > 0, image.size.width > 0, image.size.height > 0 else {
            return nil
        }
        let rect = Self.aspectFitRect(imageSize: image.size, in: size)
        guard rect.width > 0, rect.height > 0 else { return nil }
        let x = (location.x - rect.minX) / rect.width
        let y = (location.y - rect.minY) / rect.height
        guard x.isFinite, y.isFinite else { return nil }
        return PDFInkPoint(min(1, max(0, Double(x))), min(1, max(0, Double(y))))
    }

    static func aspectFitRect(imageSize: CGSize, in size: CGSize) -> CGRect {
        let scale = min(size.width / imageSize.width, size.height / imageSize.height)
        let width = imageSize.width * scale, height = imageSize.height * scale
        return CGRect(x: (size.width - width) / 2, y: (size.height - height) / 2,
                      width: width, height: height)
    }

    func beginAnnotation(at point: PDFInkPoint) {
        guard canAnnotate, activeStrokeIndex == nil else { return }
        strokesByPage[pageIndex].append(PDFInkStroke(points: [point]))
        activeStrokeIndex = strokesByPage[pageIndex].count - 1
        dirty = true
        saveEnabled = false
        publishCurrentStrokes()
        updateAnnotationPageStatus()
    }

    func appendAnnotation(at point: PDFInkPoint) {
        guard let activeStrokeIndex else { return }
        strokesByPage[pageIndex][activeStrokeIndex].points.append(point)
        dirty = true
        saveEnabled = false
        publishCurrentStrokes()
    }

    func endAnnotation(at point: PDFInkPoint?) {
        guard activeStrokeIndex != nil else { return }
        if let point { appendAnnotation(at: point) }
        activeStrokeIndex = nil
        dirty = true
        saveEnabled = true
        publishCurrentStrokes()
        updateAnnotationPageStatus()
    }

    private func publishCurrentStrokes() {
        pageStrokes = strokesByPage[pageIndex]
    }

    private func updateAnnotationPageStatus() {
        guard annotationsLoaded else { return }
        let count = strokesByPage[pageIndex].count
        annotationStatus = dirty
            ? "第 \(pageIndex + 1) 页 \(count) 笔 · 有未保存修改"
            : "第 \(pageIndex + 1) 页 \(count) 笔"
    }

    @discardableResult
    func saveAnnotations() -> Bool {
        guard annotationsLoaded else { return false }
        guard activeStrokeIndex == nil else {
            annotationStatus = "请先结束当前笔画，再保存"
            return false
        }
        do {
            try store.saveAnnotations(for: record, pages: strokesByPage)
            dirty = false
            saveEnabled = false
            annotationStatus = "批注已保存 · 共 \(strokesByPage.reduce(0) { $0 + $1.count }) 笔"
            return true
        } catch {
            annotationStatus = "批注保存失败，当前笔迹仍保留，请重试"
            saveEnabled = true
            return false
        }
    }

    func beginExport() -> Bool {
        guard annotationsLoaded else {
            annotationStatus = "批注数据不可用，为避免误导出，请先修复批注文件"
            return false
        }
        guard activeStrokeIndex == nil, !dirty else {
            annotationStatus = "请先结束当前笔画并保存批注，再导出"
            return false
        }
        guard !exporting else { return false }
        return true
    }

    func validateExportRange(_ input: String) -> [Int]? {
        do {
            return try PDFPageRangeParser.parse(input, pageCount: pageCount)
        } catch let failure as PDFRangeFailure {
            annotationStatus = failure.message(pageCount: pageCount)
            return nil
        } catch {
            annotationStatus = PDFRangeFailure.format.message(pageCount: pageCount)
            return nil
        }
    }

    func exportPages(_ selection: [Int], quality: PDFExportQuality = .standard) {
        guard beginExport(), !selection.isEmpty else { return }
        let session = beginExportSession(selectionCount: selection.count, quality: quality)
        let cancellation = PDFExportCancellation()
        exportCancellation = cancellation
        let snapshot = strokesByPage
        let record = record
        let store = store
        DispatchQueue.global(qos: .userInitiated).async {
            let result = Result { try store.exportComposite(
                for: record, selectedPages: selection, pages: snapshot,
                quality: quality, isCancelled: { cancellation.isCancelled }) }
            DispatchQueue.main.async { [weak self] in
                self?.finishExport(result, session: session,
                                  selectionCount: selection.count, quality: quality)
            }
        }
    }

    @discardableResult
    internal func beginExportSession(selectionCount: Int, quality: PDFExportQuality) -> Int {
        exportSession += 1
        let session = exportSession
        exportQuality = quality
        exporting = true
        exportDocument = nil
        annotationStatus = "正在生成 \(selectionCount) 页\(quality.label)合成 PDF…"
        return session
    }

    @discardableResult
    internal func finishExport(_ result: Result<Data, Error>, session: Int,
                               selectionCount: Int, quality: PDFExportQuality) -> Bool {
        guard !closed, session == exportSession else { return false }
        exporting = false
        switch result {
        case .success(let data):
            exportDocument = PDFExportDocument(data: data)
            annotationStatus = "已生成 \(selectionCount) 页\(quality.label)合成 PDF，请选择保存位置"
        case .failure(let error):
            annotationStatus = Self.exportFailureStatus(error)
        }
        return true
    }

    private static func exportFailureStatus(_ error: Error) -> String {
        guard let failure = error as? PDFCompositeExportFailure else {
            return "导出失败，原 PDF 和批注未更改；请重试"
        }
        switch failure {
        case .pixelCapacity:
            return "页面尺寸超过 \(PDFExportQuality.maxPagePixels / 10_000) 万像素上限，当前清晰度无法导出；尚未写出文件"
        case .sourceGeometry:
            return "源 PDF 页面尺寸无效，未生成导出文件"
        case .cancelled:
            return "导出已取消，原 PDF 和批注未更改，可重新导出"
        case .sourceChanged:
            return "源 PDF 已变化，已停止导出；原批注未更改，请重新导入并核对"
        case .invalidDocument:
            return "PDF 页数或内容已变化，已停止导出；原 PDF 和批注未更改"
        case .rendering:
            return "导出渲染失败，原 PDF 和批注未更改；请重试"
        }
    }

    func completeExport(saved: Bool) {
        exportSession += 1
        exportDocument = nil
        annotationStatus = saved
            ? "合成 PDF 已导出（\(exportQuality.label)），原 PDF 未更改"
            : "已取消或导出未完成，原 PDF 和批注未更改"
    }

    func exportPickerDismissed() {
        guard exportDocument != nil else { return }
        let session = exportSession
        // SwiftUI can omit the completion callback for an interactive
        // dismissal. Allow the system success/failure callback to settle
        // first, and ignore this fallback if another export has started.
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.75) { [weak self] in
            guard let self, !self.closed, self.exportSession == session,
                  self.exportDocument != nil else { return }
            self.completeExport(saved: false)
        }
    }

    func close() {
        activeStrokeIndex = nil
        closed = true
        generation += 1
        exportSession += 1
        exportCancellation?.cancel()
        queue.cancelAllOperations()
    }
}

/// NavigationStack's interactive pop bypasses the explicit discard confirmation.
private struct PDFReaderPopGestureGate: UIViewControllerRepresentable {
    final class Coordinator {
        weak var navigationController: UINavigationController?
        var originalEnabled: Bool?
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIViewController(context: Context) -> UIViewController { UIViewController() }

    func updateUIViewController(_ controller: UIViewController, context: Context) {
        guard let navigation = controller.navigationController else { return }
        if context.coordinator.navigationController !== navigation {
            context.coordinator.navigationController = navigation
            context.coordinator.originalEnabled = navigation.interactivePopGestureRecognizer?.isEnabled
        }
        navigation.interactivePopGestureRecognizer?.isEnabled = false
    }

    static func dismantleUIViewController(_ controller: UIViewController, coordinator: Coordinator) {
        let navigation = coordinator.navigationController
        let enabled = coordinator.originalEnabled ?? true
        DispatchQueue.main.async { navigation?.interactivePopGestureRecognizer?.isEnabled = enabled }
    }
}

struct PDFReaderView: View {
    @StateObject private var model: PDFReaderModel
    @Environment(\.dismiss) private var dismiss
    @State private var confirmDiscard = false
    @State private var showExportRange = false
    @State private var rangeText = ""
    @State private var showExporter = false
    @GestureState private var dragActive = false

    init(record: PDFDocumentRecord, store: PDFLibraryStore) {
        _model = StateObject(wrappedValue: PDFReaderModel(record: record, store: store))
    }

    var body: some View {
        VStack(spacing: 8) {
            HStack {
                Button("上一页") { model.previous() }
                    .disabled(model.pageIndex == 0)
                    .accessibilityIdentifier("pdf-previous")
                Text(model.pageLabel).monospacedDigit()
                    .accessibilityIdentifier("pdf-page-label")
                    .accessibilityValue(model.pageLabel)
                Button("下一页") { model.next() }
                    .disabled(model.pageIndex == model.pageCount - 1)
                    .accessibilityIdentifier("pdf-next")
            }.padding(.horizontal)
            Text(model.renderStatus).font(.caption).foregroundStyle(.secondary)
                .accessibilityIdentifier("pdf-render-status")
            HStack(spacing: 12) {
                Button("保存批注") { _ = model.saveAnnotations() }
                    .disabled(!model.saveEnabled)
                    .accessibilityIdentifier("pdf-save-annotations")
                Button("导出 PDF") {
                    if model.beginExport() {
                        rangeText = "1-\(model.pageCount)"
                        showExportRange = true
                    }
                }
                .disabled(model.exporting)
                .accessibilityIdentifier("pdf-export")
                Text(model.annotationStatus).font(.caption).foregroundStyle(.secondary)
                    .accessibilityIdentifier("pdf-annotation-status")
                Spacer()
            }.padding(.horizontal, 20)
            if let image = model.image, model.renderedPageIndex == model.pageIndex {
                GeometryReader { proxy in
                    ZStack {
                        Color.white
                        Image(uiImage: image).resizable().scaledToFit()
                            .accessibilityIdentifier("pdf-page-image")
                            .accessibilityLabel("PDF 第 \(model.pageIndex + 1) 页位图")
                        Canvas { context, size in
                            drawAnnotations(context: &context, size: size, image: image)
                        }
                        .allowsHitTesting(model.canAnnotate)
                        .gesture(DragGesture(minimumDistance: 0, coordinateSpace: .local)
                            .updating($dragActive) { _, state, _ in state = true }
                            .onChanged { value in
                                guard let point = model.pagePoint(at: value.location, in: proxy.size) else { return }
                                if model.isDrawing {
                                    model.appendAnnotation(at: point)
                                } else {
                                    model.beginAnnotation(at: point)
                                }
                            }
                            .onEnded { value in
                                model.endAnnotation(
                                    at: model.pagePoint(at: value.location, in: proxy.size))
                            })
                        .onChange(of: dragActive) { _, active in
                            if !active { model.endAnnotation(at: nil) }
                        }
                        .accessibilityElement(children: .ignore)
                        .accessibilityIdentifier("pdf-annotation-canvas")
                        .accessibilityLabel("PDF 批注层")
                        .accessibilityValue("第 \(model.pageIndex + 1) 页 \(model.pageStrokes.count) 笔")
                    }
                }
                .padding(.horizontal, 12).padding(.bottom, 12)
            } else {
                Spacer()
            }
        }
        .navigationTitle(recordTitle)
        .navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden(true)
        .toolbar {
            ToolbarItem(placement: .navigationBarLeading) {
                Button("返回") {
                    if model.hasUnsavedChanges { confirmDiscard = true } else { dismiss() }
                }
                .accessibilityIdentifier("pdf-back")
            }
        }
        .alert("有未保存批注", isPresented: $confirmDiscard) {
            Button("保存并返回") {
                if model.saveAnnotations() { dismiss() }
            }
            Button("放弃并返回", role: .destructive) { dismiss() }
            Button("继续编辑", role: .cancel) {}
        } message: {
            Text("保存后返回，或放弃本次未保存的修改。")
        }
        .alert("导出页范围与清晰度", isPresented: $showExportRange) {
            TextField("例如 1-3,5", text: $rangeText)
                .accessibilityIdentifier("pdf-export-range")
            Button("取消", role: .cancel) {}
            Button("标准导出（1.5×）") {
                if let selection = model.validateExportRange(rangeText) {
                    model.exportPages(selection, quality: .standard)
                }
            }
            Button("高清导出（2.0×）") {
                if let selection = model.validateExportRange(rangeText) {
                    model.exportPages(selection, quality: .high)
                }
            }
        } message: {
            Text("按 PDF 原页序合并重复页；导出为逐页合成的不可搜索 PDF。单页最多 1200 万像素。")
        }
        .fileExporter(isPresented: $showExporter, document: model.exportDocument,
                      contentType: .pdf, defaultFilename: exportFilename) { result in
            switch result {
            case .success: model.completeExport(saved: true)
            case .failure: model.completeExport(saved: false)
            }
        }
        .onChange(of: model.exportDocument != nil) { _, ready in
            if ready { showExporter = true }
        }
        .onChange(of: showExporter) { _, presented in
            if !presented { model.exportPickerDismissed() }
        }
        .background(PDFReaderPopGestureGate())
        .onAppear { model.start() }
        .onDisappear { model.close() }
    }

    private var recordTitle: String { model.record.title }

    private var exportFilename: String {
        let base = (model.record.title as NSString).deletingPathExtension
            .replacingOccurrences(of: "/", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return (base.isEmpty ? "PDF" : base) + "-export.pdf"
    }

    private func drawAnnotations(context: inout GraphicsContext, size: CGSize, image: UIImage) {
        let rect = PDFReaderModel.aspectFitRect(imageSize: image.size, in: size)
        guard rect.width > 0, rect.height > 0 else { return }
        let ink = Color(red: 29 / 255, green: 78 / 255, blue: 216 / 255)
        for stroke in model.pageStrokes {
            guard !stroke.points.isEmpty else { continue }
            func point(_ value: PDFInkPoint) -> CGPoint {
                CGPoint(x: rect.minX + CGFloat(value.x) * rect.width,
                        y: rect.minY + CGFloat(value.y) * rect.height)
            }
            if stroke.points.count == 1 {
                let center = point(stroke.points[0])
                let radius = CGFloat(stroke.width) * min(rect.width, rect.height) / 2
                context.fill(Path(ellipseIn: CGRect(x: center.x - radius, y: center.y - radius,
                                                    width: radius * 2, height: radius * 2)), with: .color(ink))
                continue
            }
            var path = Path()
            path.move(to: point(stroke.points[0]))
            for value in stroke.points.dropFirst() { path.addLine(to: point(value)) }
            context.stroke(path, with: .color(ink), style: StrokeStyle(
                lineWidth: CGFloat(stroke.width) * min(rect.width, rect.height), lineCap: .round, lineJoin: .round))
        }
    }
}
