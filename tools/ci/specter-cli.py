#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
1C:Specter Parallel Headless CLI Runner & Smart Retry Sharding Tool
Executes 1C:Specter UI tests in parallel using isolated temporary directories
with Smart Retry support and consolidated JUnit XML reporting for CI/CD pipelines.
"""

import argparse
import concurrent.futures
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path

FAILED_TESTS_CACHE_FILE = ".specter_failed_tests.json"


def parse_args():
    parser = argparse.ArgumentParser(
        description="1C:Specter Parallel CLI Test Runner with Smart Retry (CI/CD Sharding)",
        formatter_class=argparse.ArgumentDefaultsHelpFormatter,
    )
    parser.add_argument(
        "--workers",
        type=int,
        default=1,
        help="Number of parallel worker processes for test sharding",
    )
    parser.add_argument(
        "--test-list",
        default="",
        help="Path to JSON file containing a list of test modules or test cases to execute",
    )
    parser.add_argument(
        "--module",
        default="",
        help="Target single test suite module name (if --test-list is not provided)",
    )
    parser.add_argument(
        "--test",
        default="",
        help="Specific test method name (optional)",
    )
    parser.add_argument(
        "--client-path",
        default="1cv8c",
        help="Path to 1C thin client executable (1cv8c / 1cv8.exe)",
    )
    parser.add_argument(
        "--ib-conn",
        required=True,
        help="1C connection string: 'File=\"/path/to/ib\"' or 'Srvr=\"host\";Ref=\"db\"' or '/F \"path\"'",
    )
    parser.add_argument(
        "--user",
        "-u",
        default="",
        help="1C username (/N)",
    )
    parser.add_argument(
        "--password",
        "-p",
        default="",
        help="1C password (/P)",
    )
    parser.add_argument(
        "--timeout",
        type=int,
        default=300,
        help="Maximum timeout in seconds per worker to wait for test run completion",
    )
    parser.add_argument(
        "--report-path",
        default="junit-report.xml",
        help="Path where final consolidated JUnit XML report will be generated",
    )
    parser.add_argument(
        "--retry-failed",
        action="store_true",
        help="Smart Retry mode: if .specter_failed_tests.json exists, execute only previously failed tests",
    )
    parser.add_argument(
        "--strict",
        action="store_true",
        help="Strict gate: any skipped test/step (disabled test, converter SKIPPED, stub) makes exit code non-zero",
    )
    parser.add_argument(
        "--platform-path",
        default="",
        help="Platform executable path written to bridge-config.json (defaults to --client-path)",
    )
    parser.add_argument(
        "--bridge-port",
        type=int,
        default=4811,
        help="TestClient port written to bridge-config.json",
    )
    parser.add_argument(
        "--bridge-ws-url",
        default="",
        help="TestClient WS URL written to bridge-config.json",
    )
    parser.add_argument(
        "--features-dir",
        default="",
        help="Vanessa features directory written to bridge-config.json",
    )
    parser.add_argument(
        "--kill-script",
        default="",
        help="Kill script path written to bridge-config.json",
    )
    return parser.parse_args()


def bridge_config_payload(args) -> dict:
    """Builds the bridge-config.json contract payload for the 1C side."""
    return {
        "platformPath": args.platform_path or args.client_path,
        "port": args.bridge_port,
        "wsUrl": args.bridge_ws_url,
        "user": args.user,
        "password": args.password,
        "featuresDir": args.features_dir,
        "killScript": args.kill_script,
    }


def atomic_write_json(file_path: Path, data: dict):
    """Writes a JSON file atomically using a temporary file and atomic rename."""
    file_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = file_path.with_suffix(file_path.suffix + ".tmp")
    
    with open(tmp_path, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
        f.flush()
        os.fsync(f.fileno())

    tmp_path.replace(file_path)


def read_json_safe(file_path: Path, max_attempts=10, delay=0.1):
    """Safely reads a JSON file with retries to avoid reading half-written files."""
    for attempt in range(max_attempts):
        if not file_path.exists():
            time.sleep(delay)
            continue
        try:
            with open(file_path, "r", encoding="utf-8") as f:
                content = f.read().strip()
                if not content:
                    time.sleep(delay)
                    continue
                return json.loads(content)
        except (json.JSONDecodeError, OSError):
            time.sleep(delay)
    return None


def build_1c_command(client_path, ib_conn, out_dir_str, user="", password=""):
    """Builds the command-line invocation arguments for 1C thin client."""
    cmd = [client_path, "ENTERPRISE"]

    conn_str = ib_conn.strip()
    if conn_str.startswith("/F ") or conn_str.startswith("/S ") or conn_str.startswith("/IBConnectionString "):
        cmd.extend(conn_str.split(" ", 1))
    elif conn_str.startswith("File=") or conn_str.startswith("Srvr="):
        cmd.extend(["/IBConnectionString", conn_str])
    else:
        cmd.extend(["/IBConnectionString", f'File="{conn_str}"'])

    if user:
        cmd.extend(["/N", user])
    if password:
        cmd.extend(["/P", password])

    cmd.extend(["/C", f"SPECTER_START_BRIDGE|outDir={out_dir_str}"])
    return cmd


def run_worker(worker_id: int, module_name: str, test_name: str, client_path: str, ib_conn: str, timeout: int, user: str, password: str, bridge_config: dict):
    """
    Executes a single test module/case in an isolated temporary directory.
    Returns a dict with execution results, steps, status, duration, and worker info.
    """
    run_id = uuid.uuid4().hex
    start_time = time.time()
    
    # Create isolated temporary directory for file exchange
    temp_dir = tempfile.TemporaryDirectory(prefix=f"specter_worker_{worker_id}_")
    temp_path = Path(temp_dir.name).resolve()

    commands_file = temp_path / "bridge-commands.json"
    config_file = temp_path / "bridge-config.json"
    result_file = temp_path / f"bridge-result-{run_id}.json"

    print(f"[Worker {worker_id}] Starting module '{module_name or 'ALL'}' (test: {test_name or 'ALL'}, runId: {run_id[:8]}...) in {temp_path.name}")

    command_payload = {
        "runId": run_id,
        "module": module_name,
        "test": test_name,
        "timestamp": int(time.time() * 1000),
        "commands": [],
    }

    try:
        atomic_write_json(config_file, bridge_config)
        atomic_write_json(commands_file, command_payload)

        cmd = build_1c_command(
            client_path=client_path,
            ib_conn=ib_conn,
            out_dir_str=str(temp_path),
            user=user,
            password=password,
        )

        proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )

        deadline = start_time + timeout
        result_data = None

        while time.time() < deadline:
            if result_file.exists():
                result_data = read_json_safe(result_file)
                if result_data is not None and result_data.get("runId") == run_id:
                    break

            retcode = proc.poll()
            if retcode is not None:
                time.sleep(1.0)
                if result_file.exists():
                    result_data = read_json_safe(result_file)
                break

            time.sleep(0.5)

        duration = time.time() - start_time

        if proc.poll() is None:
            try:
                proc.terminate()
                proc.wait(timeout=3)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass

        if result_data is None:
            err_msg = f"Worker {worker_id} timeout or 1C crash (exit code: {proc.returncode})"
            print(f"[Worker {worker_id}] ERROR: {err_msg}")
            return {
                "worker_id": worker_id,
                "module": module_name or "DefaultModule",
                "test": test_name or "",
                "run_id": run_id,
                "status": "failed",
                "duration": duration,
                "steps": [{
                    "id": 1,
                    "action": test_name or f"WorkerRun_{module_name or 'All'}",
                    "status": "failed",
                    "message": err_msg,
                    "durationMs": int(duration * 1000),
                }],
                "error": err_msg,
            }

        status = str(result_data.get("status", "unknown")).lower()
        steps = result_data.get("steps", [])
        print(f"[Worker {worker_id}] Finished module '{module_name or 'ALL'}' with status: {status.upper()} in {duration:.2f}s")

        return {
            "worker_id": worker_id,
            "module": module_name or "DefaultModule",
            "test": test_name or "",
            "run_id": run_id,
            "status": status,
            "duration": duration,
            "steps": steps,
            "error": "",
        }

    except Exception as e:
        duration = time.time() - start_time
        err_msg = f"Worker {worker_id} exception: {e}"
        print(f"[Worker {worker_id}] ERROR: {err_msg}")
        return {
            "worker_id": worker_id,
            "module": module_name or "DefaultModule",
            "test": test_name or "",
            "run_id": run_id,
            "status": "error",
            "duration": duration,
            "steps": [{
                "id": 1,
                "action": test_name or f"WorkerException_{module_name or 'All'}",
                "status": "error",
                "message": err_msg,
                "durationMs": int(duration * 1000),
            }],
            "error": err_msg,
        }
    finally:
        try:
            if config_file.exists():
                config_file.unlink()
        except OSError:
            pass
        try:
            temp_dir.cleanup()
        except Exception:
            pass


def status_bucket(status) -> str:
    st = str(status or "").lower()
    if st in ("failed", "failure"):
        return "failed"
    if st in ("error", "aborted", "timeout"):
        return "error"
    if st == "skipped":
        return "skipped"
    if st == "passed":
        return "passed"
    return "unknown"


def count_results(results: list) -> tuple:
    """Returns (tests, failures, errors, skipped) counters."""
    tests = failures = errors = skipped = 0
    for res in results:
        steps = res.get("steps", [])
        if not steps:
            tests += 1
            bucket = status_bucket(res.get("status"))
            if bucket == "failed":
                failures += 1
            elif bucket == "error":
                errors += 1
            elif bucket == "skipped":
                skipped += 1
            elif bucket != "passed":
                failures += 1
        else:
            for s in steps:
                tests += 1
                bucket = status_bucket(s.get("status"))
                if bucket == "failed":
                    failures += 1
                elif bucket == "error":
                    errors += 1
                elif bucket == "skipped":
                    skipped += 1
                elif bucket != "passed":
                    failures += 1
    return tests, failures, errors, skipped


def generate_consolidated_junit(results: list, report_path: Path):
    """Generates a consolidated JUnit XML report from all worker results."""
    total_time = sum(res.get("duration", 0.0) for res in results)
    total_tests, total_failures, total_errors, total_skipped = count_results(results)

    testsuites = ET.Element("testsuites", {
        "name": "Specter Parallel Smart Retry 1C UI Tests",
        "tests": str(total_tests),
        "failures": str(total_failures),
        "errors": str(total_errors),
        "skipped": str(total_skipped),
        "time": f"{total_time:.3f}",
    })

    modules_map = {}
    for res in results:
        mod = res.get("module", "DefaultSuite")
        modules_map.setdefault(mod, []).append(res)

    for mod_name, mod_results in modules_map.items():
        mod_time = sum(r.get("duration", 0.0) for r in mod_results)
        mod_tests, mod_failures, mod_errors, mod_skipped = count_results(mod_results)

        testsuite = ET.SubElement(testsuites, "testsuite", {
            "name": mod_name,
            "tests": str(mod_tests),
            "failures": str(mod_failures),
            "errors": str(mod_errors),
            "skipped": str(mod_skipped),
            "time": f"{mod_time:.3f}",
            "timestamp": time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime()),
        })

        for r in mod_results:
            steps = r.get("steps", [])
            if not steps:
                tc_name = f"{mod_name}_Run"
                testcase = ET.SubElement(testsuite, "testcase", {
                    "name": tc_name,
                    "classname": f"1C.{mod_name}",
                    "time": f"{r.get('duration', 0.0):.3f}",
                })
                bucket = status_bucket(r.get("status"))
                err_msg = r.get("error") or f"Execution status: {r.get('status')}"
                if bucket == "skipped":
                    skip_el = ET.SubElement(testcase, "skipped", {"message": err_msg})
                    skip_el.text = err_msg
                elif bucket in ("failed", "unknown"):
                    fail_el = ET.SubElement(testcase, "failure", {
                        "message": err_msg,
                        "type": "SpecterExecutionFailure",
                    })
                    fail_el.text = err_msg
                elif bucket == "error":
                    err_el = ET.SubElement(testcase, "error", {
                        "message": err_msg,
                        "type": "ExecutionError",
                    })
                    err_el.text = err_msg
            else:
                for idx, s in enumerate(steps, 1):
                    action = s.get("action", f"step_{idx}")
                    locator = s.get("locator", "")
                    step_module = s.get("module") or mod_name
                    tc_name = locator if locator else (f"{action} [{s.get('id', idx)}]" if s.get("id") else action)
                    st = str(s.get("status", "")).lower()
                    detail = s.get("detail") or s.get("message") or s.get("error") or ""
                    step_time = float(s.get("durationMs", 0)) / 1000.0

                    testcase = ET.SubElement(testsuite, "testcase", {
                        "name": tc_name,
                        "classname": f"1C.{step_module}",
                        "time": f"{step_time:.3f}",
                    })

                    bucket = status_bucket(st)
                    if bucket == "failed":
                        fail_el = ET.SubElement(testcase, "failure", {
                            "message": detail or "Step failed",
                            "type": "AssertionFailure",
                        })
                        fail_el.text = f"Module: {step_module}\nAction: {action}\nLocator: {locator}\nDetails:\n{detail}"
                    elif bucket == "error":
                        err_el = ET.SubElement(testcase, "error", {
                            "message": detail or f"Execution error ({st})",
                            "type": "ExecutionError",
                        })
                        err_el.text = f"Module: {step_module}\nAction: {action}\nLocator: {locator}\nStatus: {st}\nDetails:\n{detail}"
                    elif bucket == "skipped":
                        skip_el = ET.SubElement(testcase, "skipped", {
                            "message": detail or "Test skipped",
                        })
                        skip_el.text = detail
                    elif bucket == "unknown":
                        fail_el = ET.SubElement(testcase, "failure", {
                            "message": detail or f"Non-PASSED status: {st}",
                            "type": "SpecterExecutionFailure",
                        })
                        fail_el.text = f"Module: {step_module}\nAction: {action}\nLocator: {locator}\nStatus: {st}\nDetails:\n{detail}"

    report_path.parent.mkdir(parents=True, exist_ok=True)
    tree = ET.ElementTree(testsuites)
    ET.indent(tree, space="  ", level=0)
    tree.write(report_path, encoding="utf-8", xml_declaration=True)


def main():
    args = parse_args()
    report_path = Path(args.report_path).resolve()
    failed_cache_path = Path(FAILED_TESTS_CACHE_FILE)

    print("========================================")
    print(" 1C:Specter Parallel Smart Retry CLI  ")
    print("========================================")
    print(f"Workers:       {args.workers}")
    print(f"Client Path:   {args.client_path}")
    print(f"Timeout:       {args.timeout}s")
    print(f"Report Output: {report_path}")
    print(f"Retry Failed:  {args.retry_failed}")
    print("----------------------------------------")

    tasks = []

    # Smart Retry logic: if --retry-failed is set and cache exists, load tasks from cache
    if args.retry_failed and failed_cache_path.exists():
        print(f"Smart Retry active: loading failed tests from '{failed_cache_path}'...")
        cached_data = read_json_safe(failed_cache_path)
        if cached_data and isinstance(cached_data, list):
            for item in cached_data:
                if isinstance(item, dict):
                    mod = item.get("module", "")
                    tst = item.get("test", "")
                    if mod or tst:
                        tasks.append((mod, tst))
            print(f"Loaded {len(tasks)} failed test tasks for retry.")
        else:
            print("Cached failed tests file is empty or invalid. Falling back to normal execution.")

    if not tasks:
        # Load from --test-list or arguments
        if args.test_list and Path(args.test_list).exists():
            try:
                with open(args.test_list, "r", encoding="utf-8") as f:
                    data = json.load(f)
                    if isinstance(data, list):
                        for item in data:
                            if isinstance(item, str):
                                tasks.append((item, args.test))
                            elif isinstance(item, dict):
                                tasks.append((item.get("module", ""), item.get("test", args.test)))
                    elif isinstance(data, dict) and "modules" in data:
                        for mod in data["modules"]:
                            tasks.append((mod, args.test))
            except Exception as e:
                print(f"WARNING: Failed to parse test list file '{args.test_list}': {e}", file=sys.stderr)

        if not tasks:
            tasks.append((args.module, args.test))

    print(f"Total test execution tasks scheduled: {len(tasks)}")

    results = []
    max_workers = max(1, min(args.workers, len(tasks)))
    bridge_config = bridge_config_payload(args)

    start_time = time.time()

    with concurrent.futures.ThreadPoolExecutor(max_workers=max_workers) as executor:
        future_to_task = {}
        for idx, (mod_name, test_name) in enumerate(tasks, 1):
            future = executor.submit(
                run_worker,
                worker_id=idx,
                module_name=mod_name,
                test_name=test_name,
                client_path=args.client_path,
                ib_conn=args.ib_conn,
                timeout=args.timeout,
                user=args.user,
                password=args.password,
                bridge_config=bridge_config,
            )
            future_to_task[future] = (idx, mod_name, test_name)

        for future in concurrent.futures.as_completed(future_to_task):
            idx, mod_name, test_name = future_to_task[future]
            try:
                res = future.result()
                results.append(res)
            except Exception as exc:
                print(f"[Task {idx}] Module '{mod_name}' generated an exception: {exc}", file=sys.stderr)
                results.append({
                    "worker_id": idx,
                    "module": mod_name or "DefaultModule",
                    "test": test_name or "",
                    "run_id": "exception",
                    "status": "error",
                    "duration": 0.0,
                    "steps": [],
                    "error": str(exc),
                })

    total_duration = time.time() - start_time

    # Generate consolidated JUnit XML
    generate_consolidated_junit(results, report_path)

    # Evaluate failures and collect failed tests for Smart Retry cache
    new_failed_tasks = []
    failed_runs = 0
    total_steps_passed = 0
    total_steps_failed = 0
    skipped_total = 0
    skipped_sources = {"S1 disabled": 0, "S2 converter": 0, "S3 stub": 0}
    skipped_report = []

    def classify_skipped(text: str) -> str:
        value = text or ""
        if "SKIPPED: STUB:" in value:
            return "S3 stub"
        if "SKIPPED:" in value:
            return "S2 converter"
        return "S1 disabled"

    for r in results:
        st = r.get("status", "").lower()
        has_failure = st not in ("passed", "skipped")
        steps = r.get("steps", [])

        if steps:
            for s in steps:
                sst = str(s.get("status", "")).lower()
                if sst == "passed":
                    total_steps_passed += 1
                elif sst in ("failed", "failure", "error", "aborted", "timeout"):
                    total_steps_failed += 1
                    has_failure = True
                elif sst == "skipped":
                    skipped_total += 1
                    source = classify_skipped(s.get("detail") or s.get("message") or s.get("error"))
                    skipped_sources[source] += 1
                    skipped_report.append(
                        f"{source}: module={s.get('module') or r.get('module', '')}, "
                        f"step={s.get('locator') or s.get('action') or s.get('id', '')}"
                    )
        else:
            if st == "skipped":
                skipped_total += 1
                source = classify_skipped(r.get("error") or r.get("message"))
                skipped_sources[source] += 1
                skipped_report.append(f"{source}: module={r.get('module', '')}, test={r.get('test', '')}")
            elif has_failure:
                total_steps_failed += 1

        if has_failure:
            failed_runs += 1
            new_failed_tasks.append({
                "module": r.get("module", ""),
                "test": r.get("test", ""),
            })

    # Smart Retry cache update
    if new_failed_tasks:
        print(f"\n[Smart Retry] Found {len(new_failed_tasks)} failed test tasks. Updating '{FAILED_TESTS_CACHE_FILE}' cache...")
        atomic_write_json(failed_cache_path, new_failed_tasks)
    else:
        print(f"\n[Smart Retry] All tests passed successfully! Removing '{FAILED_TESTS_CACHE_FILE}' cache if exists...")
        if failed_cache_path.exists():
            try:
                failed_cache_path.unlink()
            except OSError:
                pass

    print("\n========================================")
    print(f" Parallel Execution Summary              ")
    print("========================================")
    print(f"Total Duration:  {total_duration:.2f}s")
    print(f"Completed Tasks: {len(results)}")
    print(f"Failed Tasks:    {failed_runs}")
    print(f"Steps Passed:    {total_steps_passed}")
    print(f"Steps Failed:    {total_steps_failed}")
    print(f"Skipped Total:   {skipped_total}")
    print(f"Skipped Sources: S1 disabled={skipped_sources['S1 disabled']}, "
          f"S2 converter={skipped_sources['S2 converter']}, S3 stub={skipped_sources['S3 stub']}")
    for line in skipped_report:
        print(f"  [Skipped] {line}")
    print(f"JUnit Report:    {report_path}")
    print("========================================")

    strict_failed = args.strict and skipped_total > 0
    if args.strict:
        print(f"STRICT: {'FAILED' if strict_failed else 'OK'} (skipped_total={skipped_total})")

    return 0 if failed_runs == 0 and total_steps_failed == 0 and not strict_failed else 1


if __name__ == "__main__":
    sys.exit(main())
