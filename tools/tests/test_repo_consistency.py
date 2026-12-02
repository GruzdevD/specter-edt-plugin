"""С1/С14, A17: согласованность метаданных, версий и путей репозитория.

Проверки читают только файлы рабочей копии и не требуют 1С, сети или Java.
Известные расхождения зафиксированы как expectedFailure с фактическими значениями.
"""

import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
EXTENSION = ROOT / "extension" / "СП_Тестирование"
MDO = EXTENSION / "src" / "Configuration" / "Configuration.mdo"
COMMON_MODULES = EXTENSION / "src" / "CommonModules"
README_FILES = (ROOT / "README.md", EXTENSION / "README.md")

PATH_PREFIXES = (
    "scripts", "tools", "extension", "bundles", "features", "docs",
    "src", "targets", "repositories", "public",
)
PATH_RE = re.compile(
    r"(?<![\w/.-])((?:%s)/[A-Za-zА-Яа-яЁё0-9_.\-/]+)" % "|".join(PATH_PREFIXES)
)


def _text(path):
    return path.read_text(encoding="utf-8")


def _mdo_common_modules():
    return set(re.findall(
        r"<commonModules>CommonModule\.([^<]+)</commonModules>", _text(MDO)
    ))


def _module_dirs():
    return {p.name for p in COMMON_MODULES.iterdir() if p.is_dir()}


def _pom_version():
    match = re.search(r"<version>([^<]+)</version>", _text(ROOT / "pom.xml"))
    return match.group(1).strip() if match else None


def _mdo_version():
    match = re.search(r"<version>([^<]+)</version>", _text(MDO))
    return match.group(1).strip() if match else None


def _package_version():
    return str(json.loads(_text(ROOT / "package.json")).get("version") or "")


def _readme_version():
    readme = EXTENSION / "README.md"
    if not readme.exists():
        return None
    versions = re.findall(r"`(\d+\.\d+\.\d+(?:-[A-Za-z0-9.]+)?)`", _text(readme))
    return versions[0] if versions else None


def _readme_paths():
    found = {}
    for readme in README_FILES:
        if not readme.exists():
            continue
        for raw in PATH_RE.findall(_text(readme)):
            candidate = raw.rstrip(".,;:)")
            if "/target/" in candidate:
                continue
            if "." not in candidate.rsplit("/", 1)[-1]:
                continue
            found.setdefault(candidate, str(readme.relative_to(ROOT)))
    return found


class MdoConsistencyTest(unittest.TestCase):
    """Соответствие Configuration.mdo и каталогов CommonModules."""

    def setUp(self):
        if not MDO.exists():
            self.skipTest("нет %s" % MDO.relative_to(ROOT))
        if not COMMON_MODULES.is_dir():
            self.skipTest("нет каталога CommonModules")

    def test_mdo_dir_consistency(self):
        unregistered = sorted(_module_dirs() - _mdo_common_modules())
        self.assertEqual(
            [],
            unregistered,
            "каталоги модулей не зарегистрированы в Configuration.mdo: "
            + ", ".join(unregistered),
        )

    @unittest.expectedFailure
    def test_mdo_modules_have_dirs(self):
        missing = sorted(_mdo_common_modules() - _module_dirs())
        print(
            "\n[дефект] mdo ссылается на %d модулей, каталогов %d, без каталога %d: %s"
            % (len(_mdo_common_modules()), len(_module_dirs()), len(missing),
               ", ".join(missing[:5]) + (" ..." if len(missing) > 5 else ""))
        )
        self.assertEqual(
            [],
            missing,
            "в Configuration.mdo есть модули без каталога в src/CommonModules: "
            + ", ".join(missing),
        )


class VersionConsistencyTest(unittest.TestCase):
    """Версии плагина и расширения должны совпадать."""

    def setUp(self):
        for path in (ROOT / "pom.xml", MDO, ROOT / "package.json"):
            if not path.exists():
                self.skipTest("нет %s" % path.relative_to(ROOT))

    @unittest.expectedFailure
    def test_versions_consistent(self):
        versions = {
            "pom.xml": _pom_version(),
            "Configuration.mdo": _mdo_version(),
            "package.json": _package_version(),
            "extension README": _readme_version(),
        }
        print("\n[дефект] версии: " + "; ".join(
            "%s=%s" % (name, value) for name, value in versions.items()))
        self.assertEqual(
            1,
            len(set(value for value in versions.values() if value)),
            "версии расходятся: " + "; ".join(
                "%s=%s" % (name, value) for name, value in versions.items()),
        )


class ReadmePathsTest(unittest.TestCase):
    """Пути, упомянутые в README, должны существовать в репозитории."""

    def setUp(self):
        if not any(path.exists() for path in README_FILES):
            self.skipTest("нет README")

    @unittest.expectedFailure
    def test_readme_paths_exist(self):
        mentioned = _readme_paths()
        self.assertTrue(mentioned, "в README не найдено ни одного пути")
        missing = sorted(path for path in mentioned if not (ROOT / path).exists())
        print("\n[дефект] отсутствующие пути из README: " + (
            ", ".join("%s (%s)" % (path, mentioned[path]) for path in missing)
            or "нет"))
        self.assertEqual(
            [],
            missing,
            "в README упомянуты отсутствующие пути: "
            + ", ".join("%s (%s)" % (path, mentioned[path]) for path in missing),
        )


if __name__ == "__main__":
    unittest.main()
