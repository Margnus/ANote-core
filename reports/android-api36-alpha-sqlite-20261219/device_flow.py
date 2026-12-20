#!/usr/bin/env python3
"""Adb-driven Android API 36 internal-alpha SQLite library smoke flow.

The script preserves pre-existing app data and never deletes or rewrites legacy NCP files.
It writes raw UI hierarchy evidence and a machine-readable observation result beside itself.
"""
from __future__ import annotations

import datetime as dt
import hashlib
import json
import os
import re
import sqlite3
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

ADB = os.environ.get("ADB", "/Users/lixiaofan/Library/Android/sdk/platform-tools/adb")
SERIAL = os.environ.get("ANDROID_SERIAL", "emulator-5554")
PACKAGE = "dev.notecore.preview"
ACTIVITY = "dev.notecore.app.MainActivity"
LEGACY_ID = "58911053-0056-4ead-8d38-618b8be3b88e"
LEGACY_HASH = "5c7c6cbb2a43830e7693ed948e32d8757166a03af086985a5d179ae644c04d6e"
OUT = Path(__file__).resolve().parent
UI = OUT / "ui"
UI.mkdir(exist_ok=True)
TEMP = Path("/private/var/folders/x5/x0t1s_jn287dtzzv1l28jrtc0000gn/T/opencode")
STAMP = dt.datetime.now().strftime("%H%M%S")
TITLE = f"AlphaDevice{STAMP}"
RENAMED = f"{TITLE}R"

observations: list[dict] = []
checks: list[str] = []
sequence = 0


def run(*args: str, binary: bool = False, check: bool = True) -> subprocess.CompletedProcess:
    result = subprocess.run([ADB, "-s", SERIAL, *args], capture_output=True, timeout=60)
    if check and result.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {result.stdout!r} {result.stderr!r}")
    if not binary:
        result.text = True  # type: ignore[attr-defined]
    return result


def shell(command: str, check: bool = True) -> str:
    result = run("shell", command, check=check)
    return result.stdout.decode("utf-8", "replace") if isinstance(result.stdout, bytes) else result.stdout


def nodes(root: ET.Element) -> list[ET.Element]:
    return list(root.iter("node"))


def text_of(node: ET.Element) -> str:
    return node.get("text", "") or ""


def desc_of(node: ET.Element) -> str:
    return node.get("content-desc", "") or ""


def bounds(node: ET.Element) -> tuple[int, int, int, int]:
    match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    if not match:
        raise ValueError(f"invalid bounds {node.get('bounds')}")
    return tuple(map(int, match.groups()))  # type: ignore[return-value]


def center(node: ET.Element) -> tuple[int, int]:
    x1, y1, x2, y2 = bounds(node)
    return (x1 + x2) // 2, (y1 + y2) // 2


def tap(node: ET.Element) -> None:
    x, y = center(node)
    shell(f"input tap {x} {y}")
    time.sleep(0.35)


def find(root: ET.Element, text: str | None = None, contains: bool = False,
         desc: str | None = None, cls: str | None = None) -> ET.Element | None:
    for node in nodes(root):
        value = text_of(node)
        description = desc_of(node)
        class_name = node.get("class", "")
        if text is not None:
            if contains and text not in value:
                continue
            if not contains and value != text:
                continue
        if desc is not None and desc not in description:
            continue
        if cls is not None and not class_name.endswith(cls):
            continue
        return node
    return None


def require(root: ET.Element, **kwargs) -> ET.Element:
    node = find(root, **kwargs)
    if node is None:
        visible = [(text_of(n), desc_of(n)) for n in nodes(root) if text_of(n) or desc_of(n)]
        raise AssertionError(f"missing UI node {kwargs}; visible={visible!r}")
    return node


def dump(label: str) -> ET.Element:
    global sequence
    last_error = None
    for attempt in range(6):
        result = run("shell", "uiautomator", "dump", "/sdcard/notecore-flow.xml", check=False)
        output = result.stdout.decode("utf-8", "replace") if isinstance(result.stdout, bytes) else result.stdout
        if result.returncode == 0 and "dumped to" in output:
            raw = run("shell", "cat", "/sdcard/notecore-flow.xml", binary=True).stdout
            try:
                root = ET.fromstring(raw)
                sequence += 1
                (UI / f"{sequence:02d}-{label}.xml").write_bytes(raw)
                return root
            except ET.ParseError as error:
                last_error = error
        else:
            last_error = RuntimeError(output + result.stderr.decode("utf-8", "replace"))
        time.sleep(0.5)
    raise AssertionError(f"UI dump failed for {label}: {last_error}")


def wait_for(label: str, predicate, timeout: float = 20.0) -> ET.Element:
    deadline = time.monotonic() + timeout
    last_root = None
    while time.monotonic() < deadline:
        last_root = dump(label)
        if predicate(last_root):
            return last_root
        time.sleep(0.45)
    if last_root is not None:
        visible = [(text_of(n), desc_of(n)) for n in nodes(last_root) if text_of(n) or desc_of(n)]
        raise AssertionError(f"wait timed out: {label}; visible={visible!r}")
    raise AssertionError(f"wait timed out before dump: {label}")


def tap_text(root: ET.Element, value: str, contains: bool = False) -> None:
    tap(require(root, text=value, contains=contains))


def list_rows(root: ET.Element) -> list[ET.Element]:
    return [n for n in nodes(root) if n.get("class", "").endswith("Button") and "\n" in text_of(n)]


def row_named(root: ET.Element, title: str) -> ET.Element | None:
    return next((n for n in list_rows(root) if text_of(n).split("\n", 1)[0].removeprefix("回收站 · ") == title), None)


def wait_row(label: str, title: str, present: bool = True) -> ET.Element:
    return wait_for(label, lambda r: (row_named(r, title) is not None) == present)


def check_no_busy_error(root: ET.Element, step: str) -> None:
    if find(root, text="后台队列繁忙，请重新打开列表", contains=True) is not None:
        raise AssertionError(f"{step}: list refresh required manual retry")
    checks.append(step)


def set_edit_text(label: str, value: str) -> None:
    root = dump(f"{label}-before-input")
    field = require(root, cls="EditText")
    tap(field)
    time.sleep(0.4)
    root = dump(f"{label}-ime")
    allow_dialog = find(root, text="Allow Gboard to access your contacts?", contains=True)
    if allow_dialog is not None:
        tap(require(root, text="Don’t allow"))
        time.sleep(0.4)
        root = dump(f"{label}-ime-dismissed")
        field = require(root, cls="EditText")
        tap(field)
    # Move to the end and clear any selected/pre-existing text without relying on Ctrl+A.
    shell("input keyevent 123")
    shell("input keyevent " + " ".join(["67"] * 100))
    shell("input text " + value)
    time.sleep(0.4)
    shell("input keyevent 4")  # Close the IME; the dialog remains when its buttons are visible.
    time.sleep(0.4)
    root = dump(f"{label}-entered")
    field = require(root, cls="EditText")
    if text_of(field) != value:
        raise AssertionError(f"{label}: expected field {value!r}, got {text_of(field)!r}")
    root = dump(f"{label}-ready")
    tap_text(root, "完成")
    time.sleep(0.5)


def confirm_dialog(action: str, confirm: str = "完成") -> None:
    root = dump(f"dialog-{action}")
    tap_text(root, confirm)
    time.sleep(0.5)


def open_row(title: str, expected_strokes: int | None = None) -> None:
    root = wait_row(f"open-{title}", title)
    tap(require(row_named(root, title)))
    root = wait_for(f"editor-{title}", lambda r: find(r, desc="手写画布", contains=True) is not None)
    if expected_strokes is not None:
        verify_stroke_count(root, expected_strokes)


def verify_stroke_count(root: ET.Element, expected: int) -> None:
    canvas = require(root, desc="手写画布", contains=True)
    match = re.search(r"(\d+)笔", desc_of(canvas))
    actual = int(match.group(1)) if match else None
    if actual != expected:
        raise AssertionError(f"expected {expected} strokes, got {actual}: {desc_of(canvas)!r}")
    observations.append({"stroke_count": actual})


def wait_saved_strokes(expected: int) -> None:
    def saved(r: ET.Element) -> bool:
        status = find(r, text="已保存到本机", contains=True)
        return status is not None and f"{expected} 笔" in text_of(status)
    root = wait_for(f"saved-{expected}", saved, timeout=30)
    observations.append({"saved_strokes": expected, "status": text_of(find(root, text="已保存到本机", contains=True))})


def current_strokes() -> int:
    root = dump("stroke-count")
    canvas = find(root, desc="手写画布", contains=True)
    if canvas is None:
        return -1
    match = re.search(r"(\d+)笔", desc_of(canvas))
    return int(match.group(1)) if match else -1


def draw_stroke(root: ET.Element, index: int) -> None:
    canvas = require(root, desc="手写画布", contains=True)
    x1, y1, x2, y2 = bounds(canvas)
    width = x2 - x1
    height = y2 - y1
    before = current_strokes()
    trajectories = [
        (0.26 + index * 0.05, 0.71 + index * 0.03, 0.34 + index * 0.18, 160),
        (0.29, 0.75, 0.34 + index * 0.18, 160),
        (0.22, 0.80, 0.45, 120),
    ]
    for attempt, (start_fraction, end_fraction, y_fraction, rise) in enumerate(trajectories):
        start_x = x1 + int(width * start_fraction)
        end_x = x1 + int(width * end_fraction)
        y = y1 + int(height * y_fraction)
        shell(f"input swipe {start_x} {y} {end_x} {y + rise} 450")
        time.sleep(1.5)
        after = current_strokes()
        if after > before:
            observations.append({"stroke_injection": {"index": index, "attempt": attempt + 1,
                                                      "before": before, "after": after}})
            return
    raise AssertionError(f"stroke injection did not increase count from {before}")


def back_to_library() -> ET.Element:
    root = dump("before-back")
    tap_text(root, "返回")
    return wait_for("library-after-back", lambda r: find(r, text="新建笔记") is not None)


def long_press_row(title: str) -> None:
    root = wait_row(f"actions-row-{title}", title)
    row = require(row_named(root, title))
    x, y = center(row)
    shell(f"input swipe {x} {y} {x} {y} 850")
    time.sleep(0.6)


def legacy_row_with_scroll() -> tuple[ET.Element, list[ET.Element]]:
    for attempt in range(6):
        root = dump(f"legacy-visible-{attempt}")
        rows = [n for n in list_rows(root) if text_of(n).startswith("未命名笔记\n")]
        if len(rows) == 1:
            return root, rows
        if len(rows) > 1:
            raise AssertionError(f"duplicate original legacy rows: {len(rows)}")
        list_view = find(root, cls="ListView")
        if list_view is None:
            raise AssertionError("legacy lookup: list view missing")
        x1, y1, x2, y2 = bounds(list_view)
        x = (x1 + x2) // 2
        shell(f"input swipe {x} {y2 - 120} {x} {y1 + 160} 400")
        time.sleep(0.5)
    raise AssertionError("original legacy row not found after bounded scrolling")


def copy_database(name: str) -> Path:
    target = TEMP / name
    with target.open("wb") as output:
        result = subprocess.run([ADB, "-s", SERIAL, "exec-out", "run-as", PACKAGE, "cat",
                                 "files/preview-notes/alpha-library.sqlite"], stdout=output, stderr=subprocess.PIPE, timeout=60)
    if result.returncode != 0:
        raise RuntimeError(f"database copy failed: {result.stderr!r}")
    if target.read_bytes()[:16] != b"SQLite format 3\x00":
        raise AssertionError("copied database lacks SQLite header")
    return target


def query_database(path: Path, title: str) -> dict:
    connection = sqlite3.connect(path)
    try:
        version = connection.execute("PRAGMA user_version").fetchone()[0]
        rows = connection.execute(
            "SELECT id,title,revision,deleted_at,origin,length(checkpoint) FROM note_document WHERE title=?",
            (title,)).fetchall()
        backups = connection.execute(
            "SELECT b.title,length(b.checkpoint) FROM note_backup b JOIN note_document d ON d.id=b.id WHERE d.title=?",
            (title,)).fetchall()
        legacy_raw = connection.execute(
            "SELECT id,title,deleted_at,origin,length(checkpoint),checkpoint FROM note_document WHERE id=?",
            (LEGACY_ID,)).fetchall()
    finally:
        connection.close()
    legacy = [row[:5] + (hashlib.sha256(row[5]).hexdigest(),) for row in legacy_raw]
    if version != 1:
        raise AssertionError(f"expected schema v1, got {version}")
    if len(rows) != 1 or rows[0][4] != "app" or rows[0][3] is not None:
        raise AssertionError(f"unexpected app rows for {title}: {rows!r}")
    if len(backups) != 1:
        raise AssertionError(f"expected one previous generation, got {backups!r}")
    if legacy and legacy[0][5] != LEGACY_HASH:
        raise AssertionError("migrated legacy checkpoint bytes differ from source NCP")
    return {"user_version": version, "app_row": rows[0], "backup_rows": backups, "legacy_row": legacy}


def legacy_hash() -> str:
    raw = subprocess.run([ADB, "-s", SERIAL, "exec-out", "run-as", PACKAGE, "cat",
                          f"files/preview-notes/{LEGACY_ID}.ncp"], capture_output=True, timeout=60, check=True).stdout
    return hashlib.sha256(raw).hexdigest()


def force_restart() -> ET.Element:
    shell(f"am force-stop {PACKAGE}")
    time.sleep(0.8)
    result = shell(f"am start -W -n {PACKAGE}/{ACTIVITY}")
    if "Status: ok" not in result:
        raise AssertionError(f"activity start failed: {result}")
    return wait_for("restart-library", lambda r: find(r, text="新建笔记") is not None, timeout=30)


def main() -> None:
    subprocess.run([ADB, "-s", SERIAL, "wait-for-device"], timeout=120, check=True)
    deadline = time.monotonic() + 120
    while shell("getprop sys.boot_completed").strip() != "1":
        if time.monotonic() > deadline:
            raise TimeoutError("Android boot_completed did not become 1")
        time.sleep(1)
    shell("logcat -c")
    installed_path = shell(f"pm path {PACKAGE}").strip().removeprefix("package:")
    if not installed_path:
        raise AssertionError("package is not installed")
    installed_apk = subprocess.run([ADB, "-s", SERIAL, "exec-out", "cat", installed_path],
                                   capture_output=True, timeout=60, check=True).stdout
    installed_hash = hashlib.sha256(installed_apk).hexdigest()
    local_apk = OUT.parents[1] / "android-app/build/outputs/apk/debug/android-app-debug.apk"
    local_hash = hashlib.sha256(local_apk.read_bytes()).hexdigest()
    if installed_hash != local_hash:
        raise AssertionError(f"installed APK {installed_hash} != local {local_hash}")
    device = {"fingerprint": shell("getprop ro.build.fingerprint").strip(),
              "android_sdk": shell("getprop ro.build.version.sdk").strip(),
              "abi": shell("getprop ro.product.cpu.abi").strip(),
              "installed_apk_sha256": installed_hash}
    observations.append({"device": device})
    shell(f"am force-stop {PACKAGE}")
    shell(f"am start -W -n {PACKAGE}/{ACTIVITY}")
    root = wait_for("initial-library", lambda r: find(r, text="新建笔记") is not None, timeout=30)
    if find(root, text="重新读取笔记") is not None:
        tap_text(root, "重新读取笔记")
        root = wait_for("initial-library-retry", lambda r: find(r, text="新建笔记") is not None)
    if legacy_hash() != LEGACY_HASH:
        raise AssertionError("legacy fixture hash differs from the pre-flow baseline")
    observations.append({"legacy_sha256_before": LEGACY_HASH, "title": TITLE, "renamed": RENAMED})

    tap_text(root, "新建笔记")
    root = wait_for("new-editor", lambda r: find(r, desc="手写画布", contains=True) is not None)
    wait_saved_strokes(0)

    tap(require(root, text="未命名笔记"))
    set_edit_text("title", TITLE)
    root = dump("after-title-confirm")
    wait_for("title-saved", lambda r: find(r, text=TITLE) is not None and find(r, text="已保存到本机", contains=True) is not None)
    wait_saved_strokes(0)

    root = dump("before-stroke-1")
    draw_stroke(root, 0)
    wait_saved_strokes(1)
    root = dump("before-stroke-2")
    draw_stroke(root, 1)
    wait_saved_strokes(2)
    root = dump("two-strokes-saved")
    verify_stroke_count(root, 2)
    tap_text(root, "保存")
    time.sleep(1)
    back_to_library()
    root = wait_row("library-after-two-saves", TITLE)
    check_no_busy_error(root, "create-save-back")

    open_row(TITLE, expected_strokes=2)
    back_to_library()
    check_no_busy_error(dump("after-reopen-back"), "reopen-before-restore")

    long_press_row(TITLE)
    root = dump("actions-previous")
    if find(root, text="恢复上一保存版本") is None:
        raise AssertionError("previous-version action missing after two distinct saves")
    tap_text(root, "恢复上一保存版本")
    root = dump("restore-confirm")
    tap_text(root, "确认恢复")
    root = wait_row("after-restore", TITLE)
    check_no_busy_error(root, "restore-previous-ack-refresh")
    open_row(TITLE, expected_strokes=1)
    back_to_library()

    long_press_row(TITLE)
    root = dump("actions-rename")
    tap_text(root, "重命名")
    set_edit_text("library-rename", RENAMED)
    root = wait_row("after-library-rename", RENAMED)
    if row_named(root, TITLE) is not None:
        raise AssertionError("old title remains after library rename")
    check_no_busy_error(root, "library-rename-ack-refresh")

    root = dump("search-before")
    search = require(root, cls="EditText")
    tap(search)
    shell("input text " + RENAMED)
    time.sleep(0.3)
    shell("input keyevent 4")
    root = dump("search-query-entered")
    tap_text(root, "搜索")
    root = wait_for("search-results", lambda r: row_named(r, RENAMED) is not None)
    if len(list_rows(root)) != 1:
        raise AssertionError(f"title filter returned {len(list_rows(root))} rows, expected 1")
    checks.append("title-search-scoped-to-active")
    tap_text(root, "清除搜索")
    root = wait_row("search-cleared", RENAMED)
    if len(list_rows(root)) < 3:
        raise AssertionError("clear search did not restore prior library rows")

    long_press_row(RENAMED)
    root = dump("actions-trash")
    tap_text(root, "移到回收站")
    root = dump("trash-confirm")
    tap_text(root, "移到回收站")
    root = wait_row("after-trash", RENAMED, present=False)
    check_no_busy_error(root, "trash-ack-refresh")
    tap_text(root, "回收站")
    root = wait_for("trash-list", lambda r: find(r, text="返回笔记") is not None and row_named(r, RENAMED) is not None)
    tap(require(row_named(root, RENAMED)))
    root = dump("trash-restore-dialog")
    tap_text(root, "恢复到笔记列表")
    root = wait_row("after-trash-restore", RENAMED, present=False)
    check_no_busy_error(root, "trash-restore-ack-refresh")
    tap_text(root, "返回笔记")
    root = wait_row("active-after-trash-restore", RENAMED)

    root = force_restart()
    root = wait_row("process-restart", RENAMED)
    check_no_busy_error(root, "new-process-library-read")
    open_row(RENAMED, expected_strokes=1)
    back_to_library()

    db_before_legacy = copy_database("notecore-flow-before-legacy.sqlite")
    database_observation = query_database(db_before_legacy, RENAMED)
    observations.append({"database_before_legacy": database_observation})

    root, legacy_rows = legacy_row_with_scroll()
    tap(legacy_rows[0])
    root = wait_for("legacy-editor", lambda r: find(r, desc="手写画布", contains=True) is not None, timeout=30)
    verify_stroke_count(root, 1)
    back_to_library()
    if legacy_hash() != LEGACY_HASH:
        raise AssertionError("legacy NCP bytes changed after read-only migration")
    observations.append({"legacy_sha256_after": legacy_hash()})

    shell(f"am force-stop {PACKAGE}")
    time.sleep(0.8)
    db_after_legacy = copy_database("notecore-flow-after-legacy.sqlite")
    final_db = query_database(db_after_legacy, RENAMED)
    if len(final_db["legacy_row"]) != 1 or final_db["legacy_row"][0][3] != "legacy-ncp":
        raise AssertionError(f"legacy was not migrated exactly once: {final_db['legacy_row']!r}")
    observations.append({"database_after_legacy": final_db})
    root = force_restart()
    root = wait_row("final-restart", RENAMED)
    root, legacy_rows = legacy_row_with_scroll()
    check_no_busy_error(root, "final-restart")

    logcat = subprocess.run([ADB, "-s", SERIAL, "logcat", "-d"], capture_output=True, timeout=60, check=True).stdout.decode("utf-8", "replace")
    interesting = [line for line in logcat.splitlines() if any(token in line for token in
                   ("FATAL EXCEPTION", "SQLiteException", "AndroidRuntime", "NoteCoreStorage"))]
    (OUT / "device-logcat-filtered.txt").write_text("\n".join(interesting) + "\n", encoding="utf-8")
    fatal = [line for line in interesting if "FATAL EXCEPTION" in line or "SQLiteException" in line]
    if fatal:
        raise AssertionError(f"fatal storage/Android errors in logcat: {fatal[-10:]}")
    checks.append("no-fatal-or-sqlite-exception-logcat")

    result = {"status": "passed", "api": 36, "serial": SERIAL, "package": PACKAGE,
              "checks": checks, "observations": observations,
              "legacy_source_preserved": True, "physical_device": False}
    (OUT / "flow-result.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        failure = {"status": "failed", "error": repr(error), "checks": checks, "observations": observations}
        (OUT / "flow-failure.json").write_text(json.dumps(failure, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        try:
            dump("failure")
            subprocess.run([ADB, "-s", SERIAL, "exec-out", "screencap", "-p"], stdout=(OUT / "failure.png").open("wb"), timeout=60)
        except Exception:
            pass
        raise
