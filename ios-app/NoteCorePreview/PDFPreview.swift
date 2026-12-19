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

    init(directory: URL? = nil,
         copyItem: @escaping (URL, URL) throws -> Void = { source, destination in
             try FileManager.default.copyItem(at: source, to: destination)
         }) {
        self.directory = directory ?? FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("PDFlibrary", isDirectory: true)
        self.copyItem = copyItem
    }

    func list() throws -> [PDFDocumentRecord] {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let urls = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "json" }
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

    private func sha256(_ url: URL, expectedSize: Int64) throws -> String {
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
            status = finalStatus ?? (records.isEmpty ? "导入成功后会显示在这里。" : "共 \(records.count) 份 PDF；批注与导出将在后续阶段接入。")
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

final class PDFReaderModel: ObservableObject {
    @Published private(set) var pageIndex = 0
    @Published private(set) var image: UIImage?
    @Published private(set) var renderedPageIndex: Int?
    @Published private(set) var renderStatus = "正在打开 PDF…"
    let record: PDFDocumentRecord
    private let document: PDFDocument?
    private let queue: OperationQueue = {
        let queue = OperationQueue()
        queue.name = "NoteCore-pdf-reader"
        queue.maxConcurrentOperationCount = 1
        queue.qualityOfService = .userInitiated
        return queue
    }()
    private var generation = 0
    private var started = false

    init(record: PDFDocumentRecord, store: PDFLibraryStore) {
        self.record = record
        self.document = PDFDocument(url: store.fileURL(record.id))
    }

    var pageCount: Int { record.pageCount }
    var pageLabel: String { "\(pageIndex + 1)/\(pageCount)" }

    func start() {
        guard !started else { return }
        started = true
        renderCurrentPage()
    }

    func previous() { select(pageIndex - 1) }
    func next() { select(pageIndex + 1) }

    private func select(_ index: Int) {
        guard index >= 0, index < pageCount, index != pageIndex else { return }
        pageIndex = index
        generation += 1
        image = nil
        renderedPageIndex = nil
        renderCurrentPage()
    }

    private func renderCurrentPage() {
        guard started else { return }
        guard let document else {
            image = nil
            renderedPageIndex = nil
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
            renderStatus = "第 \(index + 1) 页已渲染"
        } else {
            image = nil
            renderedPageIndex = nil
            renderStatus = "第 \(index + 1) 页渲染失败，请重试或返回"
        }
    }

    func close() {
        generation += 1
        queue.cancelAllOperations()
    }
}

struct PDFReaderView: View {
    @StateObject private var model: PDFReaderModel
    @Environment(\.dismiss) private var dismiss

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
            if let image = model.image, model.renderedPageIndex == model.pageIndex {
                Image(uiImage: image).resizable().scaledToFit()
                    .padding(.horizontal, 12).padding(.bottom, 12)
                    .accessibilityIdentifier("pdf-page-image")
                    .accessibilityLabel("PDF 第 \(model.pageIndex + 1) 页位图")
            } else {
                Spacer()
            }
        }
        .navigationTitle(recordTitle)
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { model.start() }
        .onDisappear { model.close() }
    }

    private var recordTitle: String { model.record.title }
}
