#!/usr/bin/env python3
"""Drive Android's real SAF import/create-document flows and retain evidence."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SDK = Path(os.environ.get('ANDROID_SDK_ROOT') or os.environ.get('ANDROID_HOME')
           or Path.home() / 'Library/Android/sdk')
ADB = SDK / 'platform-tools' / 'adb'
PACKAGE = 'dev.notecore.preview'
EXPECTED_SHA256 = '8c29b75c713114288652cbd9afe54a65fc82865543e8d5fd81d3bf8a737aa9ee'
SOURCE = '/sdcard/Download/notecore-pdf-picker.pdf'


class VerificationFailure(RuntimeError):
    pass


def sha256_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', default='emulator-5554')
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    output = args.output or ROOT / 'reports' / (
        'pdf-m3-android-system-export-' + datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ'))
    output.mkdir(parents=True, exist_ok=False)

    def adb(*arguments: str, binary: bool = False) -> bytes | str:
        result = subprocess.run([ADB, '-s', args.serial, *arguments], capture_output=True, timeout=90)
        if result.returncode:
            message = result.stdout.decode('utf-8', errors='replace') + result.stderr.decode('utf-8', errors='replace')
            raise VerificationFailure(f"adb {' '.join(arguments)} failed: {message.strip()}")
        return result.stdout if binary else result.stdout.decode('utf-8', errors='replace')

    def shell(*arguments: str) -> str:
        return adb('shell', *arguments)  # type: ignore[return-value]

    def source_hash() -> str:
        return shell('sha256sum', SOURCE).split()[0]

    def dump() -> tuple[list[ET.Element], bytes]:
        shell('uiautomator', 'dump', '/sdcard/notecore-pdf-ui.xml')
        payload = adb('exec-out', 'cat', '/sdcard/notecore-pdf-ui.xml', binary=True)
        assert isinstance(payload, bytes)
        try:
            root = ET.fromstring(payload)
        except ET.ParseError as error:
            raise VerificationFailure(f'Invalid UI hierarchy: {error}') from error
        return list(root.iter('node')), payload

    def matches(node: ET.Element, value: str, *, contains: bool = False) -> bool:
        fields = (node.get('text', ''), node.get('content-desc', ''), node.get('resource-id', ''))
        return any((value in field if contains else value == field) for field in fields)

    def find(nodes: list[ET.Element], value: str, *, contains: bool = False) -> ET.Element | None:
        return next((node for node in nodes if matches(node, value, contains=contains)), None)

    def wait_for(value: str, *, contains: bool = False, timeout: float = 30) -> tuple[list[ET.Element], bytes]:
        deadline = time.monotonic() + timeout
        last_error = None
        while time.monotonic() < deadline:
            try:
                nodes, payload = dump()
                if find(nodes, value, contains=contains) is not None:
                    return nodes, payload
            except (VerificationFailure, subprocess.SubprocessError) as error:
                last_error = error
            time.sleep(0.5)
        nodes, payload = dump()
        (output / 'ui-failure.xml').write_bytes(payload)
        raise VerificationFailure(f'Timed out waiting for {value!r}; last error: {last_error}')

    def tap(node: ET.Element) -> None:
        bounds = node.get('bounds', '')
        numbers = [int(value) for value in re.findall(r'\d+', bounds)]
        if len(numbers) != 4:
            raise VerificationFailure(f'Invalid node bounds: {bounds!r}')
        x1, y1, x2, y2 = numbers
        shell('input', 'tap', str((x1 + x2) // 2), str((y1 + y2) // 2))

    def swipe_node(node: ET.Element, x1: float, y1: float, x2: float, y2: float) -> None:
        bounds = node.get('bounds', '')
        numbers = [int(value) for value in re.findall(r'\d+', bounds)]
        if len(numbers) != 4:
            raise VerificationFailure(f'Invalid swipe node bounds: {bounds!r}')
        left, top, right, bottom = numbers
        shell('input', 'swipe',
              str(round(left + (right - left) * x1)),
              str(round(top + (bottom - top) * y1)),
              str(round(left + (right - left) * x2)),
              str(round(top + (bottom - top) * y2)), '350')

    def save(name: str, payload: bytes) -> None:
        (output / f'{name}.xml').write_bytes(payload)
        screenshot = adb('exec-out', 'screencap', '-p', binary=True)
        assert isinstance(screenshot, bytes)
        (output / f'{name}.png').write_bytes(screenshot)

    def tap_when(value: str, *, contains: bool = False) -> None:
        nodes, _ = wait_for(value, contains=contains)
        node = find(nodes, value, contains=contains)
        assert node is not None
        tap(node)

    def path_exists(path: str) -> bool:
        result = subprocess.run([ADB, '-s', args.serial, 'shell', 'test', '-f', path],
                                 capture_output=True, timeout=30)
        return result.returncode == 0

    def replace_text(node: ET.Element, value: str, *, hide_ime: bool = True) -> None:
        if node.get('focused') != 'true':
            tap(node)
            time.sleep(0.5)
        shell('input', 'keyevent', '123')  # MOVE_END
        old_length = len(node.get('text', ''))
        if old_length + 4 > 0:
            shell('input', 'keyevent', *(['67'] * (old_length + 4)))  # DEL
        shell('input', 'text', value)
        time.sleep(0.6)
        # The dialog/picker pans when the IME appears. Let that animation finish
        # and hide the IME before callers reacquire button bounds.
        if hide_ime and 'mInputShown=true' in shell('dumpsys', 'input_method'):
            shell('input', 'keyevent', '4')
            time.sleep(0.8)

    def range_field(nodes: list[ET.Element]) -> ET.Element:
        field = next((node for node in nodes if node.get('class') == 'android.widget.EditText'), None)
        if field is None:
            raise VerificationFailure('Export range EditText is missing')
        return field

    def wait_for_quality_selection(selected: str) -> None:
        descriptions = {
            'standard': 'pdf-export-quality-standard',
            'high': 'pdf-export-quality-high',
        }
        deadline = time.monotonic() + 10
        payload = b''
        while time.monotonic() < deadline:
            nodes, payload = dump()
            states = {}
            for quality, description in descriptions.items():
                node = find(nodes, description)
                states[quality] = None if node is None else node.get('checked') == 'true'
            if states == {quality: quality == selected for quality in descriptions}:
                return
            time.sleep(0.2)
        (output / 'quality-selector-failure.xml').write_bytes(payload)
        raise VerificationFailure(
            f'Export quality selector did not settle on {selected}: {states}')

    def submit_range_with_keyboard() -> None:
        # Android's stylus text popup can cover the alert buttons after touch
        # input. Keyboard focus activates the same dialog positive button while
        # leaving the system SAF picker itself untouched.
        if 'mInputShown=true' in shell('dumpsys', 'input_method'):
            shell('input', 'keyevent', '4')
            time.sleep(0.8)
        for _ in range(6):
            nodes, _ = dump()
            positive = find(nodes, 'android:id/button1')
            if positive is not None and positive.get('focused') == 'true':
                break
            shell('input', 'keyevent', '61')  # TAB
            time.sleep(0.25)
        else:
            raise VerificationFailure('Could not move keyboard focus to export positive button')
        shell('input', 'keyevent', '66')  # ENTER
        time.sleep(0.8)

    def open_export_range() -> ET.Element:
        tap_when('pdf-export')
        nodes, _ = wait_for('导出页范围', contains=True)
        return range_field(nodes)

    def wait_for_save_picker() -> ET.Element:
        nodes, payload = wait_for('notecore-pdf-picker-export', contains=True, timeout=30)
        save('export-save-picker', payload)
        field = next((node for node in nodes
                      if node.get('class') == 'android.widget.EditText' and
                      node.get('resource-id') == 'android:id/title'), None)
        if field is None:
            raise VerificationFailure('SAF export filename field is missing')
        return field

    def save_export_as(filename: str) -> None:
        field = wait_for_save_picker()
        replace_text(field, filename)
        tap_when('android:id/button1')

    def launch_library() -> None:
        # A cancelled picker can survive force-stopping its host task. Back out
        # of any picker/viewer left by an earlier attempt before launching anew.
        for _ in range(3):
            shell('input', 'keyevent', 'KEYCODE_BACK')
            time.sleep(0.4)
        shell('am', 'force-stop', PACKAGE)
        shell('am', 'start', '-n', f'{PACKAGE}/dev.notecore.app.MainActivity')
        tap_when('PDF 笔记（internal）')
        wait_for('导入 PDF')

    def wait_for_import_fixture() -> tuple[list[ET.Element], bytes, ET.Element]:
        # Repeated real-SAF runs leave many exported PDFs in Downloads. Scroll
        # the directory instead of assuming the small source is first/visible.
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            nodes, payload = dump()
            fixture = find(nodes, 'notecore-pdf-picker.pdf')
            if fixture is not None and fixture.get('resource-id') == 'android:id/title':
                return nodes, payload, fixture
            directory = find(nodes, 'com.google.android.documentsui:id/dir_list')
            if directory is not None:
                swipe_node(directory, 0.5, 0.86, 0.5, 0.22)
            time.sleep(0.5)
        nodes, payload = dump()
        (output / 'ui-failure.xml').write_bytes(payload)
        raise VerificationFailure('Timed out scrolling to notecore-pdf-picker.pdf')

    def expect_page(page: int, name: str) -> None:
        label = f'{page}/4'
        nodes, payload = wait_for(label)
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            if any(node.get('text') == f'第 {page} 页已渲染' for node in nodes):
                break
            time.sleep(0.4)
            nodes, payload = dump()
        else:
            save(name, payload)
            raise VerificationFailure(f'Page {page} did not finish rendering')
        previous = find(nodes, 'pdf-previous')
        next_button = find(nodes, 'pdf-next')
        if previous is None or next_button is None:
            raise VerificationFailure('Reader pager controls are missing')
        expected_previous = page > 1
        expected_next = page < 4
        if (previous.get('enabled') == 'true') != expected_previous:
            raise VerificationFailure(f'Unexpected previous enabled state on page {page}')
        if (next_button.get('enabled') == 'true') != expected_next:
            raise VerificationFailure(f'Unexpected next enabled state on page {page}')
        save(name, payload)

    started = datetime.now(timezone.utc)
    observations: dict[str, object] = {
        'schema': 'pdf-m3-android-system-export-1',
        'status': 'running',
        'serial': args.serial,
        'source': SOURCE,
        'source_sha256_before': None,
        'system_picker': 'com.android.documentsui / ACTION_OPEN_DOCUMENT',
        'pages': [],
    }
    try:
        apk = ROOT / 'android-app/build/outputs/apk/debug/android-app-debug.apk'
        local_apk_hash = sha256_file(apk)
        installed_paths = [line.removeprefix('package:') for line in shell('pm', 'path', PACKAGE).splitlines()
                           if line.startswith('package:')]
        if len(installed_paths) != 1:
            raise VerificationFailure(f'Expected one installed app path, got {installed_paths}')
        installed_apk_hash = shell('sha256sum', installed_paths[0]).split()[0]
        if local_apk_hash != installed_apk_hash:
            raise VerificationFailure('Installed app APK differs from the current debug APK; install it first')
        observations['app_apk_sha256'] = installed_apk_hash

        before = source_hash()
        if before != EXPECTED_SHA256:
            raise VerificationFailure(f'Unexpected Downloads fixture hash: {before}')
        observations['source_sha256_before'] = before

        launch_library()
        tap_when('导入 PDF')
        nodes, payload, fixture = wait_for_import_fixture()
        save('system-picker', payload)
        tap(fixture)
        expect_page(1, 'reader-page-1')
        observations['pages'].append({'page': 1, 'rendered': True, 'previous_enabled': False, 'next_enabled': True})

        tap_when('pdf-next')
        expect_page(2, 'reader-page-2')
        observations['pages'].append({'page': 2, 'rendered': True, 'previous_enabled': True, 'next_enabled': True})

        nodes, payload = wait_for('pdf-annotation-canvas')
        canvas = find(nodes, 'pdf-annotation-canvas')
        assert canvas is not None
        swipe_node(canvas, 0.30, 0.42, 0.66, 0.58)
        wait_for('第 2 页 1 笔 · 有未保存修改')
        tap_when('pdf-save-annotations')
        nodes, payload = wait_for('批注已保存 · 共 1 笔')
        save('annotations-saved-page-2', payload)
        observations['annotation_saved'] = True

        tap_when('pdf-next')
        expect_page(3, 'reader-page-3-empty-annotations')
        wait_for('第 3 页 0 笔')
        tap_when('pdf-previous')
        expect_page(2, 'reader-page-2-annotation')
        wait_for('第 2 页 1 笔')
        observations['annotation_page_isolation'] = True

        nodes, payload = wait_for('pdf-annotation-canvas')
        canvas = find(nodes, 'pdf-annotation-canvas')
        assert canvas is not None
        swipe_node(canvas, 0.32, 0.64, 0.62, 0.72)
        wait_for('第 2 页 2 笔 · 有未保存修改')
        tap_when('pdf-back')
        nodes, payload = wait_for('有未保存批注')
        save('unsaved-annotation-dialog', payload)
        tap_when('放弃并返回')
        wait_for('导入 PDF')
        observations['unsaved_discard_protection'] = True
        shell('am', 'force-stop', PACKAGE)
        launch_library()
        nodes, payload = wait_for('打开 PDF：notecore-pdf-picker', contains=True)
        record = find(nodes, '打开 PDF：notecore-pdf-picker', contains=True)
        assert record is not None
        tap(record)
        expect_page(1, 'process-reopened-page-1')
        tap_when('pdf-next')
        expect_page(2, 'process-reopened-page-2-annotation')
        wait_for('第 2 页 1 笔')
        observations['library_and_process_reopen'] = True
        observations['annotation_process_reopen'] = True

        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
        cancelled_name = f'notecore-pdf-m3-{stamp}-cancelled.pdf'
        exported_name = f'notecore-pdf-m3-{stamp}.pdf'
        field = open_export_range()
        replace_text(field, '3-2')
        submit_range_with_keyboard()
        time.sleep(1.0)
        # The validation is shown both as EditText.error and in the reader
        # status. UIAutomator dumps only the focused dialog window, so dismiss
        # the dialog before asserting the reader's visible error text.
        save('export-reversed-range-error', dump()[1])
        tap_when('android:id/button2')
        nodes, payload = wait_for('范围起点不能大于终点')
        save('export-reversed-range-status', payload)
        observations['reversed_range_visible_error'] = True

        field = open_export_range()
        replace_text(field, '4,2-3,2')
        submit_range_with_keyboard()
        cancel_field = wait_for_save_picker()
        replace_text(cancel_field, cancelled_name)
        cancelled = False
        for _ in range(2):
            shell('input', 'keyevent', '4')
            try:
                wait_for('已取消导出', contains=True, timeout=6)
                cancelled = True
                break
            except VerificationFailure:
                continue
        if not cancelled:
            raise VerificationFailure('System save-picker cancellation did not return a visible result')
        cancelled_path = f'/sdcard/Download/{cancelled_name}'
        if path_exists(cancelled_path):
            raise VerificationFailure('Cancelled export left the selected PDF behind')
        observations['export_cancel_without_file'] = True

        field = open_export_range()
        replace_text(field, '4,2-3,2')
        wait_for_quality_selection('standard')
        tap_when('pdf-export-quality-high')
        wait_for_quality_selection('high')
        tap_when('pdf-export-quality-standard')
        wait_for_quality_selection('standard')
        tap_when('pdf-export-quality-high')
        wait_for_quality_selection('high')
        save('export-quality-high-selected', dump()[1])
        observations['quality_selector_high_to_standard_to_high'] = True
        submit_range_with_keyboard()
        save_export_as(exported_name)
        nodes, payload = wait_for('已导出 3 页高清合成 PDF', contains=True, timeout=120)
        save('export-complete', payload)
        exported_path = f'/sdcard/Download/{exported_name}'
        if not path_exists(exported_path):
            raise VerificationFailure('Reported successful export but the Downloads file is missing')
        exported_hash = shell('sha256sum', exported_path).split()[0]
        adb('pull', exported_path, str(output / 'exported-composite.pdf'))
        exported_file = output / 'exported-composite.pdf'
        if sha256_file(exported_file) != exported_hash:
            raise VerificationFailure('Pulled export differs from the device file')
        if not exported_file.read_bytes().startswith(b'%PDF'):
            raise VerificationFailure('Exported artifact does not have a PDF header')
        observations.update({
            'export_range_input': '4,2-3,2',
            'export_quality': 'high 2.0x',
            'exported_source_pages': [2, 3, 4],
            'export_page_count_expected': 3,
            'exported_name': exported_name,
            'exported_sha256': exported_hash,
            'exported_bytes': exported_file.stat().st_size,
            'reversed_range_visible_error': True,
            'export_success_visible': True,
        })

        names = shell('run-as', PACKAGE, 'ls', 'files/pdf-library').splitlines()
        records = []
        for name in names:
            if not re.fullmatch(r'[0-9a-f-]{36}\.json', name):
                continue
            try:
                records.append(json.loads(shell('run-as', PACKAGE, 'cat', f'files/pdf-library/{name}')))
            except (json.JSONDecodeError, VerificationFailure):
                continue
        matching = [record for record in records if record.get('title') == 'notecore-pdf-picker']
        if not matching:
            raise VerificationFailure('No imported metadata record found')
        newest = max(matching, key=lambda record: record['importedAt'])
        private_hash = shell('run-as', PACKAGE, 'sha256sum', f"files/pdf-library/{newest['id']}.pdf").split()[0]
        if private_hash != EXPECTED_SHA256 or newest['sha256'] != EXPECTED_SHA256:
            raise VerificationFailure('Private PDF copy or metadata hash differs from the source fixture')
        if newest['pageCount'] != 4 or newest['byteCount'] != 4296:
            raise VerificationFailure(f"Unexpected imported metadata: {newest}")
        annotation = json.loads(shell(
            'run-as', PACKAGE, 'cat', f"files/pdf-library/{newest['id']}.annotations.json"))
        if (annotation.get('schema') != 1 or annotation.get('id') != newest['id'] or
                annotation.get('source_sha256') != EXPECTED_SHA256 or
                annotation.get('page_count') != 4):
            raise VerificationFailure(f"Unexpected annotation binding: {annotation}")
        annotation_pages = annotation.get('pages', [])
        if len(annotation_pages) != 1 or annotation_pages[0].get('page_index') != 1:
            raise VerificationFailure(f"Expected one stroke on page index 1: {annotation_pages}")
        strokes = annotation_pages[0].get('strokes', [])
        if len(strokes) != 1 or len(strokes[0].get('points', [])) < 2:
            raise VerificationFailure(f"Expected one real swipe stroke with points: {strokes}")
        observations['annotation_file'] = {
            'schema': annotation['schema'],
            'page_indexes': [page['page_index'] for page in annotation_pages],
            'stroke_count': len(strokes),
            'point_count': len(strokes[0]['points']),
            'evidence': 'annotations.json',
        }
        (output / 'annotations.json').write_text(
            json.dumps(annotation, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        after = source_hash()
        if after != before:
            raise VerificationFailure('System picker import modified the Downloads fixture')
        observations.update({
            'source_sha256_after': after,
            'private_copy_sha256': private_hash,
            'record_id': newest['id'],
            'record_page_count': newest['pageCount'],
            'record_byte_count': newest['byteCount'],
            'original_unchanged': True,
            'status': 'passed',
            'scope': ('Real Android ACTION_OPEN_DOCUMENT import and ACTION_CREATE_DOCUMENT export, '
                      'actual PdfRenderer, real swipe ink, explicit save, process reopen, reversed-range '
                      'validation, save cancellation and three-page raster composite export; not physical '
                      'device, stylus, searchable text or formal PDF annotation write-back.'),
        })
    except Exception as error:
        observations['status'] = 'failed'
        observations['error'] = str(error)
        observations['finished_at'] = datetime.now(timezone.utc).isoformat()
        (output / 'verification.json').write_text(
            json.dumps(observations, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        raise
    observations['started_at'] = started.isoformat()
    observations['finished_at'] = datetime.now(timezone.utc).isoformat()
    observations['duration_seconds'] = round((datetime.now(timezone.utc) - started).total_seconds(), 3)
    (output / 'verification.json').write_text(
        json.dumps(observations, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(observations, ensure_ascii=False, indent=2))
    print(f'[*] Evidence: {output}')
    return 0


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except VerificationFailure as failure:
        raise SystemExit(f'PDF system-picker verification failed: {failure}') from failure
