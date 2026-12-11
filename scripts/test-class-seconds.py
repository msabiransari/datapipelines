#!/usr/bin/env python3
"""Write tests/<module>/test-class-seconds.txt from a checkout's last full test run.

Usage: scripts/test-class-seconds.py [checkout]   (default: this checkout)

Run it after a green full gate. The file only balances the test forks (buildSrc
BalancedTestForks), so an old one costs minutes and never a test.
"""
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

here = Path(__file__).resolve().parent.parent
source = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else here
for module in ("tests/integration-tests", "tests/browser-tests"):
    reports = sorted((source / module / "build/test-results/test").glob("TEST-*.xml"))
    if not reports:
        sys.exit(f"{module}: no test results under {source}")
    suites = [ET.parse(report).getroot() for report in reports]
    rows = sorted((-round(float(s.get("time"))), s.get("name")) for s in suites)
    text = "# Seconds per test class on the workstation; hints for the test forks. Written by scripts/test-class-seconds.py.\n"
    text += "".join(f"{-seconds} {name}\n" for seconds, name in rows)
    (here / module / "test-class-seconds.txt").write_text(text)
    print(f"{module}: {len(rows)} classes, {-sum(s for s, _ in rows)} s")
