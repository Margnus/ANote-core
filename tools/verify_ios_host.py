#!/usr/bin/env python3
"""Run source-bound iOS app-host API/file/render tests, independently of desktop UI automation."""
import argparse
import hashlib
import json
import re
import subprocess
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT/'ios-app/build/host-tests'
EXPECTED = {
    'testUnifiedMigrationRollbackRetryAndTrashABA()',
    'testUnifiedModelTransactionFailureKeepsLedgerAndBothGenerations()',
    'testControlledMixedPressureToolsThroughOriginalPreviewModel()',
    'testControlledPressureInputMatchesActiveFallbackAndProvider()',
    'testHighlighterOriginalModelSavesAndFreshModelReopensCanonicalInk()',
    'testToolGesturesConsumeUpWithoutMove()',
    'testOriginalModelSourceCheckpointSurvivesSqliteRollback()',
    'testDocumentCapacityRejectsUIKitDownBeforeReadingScalars()',
    'testCancelledWindowOpenPreservesIdlePendingRecovery()',
    'testAndroidViewCheckpointWaitsForExactAppleWorkerBudgetBeforeWrite()',
    'testAndroidViewWorkerCheckpointBudgetAndOriginalAppleSave()',
    'testRefusedRecoveryOpenPreservesUnsavedOriginalPending()',
    'testReopenRetainedSnapshotUsesPrecedingWriteAcknowledgement()',
    'testInvalidLocalFileIdentityRefusesBeforeIOAndPreservesCurrentInput()',
    'testOriginalDensePageYieldsForSaveAndPublishesOnlyCompleteProvider()',
    'testOriginalWindowRendersAndReopensTheSameDensePrefixAsAndroid()',
    'testOriginalProviderInputHistoryAndSaveFlightRetainIndependentResponsibilities()',
    'testAtomicWriteProcessBoundary()',
    'testCapturedStrokeTraversalRemainsImmutableAfterPageUndoAndRetirement()',
    'testRawBudgetFailuresDoNotTrapAndPreviewStillChecksPolicy()',
    'testWindowDeparturePreservesAuthorityAndBoundsPresentationIdentities()',
    'testWindowPendingRecoveryRequiresOriginalWriteBeforeLastDeparture()',
    'testHostingWindowsKeepLocalNavigationThroughHierarchyReplacement()',
    'testExportResultRoutesOnlyToRequestWindowAndCancelsOnDisappearance()',
    'testLateWindowOpenCannotReplaceEditorOrAttachAfterDisappearance()',
    'testSiblingSurfaceCannotCancelOrAppendAnotherAcceptedInput()',
    'testEraserRejectsOversizedTouchBatchesAndRetriesAtExactLimit()',
    'testSecondaryFingerCannotTakeOverOrCancelPencilEraser()',
    'testLassoOverflowPreservesSelectionAndExactLimitCanRetry()',
    'testLassoMoveCanUndoRedoAndSurvivesModelReopen()',
    'testOwnerReferenceDropKeepsFailedWriteUntilOriginalRetirement()',
    'testOwnerReferenceDropKeepsProviderUntilOriginalRetirement()',
    'testCatalogCapacityPreservesCompleteOldRowsAndChargesRetainedOverlay()',
    'testExportResultCapacityRefusalKeepsSourceAndExactChargeUntilConsumerRelease()',
    'testMaximumProducerBatchPreservesAllScalarsAndRejectsOversizeBeforeRecovery()',
    'testPublicReadingModeBlocksDirectEditsAndKeepsActivePrefix()',
    'testKnownReadRefusalsReachOwnerSeparatelyFromIOAndUnknown()',
    'testCatalogRetryKeepsUnreadableNoteAndClearsFailure()',
    'testValidatedCreationRejectsRawParametersAndModelUsesFactoryNotebook()',
    'testPendingRecoveryOriginalModelFailureRetryNewOwnerAndCanonicalReopen()',
    'testValidatedOpeningReturnsTypedFailureAndUsesOriginalNotebook()',
    'testFullSaveLedgerRejectsRetirementUntilRetainedWritesAreExplicitlyRetried()',
    'testRetiringOwnerKeepsUnknownUntilReadOnlyReleaseReconciliation()',
    'testOwnerRetirementWritesAcceptedRootThenStopsAndReleasesOwner()',
    'testOwnerRetirementRetainsFailedWritesUntilExplicitRepairAndRetry()',
    'testOwnerRetirementRefusesActiveInputAndOutstandingExportWithoutCancellingThem()',
    'testRetiringOwnerSurvivesExternalProviderUntilRealReleaseAndWorkerStop()',
    'testRetiringOwnerAcknowledgesLateWorkerAndFinishesQueuedSaveBeforeRelease()',
    'testSavedIdentitySkipsUnchangedIOButChangedFailureRemainsRetryable()',
    'testPendingExportKeepsFirstCapturedContentUntilConsumerClearsIt()',
    'testLateExportCannotPresentBackupAfterLeavingItsNote()',
    'testReleasingExportBudgetResumesWaitingSave()',
    'testNativeScalarBatchBridgeValidatesLengthsAndCopiesAcceptedData()',
    'testTypedEditModelRejectsInvalidParametersWithoutLosingActiveInk()',
    'testAuthorityConstructionFailureIsRecoverableInSwift()',
    'testCoalescedDownMoveUpRetainsEveryRealSampleAndNoPredictions()',
    'testNilAndEmptyCoalescedFallbackKeepsEqualTimestampPoints()',
    'testInvalidTerminalValuesRejectWholeUnfinishedStrokeAndRecover()',
    'testCoordinateSnapshotAndResizeCancelRejectsLateUp()',
    'testPreviewRetainedProviderSurvivesCloseAndBlocksNewPoolUntilCallback()',
    'testProviderRetentionDelaysReleaseAndForeignCallbackSettlesOnlyOnOwner()',
    'testSweptWorkerDiscardsObsoleteRasterAndWaitsForProviderRelease()',
    'testNativeMixedTileDependenciesAndProviderRetirement()',
    'testProviderUnknownReconciliationRequiresRealReleaseReceipt()',
    'testPreviewUIViewConsumesSharedFrameThenDetachKeepsStorageUsable()',
    'testPreviewViewDisappearsWhileRenderRunsAndModelAcknowledgesAfterClose()',
    'testPreviewUnknownReleaseStaysWithModelUntilReadOnlyReconciliation()',
    'testPreviewPageViewportAndSizeChangeUseCompleteFallbackBeforeNewFrame()',
    'testMultiTileFrameCopiesEntireNativeImageAndClosesAfterHeldReader()',
    'testCompleteCanonicalPageCompositesBeforeAckAndDrainsHeldImage()',
    'testFixedScrollZoomQueueAndHeldReaderTrace()',
    'testForeignThreadCannotReleaseHolderAndThrowingReceiveRedelivers()',
    'testSwiftWorkerRendersActualPixelsAndCloseKeepsNativeBudget()',
    'testExactResultRedeliveryAndFrameChangeBeforeAck()',
    'testCancelledQueuedJobAndUnknownComputeRequireAckAndReconciliation()',
    'testCopyFailureCleanupUnknownReturnsHolderAndNoDestructiveRetry()',
    'testOldImageRejectsDrawAndInsufficientCopyBudgetKeepsPermitFree()',
    'testSharedBrushContoursMatchAnalyticCoverageOffscreen()',
    'testActualAndroidFileImportsFreshIdsAndExportsAllPages()',
    'testCandidateHighlighterSingleFillAndSeparateStrokeAlpha()',
    'testCandidatePressureEndpointWidthsUseCommonGeometry()',
    'testCandidateReflectedAffineRemainsFilled()',
    'testCandidateRendererPreservesCallerCurrentPath()',
    'testFailedSaveRetainsRootAcrossCloseAndRepair()',
    'testLateImportCannotReplaceNewActiveOwner()',
    'testImportFromDepartedWindowSavesCopyForLibraryReopen()',
    'testLateOpenCannotReplaceNewActiveOwner()',
    'testUnrelatedSaveDoesNotRetryCurrentOpen()',
    'testLongAndroidCheckpointThroughOriginalAppleWorkerAndBudget()',
    'testRetainedOpenUsesItsOwnWorkerByteBoundary()',
    'testLegacyNoEditPreservesBytesThenEditMigratesOriginalExtent()',
    'testNativeRendererChangesPageCacheAndAppliesFullAffineDotWidth()',
    'testPagedSaveCloseAndNewOwnerReadAllPages()',
    'testPDFPreviewImportValidationAndReaderPaging()',
    'testUnsupportedBrushAndCorruptUTF8DoNotCreateCopyOrChangeSource()',
    'testPageSizePresetsA4AndScreenRatioPersistAcrossReopen()',
    'testViewportZoomRange25To400AndFormatter()',
    'testReadOnlyModeBlocksEditsAndAllowsNavigation()',
    'testPageJumpRulesAndNavigation()',
    'testPageDragReorderPreservesReadingPageAndPersists()',
    'testPDFShareImportValidationAndEndToEndImport()',
    'testSwiftSchemaV2UpgradeUnknownVersionRejectAndReadingPositionTransactions()',
    'testReadingPositionPersistsAcrossFreshModelReopenAndBackgroundFlush()',
    'testReadingPositionSingleInFlightCoalescingAndDeferredLeave()',
    'testReadingPositionWriteFailureReloadsAndRetriesWithoutLosingTarget()',
    'testReadingPositionCorruptRowFailClosedAndDeletedPagePreservesBaseline()',
    'testLibraryFolderCrudDepthCyclesCorruptGraphAndAtomicRollback()',
    'testLibraryDocumentMoveFavoritePreservedAcrossSavesAndIsolatedFromGenerations()',
    'testLibraryOrgFiltersSortLegacyMigrationAndFreshModelReopen()',
    'testLibraryOrgRetainsFolderAndFavoriteDuringUnsavedLedgerWrite()',
    'testLibrarySearchMatchingWildcardsUnicodeLengthAndTrashIsolation()',
    'testLibrarySearchCombinesWithFolderFavoritesSortAndClearsCleanly()',
    'testLibrarySearchInvalidQueryAndStaleEpochGuard()',
    'testLibrarySearchRetainedLedgerUsesCanonicalTitleAndSuppressesStaleDiskRow()',
    'testLibraryFolderTreeTrashRestoreFallbackDepthLimitAndGroupedNoteGuard()',
    'testLibraryFolderTreeTrashAndRestoreThroughPreviewModelAndSearchIsolation()',
    'testLibrarySearchFolderHitsOrderingScopeAndNavigation()',
    'testLibraryViewModePreferencePersistsAndFallsBackOnInvalidRawValue()',
    'testLibraryManualTrashPurgeInspectDriftPinProtectionAndConfirm()',
    'testMixedMediaAppTargetTypesAndSharedExportsCompiledFromApp()',
    'testTextBoxTapCreateChineseImeGestureMutexCancelAndUndo()',
    'testTextBoxConfirmSaveAndFreshModelReopenExactUnicodeAndStyle()',
    'testTextBoxMissingFontSubstitutionOverflowNoticeAndPreservationAcrossMoveZoomReopen()',
    'testTextBoxOverflowLiveToggleAndWritingEditingMutexRoundTrip()',
    'testImageImportPngAndExifJpegThroughPreviewModelAndReopen()',
    'testImageImportRejectsCorruptCancelOversizedAndReadOnlyWithoutHalfObject()',
    'testImageMoveScaleRotateZOrderDeleteStepwiseUndoRedoAndReopen()',
    'testImageSelectionRejectsBackgroundReadOnlyAndCancelledDrag()',
}


# These cases need a pinned binary fixture, an optimized native framework and a large iPad window.
# Run them through verify_apple_s2_window.py, which checks those prerequisites.
S2_WINDOW_CASES = {
    'testMixedS2ThroughOriginalPreviewModel()',
    'testMixedS2ThroughOriginalProviderAndUIKitWindow()',
    'testMixedS2SQLiteThroughOriginalPreviewModel()',
    'testMixedS2HighlighterThroughOriginalPreviewModel()',
    'testMixedS2PressureThroughOriginalPreviewModel()',
    'testMixedS2NarrowPressurePageThroughOriginalPreviewModel()',
    'testMixedS2WidePressurePageThroughOriginalPreviewModel()',
    'testMixedS2EditsWidePressurePageThroughOriginalPreviewModel()',
    'testMixedS2KeepsConsecutivePressureEditsVisible()',
    'testMixedS2ZoomDiscardsPendingPressureFrame()',
    'testMixedS2KeepsThinPressureInReducedSampling()',
}


def host_test_selection():
    return ['-only-testing:NoteCorePreviewTests', *[
        '-skip-testing:NoteCorePreviewTests/BrushRenderHostTests/' + case[:-2]
        for case in sorted(S2_WINDOW_CASES)
    ]]


def expected_host_tests():
    names = []
    for path in sorted((ROOT / 'ios-app/NoteCorePreviewTests').glob('*.swift')):
        names.extend(name + '()' for name in re.findall(
            r'^\s*(?:@MainActor\s+)?func\s+(test\w+)\s*\(', path.read_text(encoding='utf-8'), re.MULTILINE))
    actual = set(names)
    registered = EXPECTED | S2_WINDOW_CASES
    if not names or len(names) != len(actual) or actual != registered:
        raise ValueError('Host test catalog differs from Swift source: missing=' + str(sorted(actual - registered)) +
                         ', obsolete=' + str(sorted(registered - actual)) + ', duplicate_names=' + str(len(names) != len(actual)))
    return set(EXPECTED)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def inputs():
    files = [*ROOT.glob('shared-core/src/iosMain/**/*.kt'), *ROOT.glob('canvas-core/src/iosMain/**/*.kt'), *ROOT.glob('ios-app/NoteCorePreview/**/*.swift'), *ROOT.glob('ios-app/NoteCorePreviewTests/*.swift'),
             *ROOT.glob('shared-core/src/commonMain/**/*.kt'), *ROOT.glob('canvas-core/src/commonMain/**/*.kt'),
             ROOT/'ios-app/NoteCorePreview.xcodeproj/project.pbxproj',
             ROOT/'ios-app/NoteCorePreview.xcodeproj/xcshareddata/xcschemes/NoteCorePreview.xcscheme',
             ROOT/'shared-core/build/bin/iosSimulatorArm64/debugFramework/NoteCanvasPrototype.framework/NoteCanvasPrototype',
             ROOT/'build.gradle.kts', ROOT/'settings.gradle.kts', ROOT/'gradle.properties',
             ROOT/'canvas-core/build.gradle.kts', ROOT/'shared-core/build.gradle.kts',
             ROOT/'fixtures/transfer/android-paged-v2.ncp', ROOT/'fixtures/transfer/android-paged-v2.json',
             ROOT/'fixtures/geometry/brush-paths.json', Path(__file__)]
    return {path.relative_to(ROOT).as_posix(): digest(path) for path in sorted(files)}


def main():
    expected_host_tests()
    parser = argparse.ArgumentParser()
    parser.add_argument('--device', required=True)
    args = parser.parse_args()

    def command(*args):
        return subprocess.run(args, check=True, capture_output=True, text=True, cwd=ROOT, timeout=120).stdout

    devices = json.loads(command('xcrun', 'simctl', 'list', 'devices', '-j'))['devices']
    device = next(d for group in devices.values() for d in group if d['udid'] == args.device)
    assert device['name'] == 'NoteCorePreview' and device['state'] == 'Booted' and device['isAvailable']
    fixture = ROOT/'fixtures/transfer/android-paged-v2.ncp'
    provenance = json.loads(fixture.with_suffix('.json').read_text(encoding='utf-8'))
    assert digest(fixture) == provenance['sha256'] and provenance['source_real_user_data'] is False
    before = inputs()
    sdk = Path(command('xcrun', '--sdk', 'iphonesimulator', '--show-sdk-path').strip())
    input_headers = [sdk/'System/Library/Frameworks/UIKit.framework/Headers'/name for name in ('UIEvent.h', 'UITouch.h')]
    input_contracts = {str(path): digest(path) for path in input_headers}
    # Xcode does not rebuild Kotlin itself. Require a successful package build binding this framework
    # to the complete current common source set; hashing stale framework + new source is insufficient.
    built = json.loads((ROOT/'reports/ios-preview-build.json').read_text(encoding='utf-8'))['source_and_build_input_sha256']
    def framework_input(path):
        return '/src/iosMain/' in path or '/src/commonMain/' in path or path.endswith('.kts') or path == 'gradle.properties' or path.endswith('.framework/NoteCanvasPrototype')
    expected_framework = {path: sha for path, sha in before.items() if framework_input(path)}
    recorded_framework = {path: sha for path, sha in built.items() if framework_input(path)}
    assert expected_framework == recorded_framework, 'Kotlin framework/source binding is stale; run package-ios-preview.sh first'
    BUILD.mkdir(parents=True, exist_ok=True)
    result = BUILD/('run-' + uuid.uuid4().hex + '.xcresult')
    log = BUILD/'test.log'
    with log.open('w') as output:
        run = subprocess.run(['xcodebuild', '-quiet', '-project', 'ios-app/NoteCorePreview.xcodeproj',
            '-scheme', 'NoteCorePreview', '-sdk', 'iphonesimulator', '-destination', 'platform=iOS Simulator,id='+args.device,
            # The scheme also contains the separate ordinary UI journey. Keep this original
            # source-bound host verifier confined to its API/file/render tests and EXPECTED set.
            *host_test_selection(),
            '-derivedDataPath', str(BUILD), 'CODE_SIGNING_ALLOWED=NO', '-resultBundlePath', str(result),
            '-collect-test-diagnostics', 'never', 'test'],
            cwd=ROOT, stdout=output, stderr=subprocess.STDOUT, timeout=600)
    if run.returncode:
        raise RuntimeError(log.read_text(encoding='utf-8')[-16000:])
    assert inputs() == before, 'Source changed during native tests'
    assert input_contracts == {str(path): digest(path) for path in input_headers}, 'SDK input contract changed during native tests'
    summary = json.loads(command('xcrun', 'xcresulttool', 'get', 'test-results', 'summary', '--path', str(result), '--format', 'json'))
    tree = json.loads(command('xcrun', 'xcresulttool', 'get', 'test-results', 'tests', '--path', str(result), '--format', 'json'))

    def cases(nodes):
        for node in nodes:
            if node.get('nodeType') == 'Test Case':
                yield node
            yield from cases(node.get('children', []))

    actual = list(cases(tree['testNodes']))
    assert {node['name'] for node in actual} == EXPECTED and all(node['result'] == 'Passed' for node in actual)
    assert summary['result'] == 'Passed' and summary['totalTestCount'] == len(EXPECTED)
    assert summary['failedTests'] == summary['skippedTests'] == summary['expectedFailures'] == 0
    assert any(d['device']['deviceId'] == args.device for d in summary['devicesAndConfigurations'])
    host = BUILD/'Build/Products/Debug-iphonesimulator/NoteCorePreview.app'
    executable = host/'NoteCorePreview'
    plugin = host/'PlugIns/NoteCorePreviewTests.xctest/NoteCorePreviewTests'
    assert digest(host/'PlugIns/NoteCorePreviewTests.xctest/brush-paths.json') == digest(ROOT/'fixtures/geometry/brush-paths.json')
    attachments = BUILD/('attachments-' + result.stem)
    command('xcrun', 'xcresulttool', 'export', 'attachments', '--path', str(result), '--output-path', str(attachments))
    traces = []
    overlap = []
    for path in attachments.rglob('*.json'):
        data = json.loads(path.read_text(encoding='utf-8'))
        if isinstance(data, dict) and data.get('trace_id') == 'c1-original-owner-overlap-v1':
            overlap.append(data)
        if isinstance(data, dict) and data.get('trace_id') == 'dev034-fixed-viewport-v1':
            traces.append(data)
    assert len(traces) == 1 and traces[0]['closed_drained']
    assert len(overlap) == 1 and overlap[0]['ledger_drained'] and overlap[0]['native_drained'] and overlap[0]['worker_stopped']
    assert overlap[0]['unified_peak_admission_verified'] is False and overlap[0]['physical_heap_measured'] is False
    report = {
        'original_owner_budget_overlap': overlap[0],
        'render_viewport_trace': traces[0], 'viewport_trace_test_count': 1,
        'status': 'passed', 'platform': 'iOS Simulator ARM64 app-host XCTest',
        'device': {k: device[k] for k in ('name', 'udid', 'state')}, 'test_count': len(actual),
        'checks': sorted(EXPECTED), 'test_summary': summary,
        'xcresult': result.relative_to(ROOT).as_posix(), 'source_and_framework_sha256': before,
        'framework_verified_build_inputs': expected_framework,
        'test_build_sha256': {p.relative_to(ROOT).as_posix(): digest(p) for p in (executable, host/'NoteCorePreview.debug.dylib', plugin)},
        'android_fixture_sha256': digest(fixture), 'android_fixture_provenance': provenance,
        'native_model_file_reopen_verified': True, 'cross_platform_fixture_import_verified': True,
        'native_offscreen_render_pixels_verified': True,
        'shared_brush_contour_offscreen_verified': True,
        'app_host_swift_executor_kotlin_native_render_verified': True,
        'brush_render_host_test_count': 19,
        'explicit_owner_retirement_test_count': 7,
        'explicit_owner_retirement_scope': 'Original Model self-retains through accepted IO and real provider/worker drain, then stops its original worker and relinquishes that retention. Refuses active/pending input and outstanding transfers; failed writes require explicit retry. No abrupt process/owner-thread loss or cross-thread owner transfer proof.',
        'synthetic_uikit_input_callback_test_count': 5,
        'swift_authority_constructor_failure_recoverable': True,
        'typed_edit_model_failure_and_file_reopen_verified': True,
        'native_scalar_input_batch_bridge_verified': True,
        'saved_identity_failure_recovery_verified': True,
        'pending_export_capture_handoff_verified': True,
        'swift_malformed_utf16_injection_tested': False,
        'input_sdk_contract_sha256': input_contracts,
        'sdk_header_runtime_equivalence_verified': False,
        'input_contract_reference': 'https://developer.apple.com/documentation/uikit/uievent/coalescedtouches(for:)',
        'verbose_failure_sysdiagnose_enabled': False,
        'coalesced_down_move_up_canonical_retention_verified': True,
        'synthetic_input_scope': 'Direct original InkUIView callbacks with synthetic UITouch/UIEvent subclasses; not OS delivery, real Pencil or physical latency evidence.',
        'provider_release_receipt_test_count': 3,
        'provider_source_release_owner_verified': True,
        'preview_model_view_lifecycle_test_count': 8,
        'preview_model_shared_executor_and_cpu_view_verified': True,
        'brush_native_unique_reader_and_ack_budget_verified': True,
        'brush_scope': 'Unfrozen Apple iosMain shim + existing Swift worker executes common segmented renderer/mask/RGBA; CGImage held through close/UNKNOWN. PreviewModel injects its existing storage executor; eight model/view lifecycle tests cover real InkUIView CPU delivery, fallback, close ACK, UNKNOWN and explicit owner retirement through provider/late-worker settlement. Ordinary package UI requires its separate report. Three provider tests retain the real source, release on a foreign thread and require owner settlement. CPU holder bitmap gate remains. Source-byte responsibility, not physical heap/GPU reclamation.',
        'brush_fixture_execution_scope': 'JVM-generated common contour output consumed by real iOS CoreGraphics; not Kotlin/Native runtime generation, AA edge equivalence or app integration',
        'desktop_ui_interaction_verified': False, 'real_touch_input_verified': False,
        'system_file_picker_verified': False, 'process_restart_verified': False,
        'device_performance_verified': False, 'production_c1_gate_complete': False,
        'scope': 'Actual iOS app-host APIs, isolated temporary files and CoreGraphics offscreen pixels. Separate test build; not distributable binary UI, real touch, system picker, force-stop or power-loss recovery evidence.'}
    (ROOT/'reports/ios-host-tests.json').write_text(json.dumps(report, ensure_ascii=False, indent=2)+'\n', encoding='utf-8')
    print(json.dumps({k: v for k, v in report.items() if k not in ('source_and_framework_sha256', 'test_summary')}, ensure_ascii=False))


if __name__ == '__main__':
    main()
