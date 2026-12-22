#!/usr/bin/env python3
"""Run the C05 alpha-v1 fixture suite and bind it to current alpha DDL."""

import importlib.util
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
FIXTURE_DIRECTORY = ROOT / "fixtures" / "storage" / "alpha-v1"
FIXTURE_TEST_PATH = FIXTURE_DIRECTORY / "test_alpha_v1.py"
SCHEMA_PATH = FIXTURE_DIRECTORY / "schema.sql"
PRODUCTION_DATABASE_PATH = (
    ROOT / "android-app" / "src" / "main" / "java" / "dev" / "notecore" / "app"
    / "AlphaNoteDatabase.kt"
)
VERIFY_SCRIPT_PATH = ROOT / "ci" / "verify.sh"
JVM_WORKFLOW_PATH = ROOT / ".github" / "workflows" / "jvm.yml"


class SchemaBindingError(AssertionError):
    pass


def _object_names(sql, object_type):
    unique = r"(?:UNIQUE\s+)?" if object_type == "INDEX" else ""
    pattern = re.compile(
        r"CREATE\s+" + unique + object_type + r"\s+"
        r"(?:IF\s+NOT\s+EXISTS\s+)?([A-Za-z_][A-Za-z0-9_]*)",
        re.IGNORECASE,
    )
    return [match.group(1) for match in pattern.finditer(sql)]


def _create_statement(sql, object_type, name):
    unique = r"(?:UNIQUE\s+)?" if object_type == "INDEX" else ""
    pattern = re.compile(
        r"CREATE\s+" + unique + object_type + r"\s+"
        r"(?:IF\s+NOT\s+EXISTS\s+)?" + re.escape(name) + r"\b",
        re.IGNORECASE,
    )
    matches = list(pattern.finditer(sql))
    if len(matches) != 1:
        raise SchemaBindingError(
            f"expected exactly one {object_type} {name} definition, found {len(matches)}"
        )
    start = matches[0].start()
    opening = sql.find("(", matches[0].end())
    if opening < 0:
        raise SchemaBindingError(f"{object_type} {name} has no column list")

    depth = 0
    quoted = False
    index = opening
    while index < len(sql):
        char = sql[index]
        if char == "'":
            if quoted and index + 1 < len(sql) and sql[index + 1] == "'":
                index += 2
                continue
            quoted = not quoted
        elif not quoted:
            if char == "(":
                depth += 1
            elif char == ")":
                depth -= 1
                if depth == 0:
                    return sql[start:index + 1]
        index += 1
    raise SchemaBindingError(f"{object_type} {name} column list is not closed")


def _normalise_ddl(sql):
    sql = re.sub(r"\bIF\s+NOT\s+EXISTS\b", "", sql, flags=re.IGNORECASE)
    return " ".join(sql.split()).rstrip(";")


def assert_production_schema_matches(production_sql, fixture_sql):
    version_declarations = re.findall(
        r"\bSCHEMA_VERSION\s*=\s*1\b", production_sql
    )
    if len(version_declarations) != 1:
        raise SchemaBindingError("AlphaNoteDatabase must declare SCHEMA_VERSION = 1 exactly once")

    for object_type in ("TABLE", "INDEX"):
        expected_names = sorted(_object_names(fixture_sql, object_type))
        actual_names = sorted(_object_names(production_sql, object_type))
        if actual_names != expected_names:
            raise SchemaBindingError(
                f"alpha-v1 {object_type.lower()} set drifted: "
                f"fixture={expected_names}, production={actual_names}"
            )
        for name in expected_names:
            expected = _normalise_ddl(_create_statement(fixture_sql, object_type, name))
            actual = _normalise_ddl(_create_statement(production_sql, object_type, name))
            if actual != expected:
                raise SchemaBindingError(
                    f"alpha-v1 {object_type.lower()} {name} DDL differs from schema.sql\n"
                    f"fixture: {expected}\nproduction: {actual}"
                )


class AlphaV1ProductionSchemaTest(unittest.TestCase):
    def setUp(self):
        self.production_sql = PRODUCTION_DATABASE_PATH.read_text(encoding="utf-8")
        self.fixture_sql = SCHEMA_PATH.read_text(encoding="utf-8")

    def test_current_alpha_ddl_matches_fixed_v1_fixture(self):
        assert_production_schema_matches(self.production_sql, self.fixture_sql)

    def test_jvm_workflow_and_verify_script_keep_guard_wired(self):
        verify_script = VERIFY_SCRIPT_PATH.read_text(encoding="utf-8")
        self.assertIn(
            "-m unittest discover -s ci -p 'test_c05_alpha_v1_fixture.py'",
            verify_script,
        )
        workflow = JVM_WORKFLOW_PATH.read_text(encoding="utf-8")
        for trigger in (
            "ci/verify.sh",
            "ci/test_c05_alpha_v1_fixture.py",
            "android-app/**",
            "fixtures/**",
        ):
            self.assertRegex(
                workflow,
                r"(?m)^\s*-\s*'" + re.escape(trigger) + r"'\s*$",
                f"jvm.yml must retain the {trigger} push trigger",
            )

    def test_fixture_import_does_not_write_bytecode_beside_sources(self):
        with tempfile.TemporaryDirectory(prefix="notecore-c05-bytecode-") as directory:
            root = Path(directory)
            ci_directory = root / "ci"
            fixture_directory = root / "fixtures" / "storage" / "alpha-v1"
            ci_directory.mkdir(parents=True)
            fixture_directory.mkdir(parents=True)

            wrapper_path = Path(__file__).resolve()
            copied_wrapper = ci_directory / wrapper_path.name
            shutil.copyfile(wrapper_path, copied_wrapper)
            for name in ("test_alpha_v1.py", "generate_fixture.py", "verify_alpha_v1.py"):
                shutil.copyfile(FIXTURE_DIRECTORY / name, fixture_directory / name)

            # Apple's system Python redirects pycache to a user-wide directory.
            # Force source-adjacent caches so the regression is observable there too.
            driver = (
                "import runpy, sys\n"
                "sys.dont_write_bytecode = False\n"
                "if hasattr(sys, 'pycache_prefix'):\n"
                "    sys.pycache_prefix = None\n"
                f"runpy.run_path({str(copied_wrapper)!r}, "
                "run_name='notecore_c05_bytecode_probe')\n"
            )
            completed = subprocess.run(
                [sys.executable, "-c", driver],
                cwd=root,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=60,
                check=False,
            )
            self.assertEqual(
                completed.returncode,
                0,
                f"child import failed\nstdout:\n{completed.stdout}\nstderr:\n{completed.stderr}",
            )
            cache_directory = fixture_directory / "__pycache__"
            generated = sorted(path.name for path in cache_directory.glob("*.pyc")) \
                if cache_directory.is_dir() else []
            self.assertEqual(generated, [], "fixture import wrote source-tree bytecode")

    def test_changed_production_column_is_rejected(self):
        mutated = self.production_sql.replace(
            "deleted_at INTEGER,", "deleted_at INTEGER NOT NULL,", 1
        )
        self.assertNotEqual(mutated, self.production_sql)
        with self.assertRaises(SchemaBindingError):
            assert_production_schema_matches(mutated, self.fixture_sql)


def _load_fixture_test_module():
    spec = importlib.util.spec_from_file_location(
        "notecore_c05_alpha_v1_fixture_tests", FIXTURE_TEST_PATH
    )
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load {FIXTURE_TEST_PATH}")
    module = importlib.util.module_from_spec(spec)
    previous_dont_write_bytecode = sys.dont_write_bytecode
    sys.dont_write_bytecode = True
    try:
        sys.modules[spec.name] = module
        spec.loader.exec_module(module)
    finally:
        sys.dont_write_bytecode = previous_dont_write_bytecode
    return module


FIXTURE_TEST_MODULE = _load_fixture_test_module()


def load_tests(loader, standard_tests, pattern):
    suite = unittest.TestSuite()
    suite.addTests(loader.loadTestsFromTestCase(AlphaV1ProductionSchemaTest))
    suite.addTests(loader.loadTestsFromModule(FIXTURE_TEST_MODULE))
    return suite
