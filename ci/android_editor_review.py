"""Exercise the phone-width Android editor on a dedicated API 26 emulator."""
import argparse
from pathlib import Path
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'tools'))
from android_paged_smoke import DATABASE, PACKAGE, SqliteLibrary, one_new_id


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--serial', required=True)
    args = parser.parse_args()
    if not re.fullmatch(r'emulator-\d+', args.serial):
        parser.error('dedicated emulator required')

    def adb(*parts):
        return subprocess.check_output(['adb', '-s', args.serial, *map(str, parts)], timeout=40)

    def tree():
        path = '/sdcard/NoteCoreEditorReview.xml'
        adb('shell', 'uiautomator', 'dump', path)
        return list(ET.fromstring(adb('exec-out', 'cat', path)).iter('node'))

    def find(label, attr='text', nodes=None):
        for _ in range(6):
            for node in nodes if nodes is not None else tree():
                if node.get(attr, '').startswith(label):
                    return list(map(int, re.findall(r'\d+', node.get('bounds'))))
            if nodes is not None:
                break
        raise AssertionError('unavailable control: ' + label)

    def center(bounds):
        a, b, c, d = bounds
        return (a+c)//2, (b+d)//2

    def touch(*parts):
        adb('shell', 'input', *parts)

    def tap(label, attr='text'):
        touch('tap', *center(find(label, attr)))

    def scroll(label, target):
        y = center(find(label))[1]
        for _ in range(3):
            touch('swipe', 970, y, 65, y, 320)
            if any(n.get('text') == target for n in tree()):
                return
        raise AssertionError('toolbar did not expose ' + target)

    def fetch(suffix):
        path = DATABASE + suffix
        return adb('exec-out', 'run-as', PACKAGE, 'cat', path) if path.split('/')[-1] in adb(
            'shell', 'run-as', PACKAGE, 'ls', 'files/preview-notes').decode().splitlines() else None

    db = SqliteLibrary(fetch)
    adb('shell', 'am', 'force-stop', PACKAGE)
    adb('shell', 'am', 'start', '-W', '-n', PACKAGE + '/dev.notecore.app.MainActivity')
    find('新建笔记')
    before = db.ids()
    tap('新建笔记')
    find('已保存到本机')
    note = one_new_id(before, db.ids())
    tap('加页')
    find('2/2')
    find('已保存到本机')
    initial = db.checkpoint(note)
    tap('2/2')
    field = find('android.widget.EditText', 'class')
    touch('tap', *center(field))
    touch('keyevent', '123', '67', '8')
    touch('tap', *center(find('跳转', nodes=[
        n for n in tree() if n.get('class') == 'android.widget.Button'])))
    find('1/2')
    assert db.checkpoint(note) == initial
    print('jump: page 2 to 1 unchanged', flush=True)
    scroll('撤销', '阅读模式')
    tap('阅读模式')
    find('退出阅读')
    tap('放大')
    x, y = center(find('手写画布', 'content-desc'))
    touch('swipe', x, y, x+100, y+70, 400)
    tap('加页')
    find('1/2')
    find('手写画布，0笔', 'content-desc')
    assert db.checkpoint(note) == initial
    tap('退出阅读')
    print('reading: pan and insert attempt unchanged', flush=True)

    def pages():
        return [line.split('\t') for line in db.checkpoint(note).splitlines() if line.startswith('G\t')]

    ids = [row[1] for row in pages()]
    tap('缩略图')
    nodes = tree()
    start = center(find('第 2 页', 'content-desc', nodes))
    end = center(find('第 1 页', 'content-desc', nodes))
    touch('draganddrop', *start, *end, 950)
    find('已保存到本机')
    assert [row[1] for row in pages()] == ids[::-1], 'thumbnail order did not persist'
    find('2/2')  # The previously visible page kept its identity.
    print('drag: page IDs reversed', flush=True)
    tap('缩略图')
    scroll('上一页', '尺寸')
    canvas = find('手写画布', 'content-desc')
    tap('尺寸')
    tap('当前屏幕比例')
    find('已保存到本机')
    width, height = map(float, next(row for row in pages() if row[1] == ids[0])[3:5])
    assert abs(width / height - (canvas[2]-canvas[0]) / (canvas[3]-canvas[1])) < 1e-6
    print('screen ratio: persisted', width, height)


if __name__ == '__main__':
    main()
