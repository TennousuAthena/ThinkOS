#!/usr/bin/env python3
"""Low-jitter parallel runner for tools/tests with identical unittest -I semantics.

Uses persistent `python3 -I` worker processes at `os.nice(10)` with bounded
concurrency (default: half CPU cores, capped at 2..4) so foreground desktop
apps never stutter while cutting full-suite wall time dramatically.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import queue
import subprocess
import sys
import time
import unittest

ROOT = Path(__file__).resolve().parents[1]
TESTS_DIR = ROOT / 'tools/tests'

# Split only the heaviest test files into method chunks so no single file creates a long tail.
CHUNK_FILES = {
    'test_registry_owner.py',
    'test_ota_lan.py',
    'test_ota5_ui.py',
    'test_ota_debug_crash.py',
    'test_ota_negative.py',
    'test_ota5_device.py',
    'test_registry_sources.py',
    'test_registry_discovery.py',
}

WORKER_CODE = r'''
import contextlib, io, json, os, sys, time, unittest
from pathlib import Path

tests_dir = sys.argv[1]
nice_level = int(sys.argv[2])
if nice_level > 0:
    try:
        os.nice(nice_level)
    except OSError:
        pass
sys.path.insert(0, tests_dir)
loader = unittest.TestLoader()
out = sys.stdout
for raw in sys.stdin:
    item = json.loads(raw)
    started = time.monotonic()
    buf = io.StringIO()
    suite = unittest.TestSuite()
    if item['kind'] == 'module':
        suite = loader.discover(tests_dir, pattern=item['file'])
    else:
        mod = __import__(item['module'])
        cls = getattr(mod, item['cls'])
        for method in item['methods']:
            suite.addTest(cls(method))
    with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf):
        runner = unittest.TextTestRunner(stream=buf, verbosity=1)
        result = runner.run(suite)
    elapsed = time.monotonic() - started
    reply = {
        'label': item['label'],
        'tests': result.testsRun,
        'ok': result.wasSuccessful(),
        'elapsed': elapsed,
        'output': '' if result.wasSuccessful() else buf.getvalue(),
    }
    out.write(json.dumps(reply) + '\n')
    out.flush()
'''


def default_workers():
    cpus = os.cpu_count() or 4
    return max(2, min(4, cpus // 2))


def build_work_items(pattern: str, jobs: int):
    files = sorted(TESTS_DIR.glob(pattern))
    if not files:
        return []
    items = []
    # Discover test method names for heavy files in one fast import pass? Even simpler:
    # parse test method names via unittest.TestLoader on heavy files only (no setUpClass run!).
    sys.path.insert(0, str(TESTS_DIR))
    loader = unittest.TestLoader()
    heavy_items = []
    light_items = []
    for path in files:
        if path.name in CHUNK_FILES and jobs > 1:
            mod_name = path.stem
            mod = __import__(mod_name)
            for attr in sorted(dir(mod)):
                obj = getattr(mod, attr)
                if isinstance(obj, type) and issubclass(obj, unittest.TestCase) and obj.__module__ == mod_name:
                    methods = loader.getTestCaseNames(obj)
                    if not methods:
                        continue
                    # Group 2-3 methods per chunk to balance class setup reuse vs tail latency.
                    chunk_size = max(2, (len(methods) + jobs - 1) // jobs)
                    for idx in range(0, len(methods), chunk_size):
                        part = methods[idx:idx + chunk_size]
                        heavy_items.append({
                            'kind': 'methods',
                            'module': mod_name,
                            'cls': attr,
                            'methods': part,
                            'label': f'{path.name}:{attr}[{idx}:{idx + len(part)}]',
                        })
        else:
            light_items.append({
                'kind': 'module',
                'file': path.name,
                'label': path.name,
            })
    # Schedule heavy OTA/registry chunks first so all workers stay evenly busy to the end.
    items.extend(heavy_items)
    items.extend(light_items)
    return items, len(files)


def run_worker(work_queue: queue.Queue, nice_level: int, results: list):
    proc = subprocess.Popen(
        [sys.executable, '-I', '-c', WORKER_CODE, str(TESTS_DIR), str(nice_level)],
        cwd=str(ROOT),
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        bufsize=1,
    )
    try:
        while True:
            try:
                item = work_queue.get_nowait()
            except queue.Empty:
                break
            proc.stdin.write(json.dumps(item) + '\n')
            proc.stdin.flush()
            line = proc.stdout.readline()
            if not line:
                err = proc.stderr.read()
                results.append({'label': item['label'], 'tests': 0, 'ok': False, 'elapsed': 0.0,
                                'output': f'Worker exited unexpectedly:\n{err}'})
                break
            results.append(json.loads(line))
    finally:
        if proc.stdin:
            proc.stdin.close()
        proc.wait(timeout=15)


def main(argv=None):
    parser = argparse.ArgumentParser(description='Run tools/tests in low-priority persistent parallel workers.')
    parser.add_argument('-j', '--jobs', type=int, default=default_workers(), help='Max parallel workers (default: 2..4)')
    parser.add_argument('--nice', type=int, default=10, help='OS nice increment to avoid machine stutter (default: 10)')
    parser.add_argument('-p', '--pattern', default='test_*.py', help='Glob pattern under tools/tests/')
    parser.add_argument('-v', '--verbose', action='store_true', help='Print per-chunk timings')
    args = parser.parse_args(argv)

    built = build_work_items(args.pattern, args.jobs)
    if not built:
        print('No test files matched', args.pattern, file=sys.stderr)
        return 1
    items, file_count = built

    work_queue = queue.Queue()
    for item in items:
        work_queue.put(item)

    started = time.monotonic()
    results = []
    worker_count = min(max(1, args.jobs), len(items))
    with ThreadPoolExecutor(max_workers=worker_count) as pool:
        futures = [pool.submit(run_worker, work_queue, args.nice, results) for _ in range(worker_count)]
        for f in futures:
            f.result()
    wall = time.monotonic() - started

    total_tests = sum(r['tests'] for r in results)
    failures = [r for r in results if not r['ok']]

    if args.verbose:
        for r in sorted(results, key=lambda x: x['elapsed'], reverse=True)[:15]:
            status = 'OK' if r['ok'] else 'FAIL'
            print(f"{r['elapsed']:6.2f}s  {r['tests']:3d} tests  {status:4s}  {r['label']}")

    for r in failures:
        print(f"\n=== FAILED: {r['label']} ===", file=sys.stderr)
        print(r['output'], file=sys.stderr)

    print(f'Ran {total_tests} tests across {file_count} files in {wall:.2f}s (jobs={worker_count}, nice={args.nice})')
    return 1 if failures else 0


if __name__ == '__main__':
    raise SystemExit(main())
