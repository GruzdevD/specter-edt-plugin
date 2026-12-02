"""С5, A7/A8/A9: unit-проверки tools/ci/specter-cli.py.

Файл с дефисом в имени загружается через importlib. Пароль в тестах не печатается:
проверяется только состав аргументов команды.
"""

import importlib.util
import json
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
CLI_PATH = ROOT / "tools" / "ci" / "specter-cli.py"

sys.dont_write_bytecode = True

_spec = importlib.util.spec_from_file_location("specter_cli_under_test", CLI_PATH)
cli = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(cli)


def _arg_after(cmd, flag):
    index = cmd.index(flag)
    if index + 1 >= len(cmd):
        raise AssertionError("после %s нет значения" % flag)
    return cmd[index + 1]


class StatusBucketTest(unittest.TestCase):
    def test_status_bucket_matrix(self):
        matrix = {
            "passed": "passed",
            "failed": "failed",
            "failure": "failed",
            "error": "error",
            "aborted": "error",
            "timeout": "error",
            "skipped": "skipped",
            "unknown": "unknown",
            "": "unknown",
            None: "unknown",
        }
        for status, expected in matrix.items():
            with self.subTest(status=status):
                self.assertEqual(expected, cli.status_bucket(status))

    def test_aborted_is_never_passed(self):
        for status in ("aborted", "ABORTED", "Aborted"):
            with self.subTest(status=status):
                bucket = cli.status_bucket(status)
                self.assertTrue(bucket != "passed", "aborted попал в passed")
                self.assertEqual("error", bucket)


class CountResultsTest(unittest.TestCase):
    def test_count_results_matrix(self):
        results = [
            {"status": "passed", "steps": []},
            {"status": "failed", "steps": []},
            {"status": "aborted", "steps": []},
            {"status": "skipped", "steps": []},
            {"status": "unknown", "steps": []},
            {"status": None, "steps": []},
            {"status": "", "steps": []},
            {"status": "passed", "steps": [
                {"status": "failed"},
                {"status": "passed"},
            ]},
        ]
        tests, failures, errors, skipped = cli.count_results(results)
        self.assertEqual(9, tests)
        self.assertEqual(5, failures)
        self.assertEqual(1, errors)
        self.assertEqual(1, skipped)

    def test_aborted_is_counted_as_error_not_passed(self):
        tests, failures, errors, skipped = cli.count_results(
            [{"status": "aborted", "steps": []}]
        )
        self.assertEqual((1, 0, 1, 0), (tests, failures, errors, skipped))


class JunitReportTest(unittest.TestCase):
    def _results(self):
        return [
            {"module": "МодульА", "status": "failed", "duration": 1.5,
             "error": "boom", "steps": []},
            {"module": "МодульА", "status": "aborted", "duration": 0.5,
             "steps": []},
            {"module": "МодульБ", "status": "skipped", "duration": 0.1,
             "steps": []},
            {"module": "МодульБ", "status": "unknown", "duration": 0.2,
             "steps": []},
            {"module": "МодульВ", "status": "passed", "duration": 0.3,
             "steps": [{"action": "step", "locator": "Тест_Шаг",
                        "status": "failed", "message": "assert-detail",
                        "module": "МодульВ", "durationMs": 10}]},
        ]

    def _generate(self, directory):
        report = Path(directory) / "junit.xml"
        cli.generate_consolidated_junit(self._results(), report)
        self.assertTrue(report.exists(), "JUnit-отчёт не создан")
        return ET.parse(report).getroot()

    def test_generate_consolidated_junit(self):
        with tempfile.TemporaryDirectory() as directory:
            root = self._generate(directory)
            self.assertEqual("testsuites", root.tag)
            self.assertEqual("5", root.get("tests"))
            self.assertEqual("3", root.get("failures"))
            self.assertEqual("1", root.get("errors"))
            self.assertEqual("1", root.get("skipped"))

            suites = {suite.get("name"): suite for suite in root.findall("testsuite")}
            self.assertEqual({"МодульА", "МодульБ", "МодульВ"}, set(suites))

            cases = {}
            for suite in root.findall("testsuite"):
                for case in suite.findall("testcase"):
                    cases.setdefault(case.get("classname"), []).append(case)

            module_a = cases.get("1C.МодульА", [])
            self.assertEqual(2, len(module_a), "неверное число testcase модуля А")
            failed = [case for case in module_a if case.find("failure") is not None]
            aborted = [case for case in module_a if case.find("error") is not None]
            self.assertEqual(1, len(failed), "failed не стал failure")
            self.assertEqual(1, len(aborted), "aborted не стал error")
            self.assertTrue("boom" in (failed[0].find("failure").get("message") or ""),
                            "текст ошибки failed потерян")

            module_b = cases.get("1C.МодульБ", [])
            self.assertEqual(2, len(module_b), "неверное число testcase модуля Б")
            self.assertTrue(any(case.find("skipped") is not None for case in module_b),
                            "skipped не стал skipped")
            unknown = [case for case in module_b if case.find("failure") is not None]
            self.assertEqual(1, len(unknown), "unknown не стал failure")
            unknown_message = unknown[0].find("failure").get("message") or ""
            self.assertTrue("unknown" in unknown_message.lower(),
                            "unknown потерял исходный статус")

            step_cases = cases.get("1C.МодульВ", [])
            self.assertEqual(1, len(step_cases), "нет testcase шага")
            self.assertTrue(step_cases[0].get("name") == "Тест_Шаг",
                            "locator шага не стал именем testcase")
            failure_text = step_cases[0].find("failure").text or ""
            self.assertTrue("МодульВ" in failure_text, "модуль не попал в текст")
            self.assertTrue("assert-detail" in failure_text, "детали не попали в текст")

    def test_unknown_is_failure_not_skipped_or_passed(self):
        results = [{"module": "МодульХ", "status": "unknown", "duration": 0.0, "steps": []}]
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory) / "junit.xml"
            cli.generate_consolidated_junit(results, report)
            root = ET.parse(report).getroot()
            case = next(
                c for suite in root.findall("testsuite")
                for c in suite.findall("testcase")
            )
            self.assertIsNotNone(case.find("failure"), "unknown не помечен failure")
            self.assertIsNone(case.find("skipped"), "unknown ошибочно помечен skipped")


class SmartRetryIoTest(unittest.TestCase):
    def test_read_json_safe_missing_broken_empty_valid(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            missing = base / "missing.json"
            self.assertIsNone(cli.read_json_safe(missing, max_attempts=2, delay=0.001))

            broken = base / "broken.json"
            broken.write_text('{"runId": ', encoding="utf-8")
            self.assertIsNone(cli.read_json_safe(broken, max_attempts=2, delay=0.001))

            empty = base / "empty.json"
            empty.write_text("  \n", encoding="utf-8")
            self.assertIsNone(cli.read_json_safe(empty, max_attempts=2, delay=0.001))

            valid = base / "valid.json"
            payload = {"module": "СП_Тест", "test": "", "items": [1, 2]}
            valid.write_text(json.dumps(payload), encoding="utf-8")
            self.assertEqual(payload, cli.read_json_safe(valid, max_attempts=2, delay=0.001))

    def test_atomic_write_json_is_complete(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "nested" / "bridge-result.json"
            payload = {"runId": "abc", "status": "aborted", "steps": [{"status": "failed"}]}
            cli.atomic_write_json(path, payload)
            self.assertTrue(path.exists(), "файл не создан")
            self.assertEqual(payload, json.loads(path.read_text(encoding="utf-8")))
            leftovers = sorted(p.name for p in path.parent.iterdir() if p.name != path.name)
            self.assertEqual([], leftovers, "остались временные файлы: " + ", ".join(leftovers))


class BuildCommandTest(unittest.TestCase):
    def test_command_composition(self):
        password = "s3cret-not-for-output"
        cmd = cli.build_1c_command(
            "1cv8c", 'File="/tmp/ib"', "/tmp/out",
            user="tester", password=password,
        )
        self.assertTrue(cmd[0] == "1cv8c", "клиент не первым аргументом")
        self.assertTrue(cmd[1] == "ENTERPRISE", "нет режима ENTERPRISE")
        self.assertTrue("/IBConnectionString" in cmd, "нет /IBConnectionString")
        self.assertTrue(
            _arg_after(cmd, "/IBConnectionString") == 'File="/tmp/ib"',
            "неверная строка подключения",
        )
        self.assertTrue(_arg_after(cmd, "/N") == "tester", "неверный пользователь")
        self.assertTrue(_arg_after(cmd, "/P") == password, "неверный пароль")
        marker = _arg_after(cmd, "/C")
        self.assertTrue(marker.startswith("SPECTER_START_BRIDGE"), "нет маркера моста")
        self.assertTrue("outDir=/tmp/out" in marker, "нет outDir в маркере")

    def test_no_password_argument_when_empty(self):
        cmd = cli.build_1c_command("1cv8c", "File=\"/tmp/ib\"", "/tmp/out")
        self.assertFalse("/P" in cmd, "пустой пароль всё равно передан")
        self.assertFalse("/N" in cmd, "пустой пользователь всё равно передан")

    def test_connection_string_forms(self):
        cmd = cli.build_1c_command("1cv8c", '/F "/tmp/ib"', "/tmp/out")
        self.assertTrue("/F" in cmd, "форма /F не разобрана")
        self.assertTrue(_arg_after(cmd, "/F") == '"/tmp/ib"', "путь из /F потерян")

        cmd = cli.build_1c_command("1cv8c", "/tmp/ib", "/tmp/out")
        self.assertTrue("/IBConnectionString" in cmd, "путь не обёрнут в /IBConnectionString")
        self.assertTrue(
            _arg_after(cmd, "/IBConnectionString") == 'File="/tmp/ib"',
            "путь не обёрнут в File=\"...\"",
        )


if __name__ == "__main__":
    unittest.main()
