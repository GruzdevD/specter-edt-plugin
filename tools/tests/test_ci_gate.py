"""С6, A3/A18: CI-гейты Specter.

Шаблон GitLab CI и GitHub Actions разбираются текстовым поиском (PyYAML в репо нет).
Известные дефекты CI зафиксированы как expectedFailure.
"""

import re
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TEMPLATE = ROOT / "tools" / "ci" / "gitlab-ci-template.yml"
WORKFLOW_DIR = ROOT / ".github" / "workflows"
CI_FILES = (TEMPLATE, ROOT / ".gitlab-ci.yml")
GOLDEN_MARKERS = ("converter-golden", "run_golden")
TOP_LEVEL_KEY_RE = re.compile(r"^([A-Za-z0-9_.-]+):\s*$", re.M)
BRANCHES_RE = re.compile(r"branches:\s*\[([^\]]+)\]")


def _text(path):
    return path.read_text(encoding="utf-8")


def _template_text():
    return _text(TEMPLATE) if TEMPLATE.exists() else ""


def _features_dir():
    match = re.search(r'^\s*FEATURES_DIR:\s*"?([^"\n]+?)"?\s*$',
                      _template_text(), re.M)
    return match.group(1).strip() if match else None


def _workflows():
    if not WORKFLOW_DIR.is_dir():
        return []
    return sorted(WORKFLOW_DIR.glob("*.yml"))


def _ci_files_with_text():
    files = [path for path in CI_FILES if path.exists()] + _workflows()
    return [(path, _text(path)) for path in files]


def _default_branch():
    try:
        result = subprocess.run(
            ["git", "symbolic-ref", "--short", "refs/remotes/origin/HEAD"],
            cwd=str(ROOT), capture_output=True, text=True, timeout=10,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    if result.returncode != 0:
        return None
    ref = result.stdout.strip()
    return ref.split("/", 1)[1] if "/" in ref else ref


def _workflow_branches():
    branches = {}
    for path in _workflows():
        for match in BRANCHES_RE.findall(_text(path)):
            for name in match.split(","):
                branch = name.strip().strip("'\"")
                if branch:
                    branches.setdefault(branch, set()).add(path.name)
    return branches


class CiTemplateTest(unittest.TestCase):
    """Шаблон CI читается и содержит исполняемые шаги."""

    def test_template_text_parses(self):
        if not TEMPLATE.exists():
            self.skipTest("нет %s" % TEMPLATE.relative_to(ROOT))
        text = _template_text()
        keys = TOP_LEVEL_KEY_RE.findall(text)
        self.assertTrue(keys, "в шаблоне не найдено ни одного top-level ключа")
        self.assertTrue("stages:" in text, "в шаблоне нет stages:")
        self.assertTrue("script:" in text, "в шаблоне нет script:")
        self.assertTrue(
            "tools/ci/specter-cli.py" in text,
            "в шаблоне нет запуска tools/ci/specter-cli.py",
        )

    @unittest.expectedFailure
    def test_features_dir_has_gherkin(self):
        features_dir = _features_dir()
        self.assertTrue(features_dir, "в шаблоне не задан FEATURES_DIR")
        target = ROOT / features_dir
        self.assertTrue(target.is_dir(), "FEATURES_DIR=%s не каталог" % features_dir)
        gherkin = sorted(
            path.name for path in target.rglob("*.feature") if path.is_file()
        )
        contents = sorted(path.name for path in target.iterdir())[:10]
        print(
            "\n[дефект] FEATURES_DIR=%s: Gherkin-файлов %d, содержимое: %s"
            % (features_dir, len(gherkin), ", ".join(contents)))
        self.assertTrue(
            gherkin,
            "FEATURES_DIR=%s не содержит Gherkin .feature; --strict проходит "
            "на нуле фич. Содержимое: %s" % (features_dir, ", ".join(contents)),
        )

    @unittest.expectedFailure
    def test_golden_connected_to_ci(self):
        hits = sorted(
            path.name for path, text in _ci_files_with_text()
            if any(marker in text for marker in GOLDEN_MARKERS)
        )
        print("\n[дефект] golden подключён в CI: %s" % (", ".join(hits) or "нигде"))
        self.assertTrue(
            hits,
            "tools/converter-golden/run_golden.py не вызывается ни в CI-шаблоне, "
            "ни в workflow",
        )


class WorkflowBranchTest(unittest.TestCase):
    """Фильтры веток workflow должны совпадать с основной веткой репозитория."""

    def test_workflow_branches_match_default_branch(self):
        if not _workflows():
            self.skipTest("нет .github/workflows/*.yml")
        default = _default_branch()
        if not default:
            self.skipTest("нет origin/HEAD в рабочей копии — основная ветка неизвестна")
        branches = _workflow_branches()
        self.assertTrue(branches, "в workflow не найдено фильтров branches")
        stale = sorted(
            "%s (%s)" % (branch, ", ".join(sorted(names)))
            for branch, names in branches.items()
            if branch != default
        )
        self.assertEqual(
            [],
            stale,
            "workflow ссылается на ветки, отличные от основной %r: %s"
            % (default, "; ".join(stale)),
        )


if __name__ == "__main__":
    unittest.main()
