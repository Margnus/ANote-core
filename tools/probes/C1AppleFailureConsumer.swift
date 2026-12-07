import Foundation
import NoteCanvasPrototype

func validatedBudget(_ inputBytes: Int64) -> DocumentBudgetCreation {
    DocumentBudget.companion.validated(maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
        journalEntries: 4096, journalBytes: 32 * 1024 * 1024, identityBytes: 4 * 1024 * 1024,
        historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: inputBytes)
}

let arguments = CommandLine.arguments.dropFirst()
if arguments.elementsEqual(["--ready"]) {
    precondition(validatedBudget(2248).budget?.inputBytes == 2248)
    print("C1_SDK_READY")
    exit(0)
}
precondition(arguments.count == 2)
let files = arguments.map { URL(fileURLWithPath: $0) }
let pending = try Data(contentsOf: files[0])
let committed = try Data(contentsOf: files[1])
let pendingText = String(decoding: pending, as: UTF8.self)
let committedText = String(decoding: committed, as: UTF8.self)

func expectNSError(_ action: () throws -> Void) -> String {
    do {
        try action()
        preconditionFailure("Expected the exported throws channel")
    } catch {
        let bridged = error as NSError
        precondition(bridged.userInfo["KotlinException"] != nil)
        return bridged.domain
    }
}

let invalidBudget = validatedBudget(-1)
precondition(invalidBudget.failure == .inputBytes && invalidBudget.budget == nil)
let exactBudget = validatedBudget(2248).budget!
let constructorDomain = expectNSError {
    _ = try DocumentBudget(maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
        journalEntries: 4096, journalBytes: 32 * 1024 * 1024, identityBytes: 4 * 1024 * 1024,
        historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: -1)
}
let copyDomain = expectNSError {
    _ = try exactBudget.doCopy(maxPages: exactBudget.maxPages, maxObjects: exactBudget.maxObjects,
        liveBytes: exactBudget.liveBytes, journalEntries: exactBudget.journalEntries,
        journalBytes: exactBudget.journalBytes, identityBytes: exactBudget.identityBytes,
        historyEntries: exactBudget.historyEntries, historyBytes: exactBudget.historyBytes, inputBytes: -1)
}
precondition(exactBudget.inputBytes == 2248)

#if CURRENT_CANDIDATE
let supportedHighlight = PreviewDocumentReader.shared.read(
    text: committedText.replacingOccurrences(of: "\tMONOLINE\t", with: "\tHIGHLIGHTER\t"))
precondition(supportedHighlight.failure == nil && supportedHighlight.root != nil)
let unsupportedKind = "PRESSURE"
#else
let unsupportedKind = "HIGHLIGHTER"
#endif
let unsupported = PreviewDocumentReader.shared.read(
    text: committedText.replacingOccurrences(of: "\tMONOLINE\t", with: "\t\(unsupportedKind)\t"))
precondition(unsupported.failure == .unsupportedPreviewContent && unsupported.root == nil)
let invalidRecovery = PreviewRecoveryCodec.shared.read(text: "unrecognized checkpoint")
precondition(invalidRecovery.failure == .invalidOrUnsupportedFormat && invalidRecovery.snapshot == nil)
let decodeDomain = expectNSError {
    _ = try PreviewRecoveryCodec.shared.decode(text: "unrecognized checkpoint")
}

let checkpoint = PreviewRecoveryCodec.shared.read(text: pendingText).snapshot!
let refused = PagedPreviewNotebook.companion.openRecovery(snapshot: checkpoint,
    sessionNonce: "failure-capacity", budget: validatedBudget(2247).budget!, ownerCheck: {})
precondition(refused.failure == .inputCapacity && refused.notebook == nil)
let opened = PagedPreviewNotebook.companion.openRecovery(snapshot: checkpoint,
    sessionNonce: "failure-exact", budget: exactBudget, ownerCheck: {})
precondition(opened.failure == nil)
let notebook = opened.notebook!
let originalRevision = notebook.changeVersion
precondition(notebook.pageAt(index: -1) == nil && notebook.pageAt(index: notebook.pageCount) == nil)
precondition(notebook.strokeAt(index: -1) == nil && notebook.strokeAt(index: 0) == nil)
#if CURRENT_CANDIDATE
let edit = notebook.edit(request: PreviewEditSelectPen(argb: -1, width: .nan, kind: .monoline))
#else
let edit = notebook.edit(request: PreviewEditSelectPen(argb: -1, width: .nan))
#endif
precondition(!edit.accepted && edit.failure?.kind == .invalidArgument && edit.rootRevision == originalRevision)
precondition(notebook.inputReservedByteCharge == 2248 && notebook.pendingInk()?.samples.size == 4)
let preserved = try notebook.captureRecovery().encode()
precondition(Data(preserved.utf8) == pending)
precondition(notebook.retryPendingStroke() && notebook.retryPendingStroke())
precondition(notebook.changeVersion == 2 && notebook.strokeCount == 1 && notebook.inputReservedByteCharge == 0)
let recovered = try notebook.capture().encode()
precondition(Data(recovered.utf8) == committed)

#if CURRENT_CANDIDATE
// Construct tool coordinates through the recoverable boundary, not raw preconditions.
precondition(PointD.companion.validated(x: .nan, y: 0) == nil)
precondition(PointD.companion.validated(x: 0, y: .infinity) == nil)
func point(_ x: Double, _ y: Double) -> PointD {
    guard let value = PointD.companion.validated(x: x, y: y) else { preconditionFailure("Valid point refused") }
    return value
}
let negativeZero = point(-0.0, 0)
precondition(negativeZero.x.bitPattern == (-0.0 as Double).bitPattern)
let anchor = point(0, 0)
let polygon = [point(90, 190), point(140, 190), point(140, 230), point(90, 230)]
let invalidErase = notebook.edit(request: PreviewEditEraseStrokes(path: [], radius: 1))
precondition(!invalidErase.accepted && invalidErase.failure?.kind == .invalidArgument)
let emptyDelete = notebook.edit(request: PreviewEditDeleteSelection.shared)
precondition(!emptyDelete.accepted && emptyDelete.failure?.kind == .emptySelection)
precondition(notebook.edit(request: PreviewEditLassoSelect(polygon: polygon)).accepted)
precondition(notebook.changeVersion == 2)
let invalidTransform = notebook.edit(request: PreviewEditTransformSelection(dx: .nan, dy: 0, scaleFactor: 1, anchor: anchor))
precondition(!invalidTransform.accepted && invalidTransform.failure?.kind == .invalidArgument)
let afterRejectedTool = try notebook.capture().encode()
precondition(Data(afterRejectedTool.utf8) == committed)
precondition(notebook.edit(request: PreviewEditTransformSelection(dx: 5, dy: 7, scaleFactor: 1, anchor: anchor)).accepted)
precondition(notebook.pointX(index: 0, point: 0) == 105)
precondition(notebook.edit(request: PreviewEditUndo.shared).accepted)
precondition(notebook.pointX(index: 0, point: 0) == 100)
precondition(notebook.edit(request: PreviewEditLassoSelect(polygon: polygon)).accepted)
precondition(notebook.edit(request: PreviewEditDeleteSelection.shared).accepted && notebook.strokeCount == 0)
precondition(notebook.edit(request: PreviewEditUndo.shared).accepted && notebook.strokeCount == 1)
precondition(notebook.edit(request: PreviewEditEraseStrokes(path: [point(100, 200), point(130, 215)], radius: 1)).accepted)
precondition(notebook.strokeCount == 0)
precondition(notebook.edit(request: PreviewEditUndo.shared).accepted && notebook.strokeCount == 1)
#endif

var result: [String: Any] = [
    "pid": ProcessInfo.processInfo.processIdentifier,
    "budget_typed": "INPUT_BYTES",
    "budget_constructor_nserror": constructorDomain,
    "budget_copy_nserror": copyDomain,
    "unsupported_document_typed": "UNSUPPORTED_PREVIEW_CONTENT",
    "malformed_recovery_typed": "INVALID_OR_UNSUPPORTED_FORMAT",
    "malformed_recovery_nserror": decodeDomain,
    "recovery_refused_bytes": 2247,
    "recovery_admitted_bytes": 2248,
    "missing_index_is_nil": true,
    "invalid_edit_preserved_pending": true,
    "retry_preserved_checkpoint_bytes": true,
]
#if CURRENT_CANDIDATE
result["tool_commands_verified"] = true
result["point_factory_invalid_values_refused"] = true
#endif
let receipt = try JSONSerialization.data(withJSONObject: result, options: [.sortedKeys])
print(String(decoding: receipt, as: UTF8.self))
