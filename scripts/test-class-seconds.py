#!/usr/bin/env python3
"""Write tests/<module>/test-class-seconds.txt from a checkout's last full test run.

Usage: scripts/test-class-seconds.py [checkout]   (default: this checkout)

Run it after a green full gate. The file only balances the test forks (buildSrc
BalancedTestForks), so an old one costs minutes and never a test. A nested class's
time (Outer$Inner) counts toward its top-level class, the unit the forks are dealt.
Both modules are read before either file is written.
"""
import collections
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

here = Path(__file__).resolve().parent.parent
source = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else here
texts = {}
for module in ("tests/integration-tests", "tests/browser-tests"):
    reports = sorted((source / module / "build/test-results/test").glob("TEST-*.xml"))
    if not reports:
        sys.exit(f"{module}: no test results under {source}")
    seconds = collections.Counter()
    for report in reports:
        suite = ET.parse(report).getroot()
        seconds[suite.get("name").split("$", 1)[0]] += float(suite.get("time"))
    rows = sorted((-round(total), name) for name, total in seconds.items())
    text = "# Seconds per test class on the workstation; hints for the test forks. Written by scripts/test-class-seconds.py.\n"
    texts[module] = (text + "".join(f"{-total} {name}\n" for total, name in rows), len(rows), -sum(t for t, _ in rows))
for module, (text, count, total) in texts.items():
    (here / module / "test-class-seconds.txt").write_text(text)
    print(f"{module}: {count} classes, {total} s")
