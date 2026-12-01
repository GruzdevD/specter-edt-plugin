#!/usr/bin/env python3
# -*- coding: utf-8 -*-
import argparse
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]

CORE_SOURCES = [
    "VanessaStep.java",
    "VanessaScenario.java",
    "VanessaFeatureParser.java",
    "VanessaConversionReport.java",
    "VanessaToBslConverter.java",
    "ConvRunner.java",
]
STUB_SOURCES = [
    "tools/convrunner-stub/src/org/osgi/framework/BundleActivator.java",
    "tools/convrunner-stub/src/ru/ozon/uitp/e2e/Activator.java",
]
DEFAULT_CONVERTER_DIR = "bundles/ru.ozon.uitp.e2e/src/ru/ozon/uitp/e2e/converter"


def javac_and_classes(workdir: Path, converter_dir: Path) -> Path:
    javac = shutil.which("javac")
    if not javac:
        print("SKIP: javac не найден в PATH — golden harness не запущен")
        sys.exit(2)
    classes = workdir / "classes"
    classes.mkdir(parents=True, exist_ok=True)
    sources = [ROOT / s for s in STUB_SOURCES]
    sources.extend(converter_dir / name for name in CORE_SOURCES)
    missing = [str(p) for p in sources if not p.exists()]
    if missing:
        print("ERROR: нет исходников: " + ", ".join(missing))
        sys.exit(2)
    proc = subprocess.run(
        [javac, "-encoding", "UTF-8", "-d", str(classes)] + [str(p) for p in sources],
        capture_output=True,
    )
    if proc.returncode != 0:
        print("ERROR: javac завершился с кодом %s" % proc.returncode)
        print(proc.stdout.decode("utf-8", "replace"))
        print(proc.stderr.decode("utf-8", "replace"))
        sys.exit(2)
    return classes


def run_converter(classes: Path, project: Path, mode: str, strict: bool, filter_text: str = ""):
    common = project / "src" / "CommonModules"
    common.mkdir(parents=True, exist_ok=True)
    cmd = [shutil.which("java") or "java", "-Dfile.encoding=UTF-8", "-cp", str(classes),
           "ru.ozon.uitp.e2e.converter.ConvRunner"]
    if strict:
        cmd.append("--strict")
    cmd.extend([str(HERE / "features"), str(project), filter_text, mode])
    proc = subprocess.run(cmd, capture_output=True)
    stdout = proc.stdout.decode("utf-8", "replace")
    stderr = proc.stderr.decode("utf-8", "replace")
    return proc.returncode, stdout, stderr


def collect_actual(project: Path, target: Path):
    if target.exists():
        shutil.rmtree(target)
    target.mkdir(parents=True)
    common = project / "src" / "CommonModules"
    modules = sorted(p for p in common.iterdir() if p.is_dir()) if common.exists() else []
    for module_dir in modules:
        bsl = module_dir / "Module.bsl"
        if bsl.exists():
            (target / (module_dir.name + ".bsl")).write_bytes(bsl.read_bytes())


def normalized(path: Path) -> str:
    return path.read_bytes().decode("utf-8", "replace").replace("\r\n", "\n").replace("\r", "\n")


def compare_dirs(expected: Path, actual: Path) -> list:
    problems = []
    expected.mkdir(parents=True, exist_ok=True)
    expected_files = {p.name: p for p in expected.iterdir() if p.is_file()}
    actual_files = {p.name: p for p in actual.iterdir() if p.is_file()}
    for name in sorted(set(expected_files) - set(actual_files)):
        problems.append("нет в выводе: " + name)
    for name in sorted(set(actual_files) - set(expected_files)):
        problems.append("лишний файл: " + name)
    for name in sorted(set(expected_files) & set(actual_files)):
        exp = normalized(expected_files[name])
        act = normalized(actual_files[name])
        if exp != act:
            exp_lines = exp.splitlines()
            act_lines = act.splitlines()
            line_no = 1
            for left, right in zip(exp_lines, act_lines):
                if left != right:
                    break
                line_no += 1
            problems.append("diff %s (строка %d): ожидалось %r, получено %r"
                            % (name, line_no,
                               exp_lines[line_no - 1] if line_no <= len(exp_lines) else "<конец>",
                               act_lines[line_no - 1] if line_no <= len(act_lines) else "<конец>"))
    return problems


def check_assertions(path: Path, stdout: str) -> list:
    problems = []
    if not path.exists():
        return problems
    for line in path.read_text(encoding="utf-8").splitlines():
        text = line.strip()
        if not text or text.startswith("#"):
            continue
        if text not in stdout:
            problems.append("нет строки отчёта: " + text)
    return problems


def update_expected(expected: Path, actual: Path):
    if expected.exists():
        shutil.rmtree(expected)
    expected.mkdir(parents=True)
    for item in actual.iterdir():
        if item.is_file():
            shutil.copyfile(item, expected / item.name)


def run_mode(classes: Path, mode: str, workdir: Path, update: bool) -> list:
    project = workdir / ("project-" + mode)
    code, stdout, stderr = run_converter(classes, project, mode, strict=False)
    print("--- mode=%s exit=%d ---" % (mode, code))
    print(stdout, end="" if stdout.endswith("\n") else "\n")
    if stderr.strip():
        print(stderr, file=sys.stderr)
    problems = []
    if code != 0:
        problems.append("ConvRunner exit=%d" % code)
    actual = workdir / ("actual-" + mode)
    collect_actual(project, actual)
    expected = HERE / "expected" / mode
    if update:
        update_expected(expected, actual)
    problems.extend(compare_dirs(expected, actual))
    problems.extend(check_assertions(HERE / "assert" / (mode + ".txt"), stdout))
    return problems


def run_strict_cases(classes: Path, workdir: Path) -> list:
    manifest = HERE / "strict" / "cases.txt"
    if not manifest.exists():
        return []
    problems = []
    for line in manifest.read_text(encoding="utf-8").splitlines():
        text = line.strip()
        if not text or text.startswith("#"):
            continue
        parts = text.split()
        if len(parts) != 2:
            problems.append("битая строка strict/cases.txt: " + text)
            continue
        filter_text, expected_exit = parts[0], int(parts[1])
        project = workdir / ("strict-" + filter_text)
        code, stdout, stderr = run_converter(classes, project, "feature", strict=True, filter_text=filter_text)
        print("--- strict filter=%s exit=%d (ожидался %d) ---" % (filter_text, code, expected_exit))
        if code != expected_exit:
            problems.append("strict filter=%s exit=%d, ожидался %d" % (filter_text, code, expected_exit))
            print(stdout, end="" if stdout.endswith("\n") else "\n")
            if stderr.strip():
                print(stderr, file=sys.stderr)
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description="Golden harness конвертера Vanessa -> BSL")
    parser.add_argument("--mode", choices=["all", "scenario", "feature"], default="all")
    parser.add_argument("--update", action="store_true", help="обновить expected/<mode> из текущего вывода")
    parser.add_argument("--converter-src", default=DEFAULT_CONVERTER_DIR,
                        help="каталог исходников конвертера (для снятия baseline)")
    parser.add_argument("--no-strict", action="store_true", help="не запускать strict-кейсы")
    args = parser.parse_args()

    converter_dir = (ROOT / args.converter_src).resolve()
    workdir = Path(tempfile.mkdtemp(prefix="converter-golden-"))
    try:
        classes = javac_and_classes(workdir, converter_dir)
        modes = ["scenario", "feature"] if args.mode == "all" else [args.mode]
        problems = []
        for mode in modes:
            problems.extend(run_mode(classes, mode, workdir, args.update))
        if not args.no_strict:
            problems.extend(run_strict_cases(classes, workdir))
        if problems:
            print("\nGOLDEN: FAILED")
            for problem in problems:
                print("  - " + problem)
            return 1
        print("\nGOLDEN: OK")
        return 0
    finally:
        shutil.rmtree(workdir, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
