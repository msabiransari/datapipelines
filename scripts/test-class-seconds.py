#!/usr/bin/env python3
"""Write tests/<module>/test-class-seconds.txt from a checkout's last full test run.

Usage:
    scripts/test-class-seconds.py [checkout]
    scripts/test-class-seconds.py --module tests/integration-tests --xml-dir /path/to/xml

Run it after a green full gate. The file only balances the test forks (buildSrc
BalancedTestForks), so an old one costs minutes and never a test. A nested class's
time (Outer$Inner) counts toward its top-level class, the unit the forks are dealt.
In default no-flag mode both modules are read before either file is written.
"""
import argparse
import collections
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ALL_MODULES = ("tests/integration-tests", "tests/browser-tests")


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("checkout", nargs="?", help="Checkout root to read build/test-results/test from (default: this repo)")
    parser.add_argument("--module", choices=ALL_MODULES, help="Regenerate only this single module's test-class-seconds.txt")
    parser.add_argument("--xml-dir", type=Path, help="External archived directory of TEST-*.xml files (requires --module)")
    args = parser.parse_args()
    if args.xml_dir is not None and args.module is None:
        parser.error("--xml-dir requires --module")
    if args.xml_dir is not None and args.checkout is not None:
        parser.error("--xml-dir cannot be combined with a positional checkout")
    return args


def build_seconds_text(module: str, xml_dir: Path) -> tuple[str, int, int]:
    reports = sorted(xml_dir.glob("TEST-*.xml"))
    if not reports:
        sys.exit(f"{module}: no test results under {xml_dir}")
    seconds = collections.Counter()
    for report in reports:
        suite = ET.parse(report).getroot()
        seconds[suite.get("name").split("$", 1)[0]] += float(suite.get("time"))
    rows = sorted((-round(total), name) for name, total in seconds.items())
    text = "# Seconds per test class on the workstation; hints for the test forks. Written by scripts/test-class-seconds.py.\n"
    return text + "".join(f"{-total} {name}\n" for total, name in rows), len(rows), -sum(t for t, _ in rows)


def main() -> None:
    args = parse_args()
    here = Path(__file__).resolve().parent.parent
    source = Path(args.checkout).resolve() if args.checkout else here
    modules = (args.module,) if args.module else ALL_MODULES
    texts = {}
    for module in modules:
        xml_dir = args.xml_dir.resolve() if args.xml_dir is not None else source / module / "build/test-results/test"
        texts[module] = build_seconds_text(module, xml_dir)
    for module, (text, count, total) in texts.items():
        (here / module / "test-class-seconds.txt").write_text(text)
        print(f"{module}: {count} classes, {total} s")


if __name__ == "__main__":
    main()
