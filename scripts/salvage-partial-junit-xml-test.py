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
RECOUNT = ROOT / "scripts" / "test-recount.sh"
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


def run_recount(*roots: Path) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["bash", str(RECOUNT), *(str(root) for root in roots)],
        capture_output=True,
        text=True,
        check=False,
    )


def publish_leg(base: Path, leg: str, cls: str, outcome: str) -> tuple[Path, subprocess.CompletedProcess[str]]:
    """Publish one leg holding one passing case: canonical on `success`, a COMPLETED checkpoint otherwise."""
    canonical = base / leg / "canonical"
    checkpoints = base / leg / "checkpoints"
    published = base / leg / "published"
    canonical.mkdir(parents=True)
    checkpoints.mkdir()
    source = canonical / f"TEST-{cls}.xml" if outcome == "success" else checkpoints / f"COMPLETED-{cls}.xml"
    source.write_text(make_suite_xml(cls, [("done()", "ok")]), encoding="utf-8")
    return published, run_salvage(canonical, checkpoints, published, outcome)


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

    def test_8_unknown_xml_encoding_in_canonical_recovers_completed_checkpoint_and_keeps_other_classes(self) -> None:
        for outcome, expected_exit in (("cancelled", 0), ("success", 1)):
            with self.subTest(outcome=outcome), tempfile.TemporaryDirectory() as tmp:
                base = Path(tmp)
                canonical = base / "canonical"
                checkpoints = base / "checkpoints"
                published = base / "published"
                canonical.mkdir()
                checkpoints.mkdir()

                (canonical / "TEST-co.x.ATest.xml").write_bytes(
                    b'<?xml version="1.0" encoding="x-no-such-encoding-1308"?>\n'
                    b'<testsuite name="co.x.ATest" tests="1" skipped="0" failures="0" errors="0">'
                    b'<testcase name="a()" classname="co.x.ATest" time="0.1"/></testsuite>\n'
                )
                (checkpoints / "COMPLETED-co.x.ATest.xml").write_text(
                    make_suite_xml("co.x.ATest", [("a()", "ok")]), encoding="utf-8"
                )
                intact_bytes = make_suite_xml("co.x.IntactTest", [("i1()", "ok"), ("i2()", "ok")]).encode("utf-8")
                (canonical / "TEST-co.x.IntactTest.xml").write_bytes(intact_bytes)

                proc = run_salvage(canonical, checkpoints, published, outcome)
                self.assertEqual(proc.returncode, expected_exit, proc.stdout + proc.stderr)
                self.assertEqual("::error" in proc.stdout, outcome == "success", proc.stdout)
                files = sorted(p.name for p in published.iterdir())
                self.assertEqual(files, [SENTINEL, "TEST-co.x.ATest.xml", "TEST-co.x.IntactTest.xml"])

                recovered = ET.parse(published / "TEST-co.x.ATest.xml").getroot()
                self.assertEqual(recovered.get("tests"), "1")
                self.assertEqual(recovered.get("errors"), "0")
                self.assertEqual([tc.get("name") for tc in recovered.findall("testcase")], ["a()"])

                self.assertEqual((published / "TEST-co.x.IntactTest.xml").read_bytes(), intact_bytes)
                intact = ET.parse(published / "TEST-co.x.IntactTest.xml").getroot()
                self.assertEqual(intact.get("tests"), "2")
                self.assertEqual(intact.get("errors"), "0")

                sentinel = ET.parse(published / SENTINEL).getroot()
                self.assertEqual(sentinel.get("tests"), "1")
                self.assertEqual(sentinel.get("errors"), "1")
                err = sentinel.find(".//error")
                self.assertIsNotNone(err)
                assert err is not None
                message = err.get("message", "")
                self.assertIn(f"BUILD_OUTCOME={outcome}", message)
                self.assertIn("LookupError", message)
                self.assertIn("co.x.ATest", message)

    def test_9_multi_interrupted_legs_recount_sums_sentinels_while_duplicate_real_class_exits_4(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            leg1, proc1 = publish_leg(base, "leg1", "co.x.Leg1Test", "cancelled")
            leg2, proc2 = publish_leg(base, "leg2", "co.x.Leg2Test", "cancelled")
            leg3, proc3 = publish_leg(base, "leg3", "co.x.Leg3Test", "success")
            for proc in (proc1, proc2, proc3):
                self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            self.assertTrue((leg1 / SENTINEL).is_file())
            self.assertTrue((leg2 / SENTINEL).is_file())
            self.assertFalse((leg3 / SENTINEL).exists())

            summed = run_recount(leg1, leg2, leg3)
            self.assertEqual(summed.returncode, 0, summed.stdout + summed.stderr)
            self.assertEqual(summed.stderr, "")
            self.assertEqual(summed.stdout.strip(), "files=5 tests=5 failures=0 errors=2 skipped=0 unreadable=0")

            # DEVELOPMENT.md §9.4: the gate, the browser legs and the integration legs in one recount.
            gate = base / "gate"
            gate_results = gate / "modules" / "web" / "build" / "test-results" / "test"
            gate_results.mkdir(parents=True)
            (gate_results / "TEST-co.x.WebTest.xml").write_text(
                make_suite_xml("co.x.WebTest", [("w1()", "ok"), ("w2()", "ok")]), encoding="utf-8"
            )
            browsers: list[Path] = []
            for i in (1, 2, 3):
                browser = base / f"browser-{i}"
                results = browser / "test-results" / "test"
                results.mkdir(parents=True)
                (results / f"TEST-co.x.B{i}Test.xml").write_text(
                    make_suite_xml(f"co.x.B{i}Test", [("b()", "ok")]), encoding="utf-8"
                )
                browsers.append(browser)
            whole_run = run_recount(gate, *browsers, leg1, leg2, leg3)
            self.assertEqual(whole_run.returncode, 0, whole_run.stdout + whole_run.stderr)
            self.assertEqual(whole_run.stdout.strip(), "files=9 tests=10 failures=0 errors=2 skipped=0 unreadable=0")

            # The sentinel-only root proves the sentinel itself collides, not a real class published beside it.
            sentinel_only = base / "sentinel-only"
            sentinel_only.mkdir()
            (sentinel_only / SENTINEL).write_bytes((leg1 / SENTINEL).read_bytes())
            for same_root in (leg1, sentinel_only):
                twice = run_recount(same_root, same_root)
                self.assertEqual(twice.returncode, 4, twice.stdout + twice.stderr)
                self.assertEqual(twice.stdout, "")
                self.assertIn(SENTINEL, twice.stderr)

            (leg2 / "TEST-co.x.Leg1Test.xml").write_bytes((leg1 / "TEST-co.x.Leg1Test.xml").read_bytes())
            duplicate = run_recount(leg1, leg2, leg3)
            self.assertEqual(duplicate.returncode, 4, duplicate.stdout + duplicate.stderr)
            self.assertEqual(duplicate.stdout, "")
            self.assertIn("TEST-co.x.Leg1Test.xml", duplicate.stderr)
            self.assertNotIn(SENTINEL, duplicate.stderr)

            green1, _ = publish_leg(base, "green1", "co.x.Leg1Test", "success")
            green2, _ = publish_leg(base, "green2", "co.x.Leg2Test", "success")
            green = run_recount(green1, green2, leg3)
            self.assertEqual(green.returncode, 0, green.stdout + green.stderr)
            self.assertEqual(green.stdout.strip(), "files=3 tests=3 failures=0 errors=0 skipped=0 unreadable=0")

    def test_10_recount_names_an_unknown_encoding_file_as_unreadable(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "TEST-co.x.ATest.xml").write_bytes(
                b'<?xml version="1.0" encoding="x-no-such-encoding-1308"?>\n<testsuite tests="1"/>\n'
            )
            (root / "TEST-co.x.BTest.xml").write_text(make_suite_xml("co.x.BTest", [("b()", "ok")]), encoding="utf-8")
            proc = run_recount(root)
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            lines = proc.stdout.splitlines()
            self.assertEqual(lines[0], "files=1 tests=1 failures=0 errors=0 skipped=0 unreadable=1")
            self.assertIn("TEST-co.x.ATest.xml", lines[1])

    def test_11_deeply_nested_unpublishable_partial_checkpoint_falls_back_per_class_and_keeps_intact_classes(
        self,
    ) -> None:
        for outcome, expected_exit in (("cancelled", 0), ("success", 1)):
            with self.subTest(outcome=outcome), tempfile.TemporaryDirectory() as tmp:
                base = Path(tmp)
                canonical = base / "canonical"
                checkpoints = base / "checkpoints"
                published = base / "published"
                canonical.mkdir()
                checkpoints.mkdir()

                (checkpoints / "PARTIAL-co.x.ATest.xml").write_text(
                    '<?xml version="1.0" encoding="UTF-8"?>\n'
                    '<testsuite name="co.x.ATest" tests="1" skipped="0" failures="0" errors="0" '
                    'time="0.100" partial="true">\n'
                    '  <testcase name="a()" classname="co.x.ATest" time="0.100"/>\n'
                    + ("<a>" * 1500)
                    + ("</a>" * 1500)
                    + "\n</testsuite>\n",
                    encoding="utf-8",
                )
                intact_bytes = make_suite_xml("co.x.BTest", [("b1()", "ok"), ("b2()", "ok")]).encode("utf-8")
                (canonical / "TEST-co.x.BTest.xml").write_bytes(intact_bytes)

                proc = run_salvage(canonical, checkpoints, published, outcome)
                self.assertEqual(proc.returncode, expected_exit, proc.stdout + proc.stderr)
                self.assertEqual("::error" in proc.stdout, outcome == "success", proc.stdout)
                files = sorted(p.name for p in published.iterdir())
                self.assertEqual(files, [SENTINEL, "TEST-co.x.ATest.xml", "TEST-co.x.BTest.xml"])

                recovered = ET.parse(published / "TEST-co.x.ATest.xml").getroot()
                self.assertEqual(recovered.get("tests"), "1")
                self.assertEqual(recovered.get("errors"), "1")
                self.assertEqual(recovered.get("failures"), "0")
                err = recovered.find(".//error")
                self.assertIsNotNone(err)
                assert err is not None
                self.assertEqual(err.get("type"), "CorruptJUnitXmlError")
                err_msg = err.get("message", "")
                self.assertIn("RecursionError", err_msg)
                self.assertIn("PARTIAL-co.x.ATest.xml", err_msg)

                self.assertEqual((published / "TEST-co.x.BTest.xml").read_bytes(), intact_bytes)

                sentinel = ET.parse(published / SENTINEL).getroot()
                self.assertEqual(sentinel.get("tests"), "1")
                self.assertEqual(sentinel.get("errors"), "1")
                sentinel_err = sentinel.find(".//error")
                self.assertIsNotNone(sentinel_err)
                assert sentinel_err is not None
                sentinel_msg = sentinel_err.get("message", "")
                self.assertIn(f"BUILD_OUTCOME={outcome}", sentinel_msg)
                self.assertIn("co.x.ATest", sentinel_msg)
                self.assertIn("RecursionError", sentinel_msg)

                recounted = run_recount(published)
                self.assertEqual(recounted.returncode, 0, recounted.stdout + recounted.stderr)
                self.assertEqual(recounted.stderr, "")
                self.assertEqual(
                    recounted.stdout.strip(),
                    "files=3 tests=4 failures=0 errors=2 skipped=0 unreadable=0",
                )


if __name__ == "__main__":
    unittest.main(verbosity=2)
