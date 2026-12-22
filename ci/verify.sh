#!/usr/bin/env bash
set -euo pipefail
task_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$task_root"
: "${JAVA_HOME:?Set JAVA_HOME to JDK 17 before running verification}"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$task_root/.gradle-user-home}"
task_python="${PYTHON_BIN:-python3}"
"$task_python" tools/verify_portable_inputs.py
"$task_python" -m unittest discover -s ci -p 'test_c05_alpha_v1_fixture.py'
"$task_python" tools/check_architecture.py
"$task_python" tools/verify_android_m1_capture.py
"$task_python" tools/verify_android_m1_trace.py
"$task_python" tools/verify_android_m1_trace_quality.py
"$task_python" tools/verify_m1_pen_video.py
./gradlew --no-daemon --console=plain verifyPrototype :canvas-core:runPrototype
"$task_python" tools/collect_verification.py
