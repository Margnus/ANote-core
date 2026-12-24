#!/usr/bin/env python3
"""Dedicated emulator UI paging checks against the current SQLite library."""
import argparse
from contextlib import contextmanager
import hashlib
import json
import re
import sqlite3
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = 'dev.notecore.preview'
DATABASE = 'files/preview-notes/notecore.sqlite'
DOCUMENT_ID = re.compile(r'[A-Za-z0-9-]{1,128}')


class SqliteLibrary:
    """Read committed checkpoints from a private temporary copy, never raw UI output."""

    def __init__(self, fetch):
        self.fetch = fetch

    @contextmanager
    def snapshot(self):
        with tempfile.TemporaryDirectory(prefix='notecore-paged-sqlite-') as directory:
            base = Path(directory) / 'notecore.sqlite'
            # shm can be rebuilt from WAL. Copy a rollback journal when present so SQLite
            # can recover a consistent copy; reads normally happen after a save ACK.
            for suffix in ('', '-wal', '-journal'):
                payload = self.fetch(suffix)
                if payload:
                    base.with_name(base.name + suffix).write_bytes(payload)
            if not base.is_file():
                raise FileNotFoundError('notecore.sqlite is not available')
            database = sqlite3.connect(base)
            try:
                database.execute('PRAGMA query_only=ON')
                yield database
            finally:
                database.close()

    def ids(self):
        with self.snapshot() as db:
            rows = db.execute("SELECT id FROM document WHERE workspace_id='local' AND kind='paged'").fetchall()
        ids = {row[0] for row in rows}
        if any(not isinstance(value, str) or not DOCUMENT_ID.fullmatch(value) for value in ids):
            raise AssertionError('invalid document ID in SQLite library')
        return ids

    @staticmethod
    def body(db, document_id, previous=False):
        if previous:
            row = db.execute("""SELECT head_descriptor, origin FROM document_backup
                WHERE document_id=? AND workspace_id='local' AND origin IN ('app','alpha_v1_backup')
                ORDER BY origin='app' DESC LIMIT 1""", (document_id,)).fetchone()
            if not row:
                raise AssertionError('missing backup')
            segments = db.execute("""SELECT ordinal, payload FROM backup_segment
                WHERE document_id=? AND origin=? ORDER BY ordinal""", (document_id, row[1]))
        else:
            row = db.execute("""SELECT head_descriptor FROM document
                WHERE id=? AND workspace_id='local' AND kind='paged'""", (document_id,)).fetchone()
            segments = db.execute("""SELECT ordinal, payload FROM checkpoint_segment
                WHERE document_id=? ORDER BY ordinal""", (document_id,))
        if not row or not isinstance(row[0], bytes) or len(row[0]) != 48 or row[0][:8] != b'S2CHUN1\0':
            raise AssertionError('invalid unified descriptor')
        size = int.from_bytes(row[0][8:16], 'big')
        if not 0 < size <= 40 * 1024 * 1024:
            raise AssertionError('invalid checkpoint size')
        body = bytearray()
        for index, (ordinal, payload) in enumerate(segments):
            required = min(256 * 1024, size - len(body))
            if ordinal != index or required <= 0 or not isinstance(payload, bytes) or len(payload) != required:
                raise AssertionError('invalid checkpoint segment')
            body.extend(payload)
        if len(body) != size or hashlib.sha256(body).digest() != row[0][16:]:
            raise AssertionError('checkpoint length or digest mismatch')
        return bytes(body)

    def generations(self, document_id):
        with self.snapshot() as db:
            return self.body(db, document_id), self.body(db, document_id, previous=True)

    def checkpoint(self, document_id):
        with self.snapshot() as db:
            return self.body(db, document_id).decode('utf-8')


def one_new_id(before, after):
    added = after - before
    removed = before - after
    if removed or len(added) != 1:
        raise AssertionError(f'expected one new note and no removals; added={len(added)}, removed={len(removed)}')
    return next(iter(added))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--serial', required=True)
    parser.add_argument('--adb', default='adb')
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--alpha-library', action='store_true',
                      help='Verify the internal Android SQLite candidate and preserve existing NCP files')
    mode.add_argument('--reopen-only', action='store_true',
                        help='Check two-page background and process recovery without export or import')
    args = parser.parse_args()
    if not args.serial.startswith('emulator-'):
        raise SystemExit('Dedicated emulator required')

    def adb(*command):
        result = subprocess.run([args.adb, '-s', args.serial, *command], capture_output=True, text=True, timeout=45)
        if result.returncode:
            raise RuntimeError(result.stderr)
        return result.stdout

    def dump():
        adb('shell', 'uiautomator', 'dump', '/sdcard/NoteCorePagedSmoke.xml')
        return ET.fromstring(adb('exec-out', 'cat', '/sdcard/NoteCorePagedSmoke.xml'))

    def wait(predicate, label):
        deadline = time.monotonic() + 40
        while time.monotonic() < deadline:
            value = predicate(dump())
            if value is not None and value is not False:
                return value
        raise AssertionError(label)

    def find(tree, **attrs):
        return next((n for n in tree.iter('node') if all(n.attrib.get(k) == v for k, v in attrs.items())), None)

    def screen_diagnostics(tree, expected_title=None):
        texts = [n.get('text', '') for n in tree.iter('node')]
        synthetic = [value.split('\n', 1)[0] for value in texts
                     if value.startswith(('NoteCorePaged_', '回收站 · NoteCorePaged_'))]
        messages = {
            '正在读取笔记…', '暂时无法读取笔记，请稍后重试。', '回收站是空的。',
            '没有匹配标题的笔记。', '还没有笔记，写下第一个想法。', '重试',
            '列表超过预览元数据容量，原列表与文件仍保留',
            '列表读取失败，原列表与文件仍保留', '后台队列繁忙，请重新打开列表',
        }
        result = {
            'appVisible': any(n.get('package') == PACKAGE for n in tree.iter('node')),
            'libraryVisible': '新建笔记' in texts and 'PDF 笔记（internal）' in texts,
            'editorVisible': any(n.get('content-desc', '').startswith('手写画布，') for n in tree.iter('node')),
            'syntheticRows': len(synthetic),
            'unsavedSyntheticRows': sum('（未保存）' in value for value in synthetic),
            'listViewBounds': [n.get('bounds') for n in tree.iter('node')
                               if n.get('class') == 'android.widget.ListView'][-2:],
            'focusedEditTexts': sum(n.get('class') == 'android.widget.EditText' and
                                    n.get('focused') == 'true' for n in tree.iter('node')),
            'messages': sorted(messages.intersection(texts)),
        }
        if expected_title is not None:
            result['expectedTitleSha256'] = hashlib.sha256(expected_title.encode()).hexdigest()[:16]
        return result

    def text(value):
        return wait(lambda tree: find(tree, text=value), value)

    def bounds(node):
        return list(map(int, re.findall(r'\d+', node.attrib['bounds'])))

    def click(node):
        x1, y1, x2, y2 = bounds(node)
        adb('shell', 'input', 'tap', str((x1+x2)//2), str((y1+y2)//2))

    def count(value):
        return wait(lambda tree: find(tree, **{'content-desc': f'手写画布，{value}笔'}), f'{value} strokes')

    def page(value):
        return wait(lambda tree: find(tree, text=value, **{'content-desc': '当前页码，点击输入跳转'}), f'page {value}')

    def saved(value):
        text(f'已保存到本机 · {value} 笔')

    def draw(value):
        x1, y1, x2, y2 = bounds(count(value))
        adb('shell', 'input', 'swipe', str((x1+x2)//2-50), str((y1+y2)//2-50),
            str((x1+x2)//2+50), str((y1+y2)//2+50), '350')

    def launch():
        adb('shell', 'am', 'force-stop', PACKAGE)
        assert 'Status: ok' in adb('shell', 'am', 'start', '-W', '-n', f'{PACKAGE}/dev.notecore.app.MainActivity')

    def fetch_database(suffix):
        result = subprocess.run(
            [args.adb, '-s', args.serial, 'exec-out', 'run-as', PACKAGE, 'cat', DATABASE + suffix],
            capture_output=True, timeout=45)
        return result.stdout if result.returncode == 0 else None

    library = SqliteLibrary(fetch_database)

    def read(document_id):
        return library.checkpoint(document_id)

    def files():
        return set(adb('shell', 'run-as', PACKAGE, 'ls', 'files/preview-notes').splitlines())

    def rename(strokes):
        # Rename to a unique title so process restart selects precisely this synthetic note.
        click(text('未命名笔记'))
        field = wait(lambda tree: find(tree, **{'class': 'android.widget.EditText'}), 'rename field')
        click(field); adb('shell', 'input', 'keyevent', '123')
        adb('shell', 'input', 'keyevent', *(['67'] * len(field.attrib.get('text', ''))))
        title = 'NoteCorePaged_' + time.strftime('%Y%m%d_%H%M%S')
        adb('shell', 'input', 'text', title); click(text('完成')); saved(strokes)
        return title

    def alpha_library():
        def legacy():
            # Compare raw bytes even for an undecodable old note. Never log names or contents.
            names = sorted(n for n in files() if n.endswith(('.ncp', '.ncp.bak')))
            assert names and all(re.fullmatch(r'[A-Za-z0-9-]+\.ncp(?:\.bak)?', n) for n in names)
            return {n: adb('shell', 'run-as', PACKAGE, 'sha256sum', 'files/preview-notes/'+n).split()[0]
                    for n in names}

        def entry(title, trash=False):
            prefix = ('回收站 · ' if trash else '') + title + '\n'
            deadline = time.monotonic() + 40
            scrolls = 0
            last_tree = None
            while time.monotonic() < deadline:
                last_tree = dump()
                node = next((n for n in last_tree.iter('node')
                             if n.get('text', '').startswith(prefix)), None)
                if node is not None:
                    return node
                list_view = find(last_tree, **{'class': 'android.widget.ListView'})
                if list_view is not None and scrolls < 6:
                    x1, y1, x2, y2 = bounds(list_view)
                    if y2 - y1 >= 80:
                        x = (x1 + x2) // 2
                        adb('shell', 'input', 'swipe', str(x), str(y2 - 20),
                            str(x), str(y1 + 20), '250')
                        scrolls += 1
                        time.sleep(0.4)
                        continue
                time.sleep(0.5)
            diagnostics = screen_diagnostics(last_tree if last_tree is not None else dump(), title)
            diagnostics['trashExpected'] = trash
            diagnostics['scrollAttempts'] = scrolls
            raise AssertionError('synthetic library row; ' + json.dumps(diagnostics))

        def verify_note(title, strokes):
            click(entry(title)); text(title); count(strokes)
            click(text('返回')); text('新建笔记')

        before = legacy()
        assert all(re.fullmatch('[a-f0-9]{64}', h) for h in before.values())
        launch(); text('离线手写 · 内部 Alpha')
        labels = []
        for strokes in (2, 1):
            click(text('新建笔记')); saved(0)
            for i in range(strokes):
                draw(i); count(i+1); saved(i+1)
            title = rename(strokes)
            text(title); labels.append(title)
            click(text('返回')); entry(title)
        assert len(set(labels)) == 2
        assert 'notecore.sqlite' in files() and legacy() == before
        pid = adb('shell', 'pidof', PACKAGE).strip()
        launch()
        assert pid and adb('shell', 'pidof', PACKAGE).strip() not in ('', pid)
        first, second = labels
        verify_note(first, 2); verify_note(second, 1)
        x1, y1, x2, y2 = bounds(entry(first))
        xy = [str((x1+x2)//2), str((y1+y2)//2)]
        adb('shell', 'input', 'swipe', *xy, *xy, '900')
        click(text('移到回收站')); text('移到回收站？'); click(text('移到回收站'))
        wait(lambda tree: not any(n.get('text','').startswith(first+'\n') for n in tree.iter('node'))
             and any(n.get('text','').startswith(second+'\n') for n in tree.iter('node')), 'trash ACK')
        click(text('回收站')); click(entry(first, True)); click(text('恢复到笔记列表'))
        wait(lambda tree: find(tree, text='返回笔记') is not None and not any(
            first in n.get('text','') for n in tree.iter('node')), 'restore ACK')
        click(text('返回笔记')); verify_note(first, 2)
        click(text('PDF 笔记（internal）')); text('导入 PDF'); click(text('返回'))
        text('新建笔记'); launch(); verify_note(first, 2); verify_note(second, 1)
        assert legacy() == before
        print(json.dumps(dict(status='passed', notes=2, strokes=[2,1], restored=True,
                              pdf_library=True, unchanged_legacy_files=len(before))))

    if args.alpha_library:
        alpha_library()
        return
    launch(); text('新建笔记')
    deadline = time.monotonic() + 40
    while True:
        try:
            existing = library.ids()
            break
        except (FileNotFoundError, sqlite3.DatabaseError):
            if time.monotonic() >= deadline:
                raise AssertionError('SQLite library did not become readable after launch')
            time.sleep(0.25)
    click(text('新建笔记')); saved(0); page('1/1')
    note_id = one_new_id(existing, library.ids())
    draw(0); count(1); saved(1)
    first = read(note_id)
    click(text('加页')); page('2/2'); count(0); saved(1)
    if not args.reopen_only:
        click(text('深蓝'))
    draw(0); count(1); saved(2)
    two = read(note_id)
    pages = [row.split('\t') for row in two.splitlines() if row.startswith('G\t')]
    assert len(pages) == 2 and pages[0][1] != pages[1][1]
    click(text('上一页')); page('1/2'); count(1)
    assert read(note_id) == two  # Selection is presentation state, not a save/edit.
    click(text('下一页')); page('2/2'); count(1)
    if args.reopen_only:
        click(text('撤销')); count(0); saved(1)
        click(text('重做')); count(1); saved(2)
        before_rename = read(note_id).encode()
        title = rename(2)
        final = read(note_id)
        assert title in final and len([row for row in final.splitlines() if row.startswith('S\t')]) == 2
        expected = (final.encode(), before_rename)
        assert expected[0] != expected[1]
        assert library.generations(note_id) == expected, 'rename did not preserve previous checkpoint'
        pid = adb('shell', 'pidof', PACKAGE).strip()
        assert pid
        adb('shell', 'input', 'keyevent', 'HOME')
        wait(lambda tree: not any(n.get('package') == PACKAGE for n in tree.iter('node')), 'background')
        assert library.generations(note_id) == expected, 'background changed saved generations'
        launch()
        assert adb('shell', 'pidof', PACKAGE).strip() not in ('', pid)
        entry = wait(lambda tree: next((n for n in tree.iter('node')
                     if n.get('text', '').startswith(title+'\n')), None), 'synthetic entry')
        click(entry); page('1/2'); count(1)
        click(text('下一页')); page('2/2'); count(1)
        assert library.generations(note_id) == expected, 'restart changed saved generations'
        click(text('返回'))
        entry = wait(lambda tree: next((n for n in tree.iter('node')
                     if n.get('text', '').startswith(title+'\n')), None), 'restore target')
        x1, y1, x2, y2 = bounds(entry)
        xy = [str((x1+x2)//2), str((y1+y2)//2)]
        adb('shell', 'input', 'swipe', *xy, *xy, '900')
        click(text('恢复上一保存版本')); click(text('确认恢复'))
        deadline = time.monotonic() + 30
        while library.generations(note_id) != expected[::-1]:
            if time.monotonic() >= deadline:
                raise AssertionError('previous checkpoint was not swapped')
            time.sleep(0.5)
        launch(); text('新建笔记')
        assert library.generations(note_id) == expected[::-1], 'restore did not survive restart'
        print(json.dumps(dict(status='passed', restored=True, pages=2, strokes=2, process_changed=True,
                              sha256=hashlib.sha256(expected[0]).hexdigest(),
                              previous_sha256=hashlib.sha256(expected[1]).hexdigest())))
        return
    click(text('复制页')); page('3/3'); count(1); saved(3)
    copied = read(note_id)
    objects = [row.split('\t') for row in copied.splitlines() if row.startswith('S\t')]
    assert len({row[1] for row in objects}) == 3
    assert objects[1][6:] == objects[2][6:]
    click(text('撤销')); page('2/2'); saved(2)
    click(text('重做')); page('2/3'); saved(3)
    click(text('下一页')); page('3/3'); count(1)
    click(text('删页')); click(text('删除')); page('2/2'); saved(2)
    click(text('撤销')); page('2/3'); saved(3)
    # Move tools can be offscreen on phones; scroll the page toolbar only.
    label = page('2/3'); _, y1, _, y2 = bounds(label)
    adb('shell', 'input', 'swipe', '900', str((y1+y2)//2), '150', str((y1+y2)//2), '350')
    click(text('前移')); saved(3)
    moved = read(note_id)
    moved_pages = [row.split('\t')[1] for row in moved.splitlines() if row.startswith('G\t')]
    assert moved_pages[:2] == [pages[1][1], pages[0][1]]
    click(text('后移')); saved(3)
    adb('shell', 'input', 'swipe', '150', str((y1+y2)//2), '1000', str((y1+y2)//2), '350')
    page('2/3')
    final = read(note_id)
    assert [row.split('\t')[1] for row in final.splitlines() if row.startswith('G\t')][:2] == [pages[0][1], pages[1][1]]
    title = rename(3)
    final = read(note_id)
    launch()
    entry = wait(lambda tree: next((n for n in tree.iter('node') if n.attrib.get('text', '').startswith(title+'\n')), None), title)
    click(entry); page('1/3'); count(1)
    click(text('下一页')); page('2/3'); count(1)
    click(text('下一页')); page('3/3'); count(1)
    assert read(note_id) == final
    screenshot = ROOT/'reports/android-paged-preview.png'
    image = subprocess.run([args.adb, '-s', args.serial, 'exec-out', 'screencap', '-p'], capture_output=True, check=True).stdout
    screenshot.write_bytes(image)
    click(text('导出'))
    field = wait(lambda tree: find(tree, **{'class': 'android.widget.EditText', 'resource-id': 'android:id/title'}), 'export picker')
    export_name = field.attrib['text']
    click(wait(lambda tree: find(tree, **{'resource-id': 'android:id/button1'}), 'export save'))
    text('导出')
    assert adb('exec-out', 'cat', '/sdcard/Download/'+export_name) == final
    click(text('返回'))
    before_import = library.ids()
    click(text('导入备份')); click(text(export_name)); text('已导入为新笔记 · 3 笔')
    page('1/3'); count(1)
    imported_id = one_new_id(before_import, library.ids())
    imported = read(imported_id)

    def content(value):
        rows = [line.split('\t') for line in value.splitlines()]
        descriptors = [r for r in rows if r[0] == 'G']
        layers = {r[2]: index for index, r in enumerate(descriptors)}
        return ([r[3:6] for r in descriptors],
                [[layers[r[2]], *r[4:]] if r[0] == 'S' else r for r in rows if r[0] in ('S', 'P')])

    assert content(imported) == content(final)
    for kind, index in [('G', 1), ('G', 2), ('S', 1)]:
        source_ids = {row.split('\t')[index] for row in final.splitlines() if row.startswith(kind+'\t')}
        copied_ids = {row.split('\t')[index] for row in imported.splitlines() if row.startswith(kind+'\t')}
        assert source_ids.isdisjoint(copied_ids)
    assert read(note_id) == final
    click(text('下一页')); page('2/3'); count(1)
    click(text('下一页')); page('3/3'); count(1)
    click(text('返回'))
    report = {'status': 'passed', 'apk_sha256': hashlib.sha256((ROOT/'dist/NoteCore-0.1.0-preview.apk').read_bytes()).hexdigest(),
              'serial': args.serial, 'checks': ['page_add', 'per_page_ink', 'selection_no_content_write', 'copy_fresh_ids',
                  'page_copy_undo_redo', 'page_delete_undo', 'move_forward_backward_stable_ids', 'all_pages_force_stop_reopen',
                  'whole_document_system_export_from_last_page', 'multi_page_import_fresh_ids_and_original_preserved'],
              'document_sha256': hashlib.sha256(final.encode()).hexdigest(), 'pages': 3, 'strokes': 3,
              'screenshot': screenshot.relative_to(ROOT).as_posix(), 'screenshot_sha256': hashlib.sha256(image).hexdigest(),
              'event_source': 'Android input taps/swipes through real native UI; dedicated emulator',
              'device_performance_verified': False, 'ios_paged_ui_verified': False}
    (ROOT/'reports/android-paged-smoke.json').write_text(json.dumps(report, ensure_ascii=False, indent=2)+'\n', encoding='utf-8')
    print(json.dumps(report, ensure_ascii=False), flush=True)


if __name__ == '__main__':
    main()
