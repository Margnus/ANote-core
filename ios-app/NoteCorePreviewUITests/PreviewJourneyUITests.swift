import XCTest

/// Separate automation process: no @testable import, model calls or launch fixtures.
final class PreviewJourneyUITests: XCTestCase {
    private let app = XCUIApplication(bundleIdentifier: "dev.notecore.preview")

    override func setUpWithError() throws {
        continueAfterFailure = false
        XCUIDevice.shared.orientation = .portrait
    }

    private func value(_ element: XCUIElement, _ expected: String) {
        let predicate = NSPredicate(format: "value == %@", expected)
        XCTAssertTrue(element.waitForExistence(timeout: 10))
        expectation(for: predicate, evaluatedWith: element)
        waitForExpectations(timeout: 10)
    }

    private func label(_ element: XCUIElement, _ expected: String) {
        XCTAssertTrue(element.waitForExistence(timeout: 10))
        expectation(for: NSPredicate(format: "label == %@", expected), evaluatedWith: element)
        waitForExpectations(timeout: 10)
    }

    private func screenshot(_ name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    private func chooseTool(_ name: String) {
        let button = app.buttons[name]
        XCTAssertTrue(button.waitForExistence(timeout: 10))
        XCTAssertTrue(button.isHittable)
        button.tap()
    }

    private func draw(_ y: CGFloat) {
        let canvas = app.otherElements["note-canvas"]
        XCTAssertTrue(canvas.waitForExistence(timeout: 10))
        XCTAssertTrue(canvas.isHittable)
        let start = canvas.coordinate(withNormalizedOffset: CGVector(dx: 0.3, dy: y))
        let end = canvas.coordinate(withNormalizedOffset: CGVector(dx: 0.6, dy: y + 0.08))
        start.press(forDuration: 0.05, thenDragTo: end)
    }

    func testPenSlotAttributesPersistAcrossProcessRestart() {
        let title = "PenSlotUI-" + UUID().uuidString
        app.launch()
        XCTAssertTrue(app.buttons["新建笔记"].waitForExistence(timeout: 15))
        app.buttons["新建笔记"].tap()
        let titleButton = app.buttons["note-title"]
        XCTAssertTrue(titleButton.waitForExistence(timeout: 15))
        titleButton.tap()
        let field = app.alerts.textFields.firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        field.tap()
        let old = field.value as? String ?? ""
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: old.count) + title)
        value(field, title)
        app.alerts.buttons["完成"].tap()
        let renamed = app.buttons.matching(NSPredicate(format: "identifier == %@ AND label == %@", "note-title", title))
        XCTAssertTrue(renamed.firstMatch.waitForExistence(timeout: 15))

        let slot1 = app.buttons["pen-slot-1"]
        XCTAssertTrue(slot1.waitForExistence(timeout: 10))
        tapPenControl("reset-pen-slots")
        value(slot1, "当前 MONOLINE #ff000000 2.0")
        tapPenControl("pen-slot-4")
        let slot4 = app.buttons["pen-slot-4"]
        XCTAssertTrue(slot4.waitForExistence(timeout: 10))
        value(slot4, "当前 MONOLINE #ff16a34a 2.0")
        app.scrollViews.firstMatch.swipeLeft()

        tapPenControl("pen-color-red")
        value(slot4, "当前 MONOLINE #ffce4d52 2.0")
        tapPenControl("pen-width-coarse")
        value(slot4, "当前 MONOLINE #ffce4d52 9.0")
        tapPenControl("pen-kind-highlighter")
        value(slot4, "当前 HIGHLIGHTER #ffce4d52 9.0")

        app.buttons["保存"].tap()
        app.buttons["返回"].tap()
        let saved = app.buttons.containing(.staticText, identifier: title).firstMatch
        XCTAssertTrue(saved.waitForExistence(timeout: 15))

        app.terminate()
        XCTAssertTrue(app.wait(for: .notRunning, timeout: 10))
        app.launch()
        XCTAssertTrue(saved.waitForExistence(timeout: 15))
        saved.tap()
        let reopenedSlot4 = app.buttons["pen-slot-4"]
        XCTAssertTrue(reopenedSlot4.waitForExistence(timeout: 10))
        value(reopenedSlot4, "当前 HIGHLIGHTER #ffce4d52 9.0")
        screenshot("pen-slot-persisted")
        tapPenControl("pen-slot-1")
        value(app.buttons["pen-slot-1"], "当前 MONOLINE #ff000000 2.0")
        app.buttons["返回"].tap()
        XCTAssertTrue(app.buttons["新建笔记"].waitForExistence(timeout: 15))
    }

    func testTwoPageInkHistoryBackgroundSaveAndProcessReopen() {
        let title = "AppleUI-" + UUID().uuidString
        app.launch()
        XCTAssertTrue(app.buttons["新建笔记"].waitForExistence(timeout: 15))
        app.buttons["新建笔记"].tap()
        let titleButton = app.buttons["note-title"]
        XCTAssertTrue(titleButton.waitForExistence(timeout: 15))
        titleButton.tap()
        let field = app.alerts.textFields.firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        field.tap()
        let old = field.value as? String ?? ""
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: old.count) + title)
        value(field, title)
        app.alerts.buttons["完成"].tap()
        // SwiftUI may replace the accessibility element when the alert closes.
        let renamed = app.buttons.matching(NSPredicate(format: "identifier == %@ AND label == %@", "note-title", title))
        XCTAssertTrue(renamed.firstMatch.waitForExistence(timeout: 15))

        let canvas = app.otherElements["note-canvas"]
        value(canvas, "0笔")
        draw(0.35)
        value(canvas, "1笔")
        draw(0.55)
        value(canvas, "2笔")
        app.buttons["撤销"].tap()
        value(canvas, "1笔")
        XCTAssertTrue(app.buttons["重做"].isEnabled)
        app.buttons["重做"].tap()
        value(canvas, "2笔")
        // Exercise actual eraser input and history through ordinary UI.
        chooseTool("橡皮工具")
        let eraseStart = canvas.coordinate(withNormalizedOffset: CGVector(dx: 0.35, dy: 0.30))
        let eraseEnd = canvas.coordinate(withNormalizedOffset: CGVector(dx: 0.55, dy: 0.46))
        eraseStart.press(forDuration: 0.05, thenDragTo: eraseEnd)
        value(canvas, "1笔")
        screenshot("eraser-deleted-one-stroke")
        app.buttons["撤销"].tap()
        value(canvas, "2笔")
        app.buttons["重做"].tap()
        value(canvas, "1笔")
        app.buttons["撤销"].tap()
        value(canvas, "2笔")
        chooseTool("钢笔工具")
        screenshot("page-one-two-strokes")

        app.buttons["加页"].tap()
        value(app.staticTexts["当前页码"], "2/2")
        value(canvas, "0笔")
        draw(0.45)
        value(canvas, "1笔")
        app.buttons["上一页"].tap()
        value(app.staticTexts["当前页码"], "1/2")
        value(canvas, "2笔")
        app.buttons["下一页"].tap()
        value(canvas, "1笔")
        app.buttons["放大"].tap()
        screenshot("page-two-zoomed")
        app.buttons["缩小"].tap()
        app.buttons["适合页面"].tap()
        XCUIDevice.shared.press(.home)
        // Observe the process without asking XCTest to snapshot a suspended UI.
        let backgrounded = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            let state = self.app.state
            return state == .runningBackground || state == .runningBackgroundSuspended
        }, object: nil)
        XCTAssertEqual(XCTWaiter.wait(for: [backgrounded], timeout: 15), .completed,
                       "Expected a running background process after Home, observed state \(app.state.rawValue)")
        app.activate()
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 15))
        value(canvas, "1笔")

        app.buttons["保存"].tap()
        let status = app.staticTexts["note-status"]
        expectation(for: NSPredicate(format: "label == %@", "已保存到本机 · 3 笔"), evaluatedWith: status)
        waitForExpectations(timeout: 15)
        screenshot("saved-three-strokes")
        app.buttons["返回"].tap()
        let saved = app.buttons.containing(.staticText, identifier: title).firstMatch
        XCTAssertTrue(saved.waitForExistence(timeout: 15))
        saved.tap()
        value(app.staticTexts["当前页码"], "1/2")
        value(canvas, "2笔")
        app.buttons["下一页"].tap()
        value(canvas, "1笔")
        app.buttons["返回"].tap()
        XCTAssertTrue(saved.waitForExistence(timeout: 15))
        app.terminate()
        XCTAssertTrue(app.wait(for: .notRunning, timeout: 10))
        app.launch()
        XCTAssertTrue(saved.waitForExistence(timeout: 15))
        saved.tap()
        value(app.staticTexts["当前页码"], "1/2")
        value(canvas, "2笔")
        app.buttons["下一页"].tap()
        value(canvas, "1笔")
        XCTAssertEqual(titleButton.label, title)
        screenshot("process-reopened-page-two")
        app.buttons["返回"].tap()
        XCTAssertTrue(saved.waitForExistence(timeout: 15))
    }

    func testPDFSystemPickerImportAndReopen() throws {
        app.launch()
        let entry = app.buttons["pdf-library-entry"]
        XCTAssertTrue(entry.waitForExistence(timeout: 15))
        entry.tap()
        let importButton = app.buttons["import-pdf"]
        XCTAssertTrue(importButton.waitForExistence(timeout: 10))
        let records = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "pdf-document-"))
        let existingIdentifiers = Set(records.allElementsBoundByIndex.map(\.identifier))
        importButton.tap()

        let picker = XCUIApplication(bundleIdentifier: "com.apple.DocumentManagerUICore.Service")
        XCTAssertTrue(picker.wait(for: .runningForeground, timeout: 20))
        let fixture = picker.cells.matching(NSPredicate(format: "label CONTAINS %@", "notecore-pdf-picker")).firstMatch
        if !fixture.waitForExistence(timeout: 8) {
            let search = picker.searchFields.firstMatch
            XCTAssertTrue(search.waitForExistence(timeout: 10), "PDF fixture and picker search are unavailable")
            search.tap()
            search.typeText("notecore-pdf-picker")
        }
        if !fixture.waitForExistence(timeout: 20) {
            print("PDF-PICKER-FIXTURE-MISSING\n\(picker.debugDescription)")
            XCTFail("PDF fixture not visible in system document picker search")
            return
        }
        fixture.tap()

        let status = app.staticTexts["pdf-status"]
        XCTAssertTrue(status.waitForExistence(timeout: 20))
        let imported = NSPredicate(format: "label CONTAINS %@ AND label CONTAINS %@",
                                   "已导入：4 页", "SHA-256 8c29b75c7131")
        expectation(for: imported, evaluatedWith: status)
        waitForExpectations(timeout: 30)

        let importedRecords = records.allElementsBoundByIndex.filter { !existingIdentifiers.contains($0.identifier) }
        XCTAssertEqual(importedRecords.count, 1, "Expected exactly one newly imported PDF record")
        let record = try XCTUnwrap(importedRecords.first)
        let recordIdentifier = record.identifier
        record.tap()
        value(app.staticTexts["pdf-page-label"], "1/4")
        label(app.staticTexts["pdf-render-status"], "第 1 页已渲染")
        XCTAssertFalse(app.buttons["pdf-previous"].isEnabled)
        XCTAssertTrue(app.buttons["pdf-next"].isEnabled)
        app.buttons["pdf-next"].tap()
        value(app.staticTexts["pdf-page-label"], "2/4")
        label(app.staticTexts["pdf-render-status"], "第 2 页已渲染")
        XCTAssertTrue(app.buttons["pdf-previous"].isEnabled)
        XCTAssertTrue(app.buttons["pdf-next"].isEnabled)
        let canvas = app.otherElements["pdf-annotation-canvas"]
        XCTAssertTrue(canvas.waitForExistence(timeout: 10))
        value(canvas, "第 2 页 0 笔")
        let strokeStart = canvas.coordinate(withNormalizedOffset: CGVector(dx: 0.30, dy: 0.40))
        let strokeEnd = canvas.coordinate(withNormalizedOffset: CGVector(dx: 0.65, dy: 0.58))
        strokeStart.press(forDuration: 0.05, thenDragTo: strokeEnd)
        value(canvas, "第 2 页 1 笔")
        app.buttons["pdf-save-annotations"].tap()
        label(app.staticTexts["pdf-annotation-status"], "批注已保存 · 共 1 笔")
        screenshot("pdf-system-picker-page-two-annotated")

        app.buttons["pdf-next"].tap()
        value(app.staticTexts["pdf-page-label"], "3/4")
        label(app.staticTexts["pdf-render-status"], "第 3 页已渲染")
        value(app.otherElements["pdf-annotation-canvas"], "第 3 页 0 笔")
        app.buttons["pdf-previous"].tap()
        value(app.staticTexts["pdf-page-label"], "2/4")
        label(app.staticTexts["pdf-render-status"], "第 2 页已渲染")
        value(app.otherElements["pdf-annotation-canvas"], "第 2 页 1 笔")
        let unsavedStart = canvas.coordinate(withNormalizedOffset: CGVector(dx: 0.32, dy: 0.64))
        let unsavedEnd = canvas.coordinate(withNormalizedOffset: CGVector(dx: 0.62, dy: 0.72))
        unsavedStart.press(forDuration: 0.05, thenDragTo: unsavedEnd)
        value(app.otherElements["pdf-annotation-canvas"], "第 2 页 2 笔")
        app.buttons["pdf-back"].tap()
        XCTAssertTrue(app.alerts["有未保存批注"].waitForExistence(timeout: 10))
        app.buttons["放弃并返回"].tap()
        XCTAssertTrue(importButton.waitForExistence(timeout: 10))

        app.terminate()
        XCTAssertTrue(app.wait(for: .notRunning, timeout: 10))
        app.launch()
        XCTAssertTrue(entry.waitForExistence(timeout: 15))
        entry.tap()
        let reopened = app.buttons[recordIdentifier]
        XCTAssertTrue(reopened.waitForExistence(timeout: 10))
        reopened.tap()
        value(app.staticTexts["pdf-page-label"], "1/4")
        label(app.staticTexts["pdf-render-status"], "第 1 页已渲染")
        screenshot("pdf-system-picker-process-reopen-page-one")
        app.buttons["pdf-next"].tap()
        value(app.staticTexts["pdf-page-label"], "2/4")
        label(app.staticTexts["pdf-render-status"], "第 2 页已渲染")
        value(app.otherElements["pdf-annotation-canvas"], "第 2 页 1 笔")
        screenshot("pdf-system-picker-process-reopen-annotation")
    }

    private func tapPenControl(_ identifier: String) {
        let button = app.buttons[identifier]
        XCTAssertTrue(button.waitForExistence(timeout: 10))
        let scroll = app.scrollViews.firstMatch
        XCTAssertTrue(scroll.waitForExistence(timeout: 5))
        let start = scroll.coordinate(withNormalizedOffset: CGVector(dx: 0.95, dy: 0.5))
        let end = scroll.coordinate(withNormalizedOffset: CGVector(dx: 0.05, dy: 0.5))
        var swipes = 0
        while !button.isHittable && swipes < 4 {
            start.press(forDuration: 0.05, thenDragTo: end)
            swipes += 1
        }
        XCTAssertTrue(button.isHittable)
        button.tap()
    }
}
