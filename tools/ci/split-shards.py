#!/usr/bin/env python3
"""Duration-aware sharding for the instrumented UI suites (TURBO pipeline).

- Scans androidTest sources for test classes (+ @Test counts).
- Excludes classes that own dedicated fail-closed CI cells (they would run twice).
- LPT-balances lanes by duration from tools/ci/ui-timings.json (slowest first).
- Emits per-lane `-e class` lists as GitHub Actions outputs (classes_<i>).

Modes:
  split   -- app rider --lanes 4 --emit ci    (default)
  merge   -- absorb real JUnit XML durations into ui-timings.json, rewrite it
             (run after a full matrix: split-shards.py merge --xml-dir <dir with
              TEST-*.xml> ; then commit the updated timings file)

Empty lane => exit 1 (fail-closed; a shard that runs zero tests lies).
"""
import argparse
import glob
import json
import os
import re
import sys

TEST_ROOTS = {
    "rider": "android/app-rider/src/androidTest/kotlin/com/ridehailing/rider",
    "driver": "android/app-driver/src/androidTest/kotlin/com/ridehailing/driver",
}
# Classes with a dedicated fail-closed CI cell (e2e-booking / e2e-mesh-gate5 /
# e2e-driver-flow): excluding them keeps every test at exactly one cell.
DEDICATED = {
    "rider": {"com.ridehailing.rider.BookingInstrumentedTest",
              "com.ridehailing.rider.Gate5BridgeInstrumentedTest"},
    "driver": {"com.ridehailing.driver.DriverBoardInstrumentedTest"},  # own lane 0
}
PKG = {"rider": "com.ridehailing.rider", "driver": "com.ridehailing.driver"}


def scan_suite(app):
    """-> {fqcn: n_tests} discovered from source (never stale vs code)."""
    out = {}
    for f in glob.glob(os.path.join(TEST_ROOTS[app], "*.kt")):
        src = open(f, encoding="utf-8").read()
        m = re.search(r"(?:^|\n)\s*(?:internal\s+)?class\s+(\w+)", src)
        if not m:
            continue
        cls = f"{PKG[app]}.{m.group(1)}"
        n = len(re.findall(r"@Test", src))
        if n:
            out[cls] = n
    return out


def load_timings():
    p = os.path.join(os.path.dirname(__file__), "ui-timings.json")
    with open(p, encoding="utf-8") as f:
        d = json.load(f)
    return {k: v for k, v in d.items() if not k.startswith("_")}


def lpt(items, lanes):
    """items: [(dur, label)] slowest-first LPT -> [ [label,...] ]"""
    lanes_out = [[] for _ in range(lanes)]
    loads = [0.0] * lanes
    for dur, label in sorted(items, reverse=True):
        i = loads.index(min(loads))
        lanes_out[i].append(label)
        loads[i] += dur
    return lanes_out, loads


def split(app, lanes_n):
    suite = scan_suite(app)
    timings = load_timings()
    # DriverBoard (driver) is excluded via DEDICATED: it owns the fail-closed
    # e2e-driver-flow cell and runs nowhere else (no duplicate 8-min lane).
    rest = [(timings.get(c, 180.0), c) for c in suite if c not in DEDICATED[app]]
    lanes, loads = lpt(rest, lanes_n)
    for i, lane in enumerate(lanes):
        if not lane:
            print(f"lane {i} EMPTY - suite smaller than lane count; collapse lanes",
                  file=sys.stderr)
            return None
    return lanes, loads


def emit_ci(lanes):
    """Emit classes_N=... as step outputs.

    TURBO fix (run 47243093437): run-step outputs are captured ONLY via
    $GITHUB_OUTPUT - stdout `name=value` lines are not, so CLASS_LIST rendered
    empty for every lane. Write to $GITHUB_OUTPUT when present, stdout otherwise.
    """
    out = os.environ.get("GITHUB_OUTPUT")
    for i, lane in enumerate(lanes):
        line = f"classes_{i}=" + ",".join(lane)
        if out:
            with open(out, "a", encoding="utf-8") as f:
                f.write(line + "\n")
        print(line)


def merge_xml(xml_dir):
    """Absorb real durations into ui-timings.json (per class).

    Two sources, both produced by the tuned pipeline:
    - class-timings.json (run-ui-tests.sh per-class instrument wall-clock) - preferred
      when present: exact per-class seconds, no distribution assumptions.
    - TEST-*.xml (JUnit XML), durations distributed across the classes in the file.
    """
    timings = load_timings()
    seen = {}
    for f in glob.glob(os.path.join(xml_dir, "**", "class-timings.json"), recursive=True):
        for cls, sec in json.load(open(f, encoding="utf-8")).items():
            if isinstance(sec, (int, float)) and sec > 0:
                seen[cls] = seen.get(cls, 0.0) + float(sec)
    for f in glob.glob(os.path.join(xml_dir, "**", "TEST-*.xml"), recursive=True):
        src = open(f, encoding="utf-8", errors="replace").read()
        m = re.search(r'<testsuite[^>]*time="([\d.]+)"', src)
        if not m:
            continue
        total = float(m.group(1))
        for cls in re.findall(r'classname="([\w.]+)"', src):
            seen[cls] = seen.get(cls, 0.0) + total  # distributed; close enough
    for cls, t in seen.items():
        timings[cls] = round(t, 1)
    p = os.path.join(os.path.dirname(__file__), "ui-timings.json")
    with open(p, "w", encoding="utf-8") as f:
        json.dump(timings, f, indent=2, sort_keys=True)
    print(f"merged {len(seen)} class timings -> {p}")


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    sp = sub.add_parser("split")
    sp.add_argument("app", choices=["rider", "driver"])
    sp.add_argument("--lanes", type=int, required=True)
    sp.add_argument("--emit", default="ci", choices=["ci", "text"])
    mp = sub.add_parser("merge")
    mp.add_argument("--xml-dir", required=True)
    args = ap.parse_args()

    if args.cmd == "merge":
        merge_xml(args.xml_dir)
        return

    r = split(args.app, args.lanes)
    if r is None:
        sys.exit(1)
    lanes, loads = r
    for i, (lane, load) in enumerate(zip(lanes, loads)):
        print(f"# lane {i}: {load/60:.1f} min est -> {', '.join(lane)}", file=sys.stderr)
    if args.emit == "ci":
        emit_ci(lanes)
    else:
        for lane in lanes:
            print(",".join(lane))


if __name__ == "__main__":
    main()
