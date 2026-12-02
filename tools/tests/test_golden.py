"""С3, A1/A2/A6: golden-харнесс конвертера Vanessa -> BSL.

Тест запускает tools/converter-golden/run_golden.py один раз на класс.
Без javac/java в PATH проверки пропускаются.
"""

import re
import shutil
import subprocess
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "tools" / "converter-golden" / "run_golden.py"

STRICT_LINE_RE = re.compile(
    r"^--- strict filter=(.+?) exit=(\d+) \(ожидался (\d+)\) ---$", re.M
)
COUNTERS_RE = re.compile(
    r"stub_count=(\d+)\s+skipped_count=(\d+)"
    r"(?:\s+fallback_count=(\d+))?\s+translated_steps=(\d+)"
)


class GoldenHarnessTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if not SCRIPT.exists():
            raise unittest.SkipTest("нет %s" % SCRIPT.relative_to(ROOT))
        if not shutil.which("javac") or not shutil.which("java"):
            raise unittest.SkipTest("javac/java нет в PATH")
        cls.proc = subprocess.run(
            [sys.executable, str(SCRIPT)],
            cwd=str(ROOT),
            capture_output=True,
            text=True,
            timeout=600,
        )
        cls.stdout = cls.proc.stdout
        cls.stderr = cls.proc.stderr

    def _tail(self):
        return (self.stdout + self.stderr)[-4000:]

    def test_exit_ok(self):
        self.assertEqual(0, self.proc.returncode, "run_golden.py упал:\n" + self._tail())
        self.assertIn("GOLDEN: OK", self.stdout, "нет маркера GOLDEN: OK:\n" + self._tail())

    def test_strict_matrix_matches(self):
        cases = STRICT_LINE_RE.findall(self.stdout)
        self.assertTrue(cases, "в выводе нет строк strict-матрицы:\n" + self._tail())
        mismatches = [
            "filter=%s exit=%s ожидался %s" % (name, actual, expected)
            for name, actual, expected in cases
            if actual != expected
        ]
        self.assertEqual([], mismatches, "strict-кейсы разошлись: " + "; ".join(mismatches))

    def test_report_counters_are_integers(self):
        lines = COUNTERS_RE.findall(self.stdout)
        self.assertTrue(lines, "в выводе нет счётчиков stub/skipped/translated:\n" + self._tail())
        for stub_count, skipped_count, fallback_count, translated_steps in lines:
            for name, value in (
                ("stub_count", stub_count),
                ("skipped_count", skipped_count),
                ("fallback_count", fallback_count or "0"),
                ("translated_steps", translated_steps),
            ):
                self.assertRegex(value, r"^\d+$", "%s не целое число: %r" % (name, value))


if __name__ == "__main__":
    unittest.main()
