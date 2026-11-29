"""Regressions for the deprecation report captured by Actions run 41767459085."""

from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "check-2026-3-deprecations.py"
FIXTURE = Path(__file__).resolve().parent / "fixtures" / "pycharm-263-deprecated-usages.txt"


class DeprecationBaselineTest(unittest.TestCase):
    def run_checker(self, report):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            target = root / "PY-263.7307.50/plugins/com.alicejump.okscripttoolkit/1.27.0/deprecated-usages.txt"
            target.parent.mkdir(parents=True)
            target.write_text(report, encoding="utf-8")
            return subprocess.run(
                [sys.executable, str(SCRIPT), str(root)],
                capture_output=True,
                text=True,
                check=False,
            )

    def test_accepts_observed_verifier_report(self):
        result = self.run_checker(FIXTURE.read_text(encoding="utf-8"))
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_rejects_signature_drift_with_the_same_four_callers(self):
        report = FIXTURE.read_text(encoding="utf-8")
        for original, replacement in (
            ("boolean arg1)", "boolean arg1, boolean arg2)"),
            ("boolean arg1)", "int arg1)"),
            (" : com.intellij.openapi.fileEditor.FileEditor[]", " : com.intellij.openapi.fileEditor.FileEditor"),
        ):
            with self.subTest(replacement=replacement):
                changed = report.replace(original, replacement, 1)
                result = self.run_checker(changed)
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
