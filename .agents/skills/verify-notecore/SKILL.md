---
name: verify-notecore
description: Cold-start verification skill for NoteCore (ANote-core): environment doctor, dedicated emulator launch, existing smoke/contract driving, artifact observation, and safe synthetic-data cleanup.
---

# verify-notecore

Thin verification facade over existing `tools/*.py` and `ci/verify.sh` scripts. Read [features/README.md](features/README.md) before driving a user flow.

## Scope & Boundaries

- Covers ordinary preview app E2E smoke checks, core boundary/fixture checks, JVM prototype verification, and read-only evidence audits.
- **Does NOT replace** `canvas-core` / `shared-core` contract tests, `tools/audit_c1_evidence.py`, or `C1-Perf` / `M-1` physical-device gates (stylus latency, heap, frame pacing, power-loss durability).
- Do not place new `.py` files in `tools/`; `tools/collect_verification.py` hashes `tools/*.py` against `reports/gradle-verification.sha256`.

## 1. Doctor

Run this first on any cold start (read-only; never modifies files or devices):

```bash
python .agents/skills/verify-notecore/control_notecore.py doctor
python .agents/skills/verify-notecore/control_notecore.py doctor --json --serial emulator-5580
```

Checks Python >= 3.9, repo root & git status, active `JAVA_HOME` (must be JDK 17 **with `jlink`** — if missing, lists discovered JDK 17 paths), `.gradle-user-home`, `adb` devices (separating `emulator-*` from physical devices), APK SHA vs `reports/preview-build.json`, `reports/verification.json` status, and macOS/iOS availability.

## 2. Launch

Dedicated emulators/simulators only. Physical Android serials are rejected with exit code 2.

```bash
# Android (dedicated emulator-* only)
python .agents/skills/verify-notecore/control_notecore.py launch --platform android --serial emulator-5580 --screenshot build/verify-notecore/launch.png

# Exit cleanup (stops app without clearing data)
adb -s emulator-5580 shell am force-stop dev.notecore.preview

# iOS Simulator (macOS only; requires booted NoteCorePreview device)
python .agents/skills/verify-notecore/control_notecore.py launch --platform ios --device <UDID>
```

## 3. Drive

Read [features/README.md](features/README.md) first to select the matching feature map and check its `Gotchas`.

| Goal | Command |
|---|---|
| Core boundaries, UTF-8/LF portability, fixture catalog | `python .agents/skills/verify-notecore/control_notecore.py verify --suite core` |
| Full JVM prototype tests + report collection | `python .agents/skills/verify-notecore/control_notecore.py verify --suite jvm` |
| Evidence binding audit without rewriting report | `python .agents/skills/verify-notecore/control_notecore.py verify --suite audit --read-only` |
| Android multi-page UI smoke (auto-checks existing `.ncp` hashes) | `python .agents/skills/verify-notecore/control_notecore.py drive --flow paged-smoke --serial emulator-5580 --clean-after` |
| Android synthetic multi-pointer / storage / recycling host | `python .agents/skills/verify-notecore/control_notecore.py drive --flow viewport-smoke --serial emulator-5580` |
| Android View inverse-mapping / input host | `python .agents/skills/verify-notecore/control_notecore.py drive --flow input-host --serial emulator-5580` |
| iOS Simulator install/launch smoke (macOS only) | `python .agents/skills/verify-notecore/control_notecore.py drive --flow ios-launch --device <UDID>` |
| iOS retained UI evidence integrity check | `python .agents/skills/verify-notecore/control_notecore.py drive --flow ios-ui-audit` |

## 4. Observe

Captures PID, `uiautomator dump` XML, `screencap -p` PNG, `files/preview-notes/alpha-library.sqlite*` SHA-256 inventory (`sqlite-inventory.json`), legacy `*.ncp` SHA-256 inventory (`ncp-inventory.json`), and filtered `logcat -d` (`NOTECORE_RENDER` / `dev.notecore`) into gitignored `build/verify-notecore/<timestamp>/`:

```bash
python .agents/skills/verify-notecore/control_notecore.py observe --serial emulator-5580
```

Outputs the path to `summary.json`.

## 5. Isolate

- **Never** run `pm clear`, `adb uninstall`, or AVD wipe.
- **Never** target physical devices (only `emulator-*` serials are accepted).
- Before driving `paged-smoke`, existing `files/preview-notes/*.ncp` hashes are snapshotted and verified unchanged afterwards.
- `clean` **never** touches `alpha-library.sqlite*`; it removes only legacy synthetic `.ncp` notes matching title prefixes (`NoteCoreVerify_` or `NoteCorePaged_`). Run dry-run first:

```bash
# Dry-run (lists matched synthetic .ncp notes, deletes nothing)
python .agents/skills/verify-notecore/control_notecore.py clean --serial emulator-5580

# Delete ONLY matched synthetic notes and verify remaining hashes are untouched
python .agents/skills/verify-notecore/control_notecore.py clean --serial emulator-5580 --apply
```

- On iOS, after any XCTest host run, restore the ordinary Simulator app payload without XCTest plugin before taking ordinary-UI evidence (`reports/ios-preview-restored.json`).

## Evidence Contract

Every verification reply must include:
1. Exact command run and exit code.
2. Observed output (counts, SHA-256 bindings, PID, or `build/verify-notecore/...` path).
3. Explicit unverified scope (e.g., physical stylus, heap, macOS/iOS not executed on Windows, C1/SQLite still pending).
