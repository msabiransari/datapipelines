#!/usr/bin/env python3
"""Self-test suite for scripts/salvage-partial-junit-xml.py (#1308)."""

from __future__ import annotations

import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPT = ROOT / "scripts" / "salvage-partial-junit-xml.py"
SENTINEL = "TEST-_InterruptedIntegrationShard.xml"


def make_suite_xml(
    cls: str,
    cases: list[tuple[str, str]],
    *,
    partial: bool = False,
) -> str:
    """Create a valid JUnit XML string. Each case is `(name, outcome)` with outcome in ok|fail|error|skip."""
    failures = sum(1 for _, o in cases if o == "fail")
    errors = sum(1 for _, o in cases if o == "error")
    skipped = sum(1 for _, o in cases if o == "skip")
    partial_attr = ' partial="true"' if partial else ""
    lines = [
        '<?xml version="1.0" encoding="UTF-8"?>',
        (
            f'<testsuite name="{cls}" tests="{len(cases)}" skipped="{skipped}" '
            f'failures="{failures}" errors="{errors}" time="1.000"{partial_attr}>'
        ),
    ]
    for name, outcome in cases:
        if outcome == "ok":
            lines.append(f'  <testcase name="{name}" classname="{cls}" time="0.250"/>')
        elif outcome == "fail":
            lines.append(
                f'  <testcase name="{name}" classname="{cls}" time="0.250">'
                f'<failure message="boom" type="AssertionError">trace</failure></testcase>'
            )
        elif outcome == "error":
            lines.append(
                f'  <testcase name="{name}" classname="{cls}" time="0.250">'
                f'<error message="crash" type="RuntimeException">trace</error></testcase>'
            )
        elif outcome == "skip":
            lines.append(f'  <testcase name="{name}" classname="{cls}" time="0.000"><skipped/></testcase>')
        else:
            raise ValueError(f"unknown outcome {outcome}")
    lines.append("</testsuite>\n")
    return "\n".join(lines)


def run_salvage(
    canonical_dir: Path,
    checkpoint_dir: Path,
    published_dir: Path,
    outcome: str,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(SCRIPT), str(canonical_dir), str(checkpoint_dir), str(published_dir), outcome],
        capture_output=True,
        text=True,
        check=False,
    )


class SalvagePartialJunitXmlTest(unittest.TestCase):
    def test_1_success_with_intact_canonical_xml_is_byte_identical_no_sentinel_exit_0(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            canonical = base / "canonical"
            checkpoints = base / "checkpoints"
            published = base / "published"
            canonical.mkdir()
            checkpoints.mkdir()

            raw_bytes = make_suite_xml("co.x.AlphaTest", [("a()", "ok"), ("b()", "ok")]).encode("utf-8")
            (canonical / "TEST-co.x.AlphaTest.xml").write_bytes(raw_bytes)
            (checkpoints / "COMPLETED-co.x.AlphaTest.xml").write_text(
                make_suite_xml("co.x.AlphaTest", [("a()", "ok")]), encoding="utf-8"
            )

            proc = run_salvage(canonical, checkpoints, published, "success")
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            files = sorted(p.name for p in published.iterdir())
            self.assertEqual(files, ["TEST-co.x.AlphaTest.xml"])
            self.assertEqual((published / "TEST-co.x.AlphaTest.xml").read_bytes(), raw_bytes)
            self.assertFalse((published / SENTINEL).exists())

    def test_2_success_with_truncated_canonical_and_valid_completed_recovers_and_exits_1(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            canonical = base / "canonical"
            checkpoints = base / "checkpoints"
            published = base / "published"
            canonical.mkdir()
            checkpoints.mkdir()

            (canonical / "TEST-co.x.ATest.xml").write_text("<testsuite name='co.x.ATest' tests='2'><testca", encoding="utf-8")
            completed_xml = make_suite_xml("co.x.ATest", [("one()", "ok"), ("two()", "ok")])
            (checkpoints / "COMPLETED-co.x.ATest.xml").write_text(completed_xml, encoding="utf-8")

            proc = run_salvage(canonical, checkpoints, published, "success")
            self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
            self.assertIn("::error", proc.stdout)
            files = sorted(p.name for p in published.iterdir())
            self.assertEqual(files, [SENTINEL, "TEST-co.x.ATest.xml"])

            recovered = ET.parse(published / "TEST-co.x.ATest.xml").getroot()
            self.assertEqual(recovered.get("tests"), "2")
            self.assertEqual(recovered.get("errors"), "0")
            self.assertEqual(len(recovered.findall("testcase")), 2)

            sentinel = ET.parse(published / SENTINEL).getroot()
            self.assertEqual(sentinel.get("tests"), "1")
            self.assertEqual(sentinel.get("errors"), "1")
            err = sentinel.find(".//error")
            self.assertIsNotNone(err)
            assert err is not None
            self.assertIn("BUILD_OUTCOME=success", err.get("message", ""))
            self.assertIn("co.x.ATest", err.get("message", ""))

    def test_3_simultaneous_completed_and_lingering_partial_selects_completed_once(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            canonical = base / "canonical"
            checkpoints = base / "checkpoints"
            published = base / "published"
            canonical.mkdir()
            checkpoints.mkdir()

            (checkpoints / "COMPLETED-co.x.BTest.xml").write_text(
                make_suite_xml("co.x.BTest", [("c1()", "ok"), ("c2()", "ok"), ("c3()", "ok")]),
                encoding="utf-8",
            )
            (checkpoints / "PARTIAL-co.x.BTest.xml").write_text(
                make_suite_xml("co.x.BTest", [("c1()", "ok"), ("c2()", "ok")], partial=True),
                encoding="utf-8",
            )

            proc = run_salvage(canonical, checkpoints, published, "cancelled")
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            files = sorted(p.name for p in published.iterdir())
            self.assertEqual(files, [SENTINEL, "TEST-co.x.BTest.xml"])

            root = ET.parse(published / "TEST-co.x.BTest.xml").getroot()
            self.assertEqual(root.get("tests"), "3")
            self.assertEqual(root.get("errors"), "0")
            self.assertIsNone(root.get("partial"))
            names = [tc.get("name") for tc in root.findall("testcase")]
            self.assertEqual(names, ["c1()", "c2()", "c3()"])

    def test_4_partial_checkpoint_on_cancelled_publishes_n_plus_1_and_sentinel(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            canonical = base / "canonical"
            checkpoints = base / "checkpoints"
            published = base / "published"
            canonical.mkdir()
            checkpoints.mkdir()

            (checkpoints / "PARTIAL-co.x.CTest.xml").write_text(
                make_suite_xml("co.x.CTest", [("p1()", "ok"), ("p2()", "ok"), ("p3()", "ok")], partial=True),
                encoding="utf-8",
            )

            proc = run_salvage(canonical, checkpoints, published, "cancelled")
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            files = sorted(p.name for p in published.iterdir())
            self.assertEqual(files, [SENTINEL, "TEST-co.x.CTest.xml"])

            c_root = ET.parse(published / "TEST-co.x.CTest.xml").getroot()
            s_root = ET.parse(published / SENTINEL).getroot()
            self.assertEqual(c_root.get("tests"), "4")
            self.assertEqual(c_root.get("errors"), "1")
            self.assertEqual(c_root.get("failures"), "0")
            self.assertEqual(s_root.get("tests"), "1")
            self.assertEqual(s_root.get("errors"), "1")
            self.assertEqual(int(c_root.get("tests", "0")) + int(s_root.get("tests", "0")), 5)
            self.assertEqual(int(c_root.get("errors", "0")) + int(s_root.get("errors", "0")), 2)

            case_names = [tc.get("name") for tc in c_root.findall("testcase")]
            self.assertEqual(case_names, ["p1()", "p2()", "p3()", "[interrupted before suite completion]"])

    def test_5_ordinary_failing_test_publishes_canonical_without_sentinel_exit_0(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            canonical = base / "canonical"
            checkpoints = base / "checkpoints"
            published = base / "published"
            canonical.mkdir()
            checkpoints.mkdir()

            raw_bytes = make_suite_xml("co.x.DTest", [("ok()", "ok"), ("bad()", "fail")]).encode("utf-8")
            (canonical / "TEST-co.x.DTest.xml").write_bytes(raw_bytes)

            proc = run_salvage(canonical, checkpoints, published, "failure")
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            files = sorted(p.name for p in published.iterdir())
            self.assertEqual(files, ["TEST-co.x.DTest.xml"])
            self.assertEqual((published / "TEST-co.x.DTest.xml").read_bytes(), raw_bytes)
            self.assertFalse((published / SENTINEL).exists())

    def test_6_cancellation_between_classes_publishes_completed_and_sentinel_exit_0(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            canonical = base / "canonical"
            checkpoints = base / "checkpoints"
            published = base / "published"
            canonical.mkdir()
            checkpoints.mkdir()

            (checkpoints / "COMPLETED-co.x.ATest.xml").write_text(
                make_suite_xml("co.x.ATest", [("done()", "ok")]),
                encoding="utf-8",
            )

            proc = run_salvage(canonical, checkpoints, published, "cancelled")
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            files = sorted(p.name for p in published.iterdir())
            self.assertEqual(files, [SENTINEL, "TEST-co.x.ATest.xml"])

            a_root = ET.parse(published / "TEST-co.x.ATest.xml").getroot()
            s_root = ET.parse(published / SENTINEL).getroot()
            self.assertEqual(a_root.get("tests"), "1")
            self.assertEqual(a_root.get("errors"), "0")
            self.assertEqual(s_root.get("tests"), "1")
            self.assertEqual(s_root.get("errors"), "1")

    def test_7_all_corrupt_sources_yield_synthetic_error_report(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            canonical = base / "canonical"
            checkpoints = base / "checkpoints"
            published = base / "published"
            canonical.mkdir()
            checkpoints.mkdir()

            (canonical / "TEST-co.x.BrokenTest.xml").write_text("<testsuite broken", encoding="utf-8")
            (checkpoints / "PARTIAL-co.x.BrokenTest.xml").write_text("not xml at all", encoding="utf-8")

            proc = run_salvage(canonical, checkpoints, published, "failure")
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            files = sorted(p.name for p in published.iterdir())
            self.assertEqual(files, [SENTINEL, "TEST-co.x.BrokenTest.xml"])
            broken_root = ET.parse(published / "TEST-co.x.BrokenTest.xml").getroot()
            self.assertEqual(broken_root.get("tests"), "1")
            self.assertEqual(broken_root.get("errors"), "1")


if __name__ == "__main__":
    unittest.main(verbosity=2)
