#!/usr/bin/env python3
"""salvage-partial-junit-xml.py — publish canonical or salvaged incremental JUnit XML for an integration shard (#1308).

Usage:
    python3 scripts/salvage-partial-junit-xml.py \\
        <canonical-test-dir> <checkpoint-dir> <published-out-dir> <build-outcome>

Selects at most one JUnit XML report per test class into one flat directory
`<published-out-dir>/TEST-<cls>.xml`, using strict precedence:
  1. Valid canonical `<canonical-test-dir>/TEST-<cls>.xml` (byte-identical copy).
  2. Valid `<checkpoint-dir>/COMPLETED-<cls>.xml` (wins over any lingering `PARTIAL-<cls>.xml`).
  3. Valid `<checkpoint-dir>/PARTIAL-<cls>.xml` (preserves all completed `<testcase>` elements and
     appends one synthetic interruption `<error>` testcase, incrementing `tests` and `errors` by 1).
  4. Unrecoverable corrupt XML across all present sources for `<cls>` (synthesizes a 1-error report
     naming every parse error).

Outcome and exit-status contract:
  - `BUILD_OUTCOME == "success"` with zero recovery events (>= 1 intact canonical report):
      publishes byte-identical canonical reports, writes no sentinel, exits 0.
  - `BUILD_OUTCOME == "success"` with any recovery event (missing/corrupt canonical XML or empty
    results): publishes recovered evidence, writes `TEST-_InterruptedIntegrationShard.xml`
    (`errors="1"`), emits a GitHub Actions `::error`, and exits 1 so the shard fails visibly.
  - `BUILD_OUTCOME != "success"` with zero recovery events and total published `failures + errors >= 1`:
      ordinary failing test run where Gradle wrote intact canonical XML; publishes canonical XML
      unmodified with no sentinel and exits 0 (the failed build step already fails the shard).
  - `BUILD_OUTCOME != "success"` with any recovery event OR total published `failures + errors == 0`:
      timeout, cancellation, corrupt XML, or inter-class interruption; unconditionally writes
      `TEST-_InterruptedIntegrationShard.xml` (`errors="1"`) and exits 0.
"""

from __future__ import annotations

import shutil
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

SENTINEL_CLASS = "_InterruptedIntegrationShard"
SENTINEL_FILENAME = f"TEST-{SENTINEL_CLASS}.xml"
REQUIRED_INT_ATTRS = ("tests", "failures", "errors", "skipped")


def escape_gha(text: str) -> str:
    return text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def sanitize_xml_text(raw: str) -> str:
    """Replace characters illegal in XML 1.0 with '?' so synthetic suites are always well-formed."""
    out: list[str] = []
    for ch in raw:
        cp = ord(ch)
        if (
            cp in (0x09, 0x0A, 0x0D)
            or 0x20 <= cp <= 0xD7FF
            or 0xE000 <= cp <= 0xFFFD
            or 0x10000 <= cp <= 0x10FFFF
        ):
            out.append(ch)
        else:
            out.append("?")
    return "".join(out)


def parse_valid_suite(path: Path) -> tuple[ET.ElementTree | None, ET.Element | str | None]:
    """Parse a JUnit XML `<testsuite>` file.

    Returns:
      - `(tree, root)` iff `path` exists, parses cleanly, has root tag `testsuite`, and carries
        non-negative integer `tests`, `failures`, `errors`, and `skipped` attributes.
      - `(None, parse_error_str)` if `path` exists on disk but is truncated, corrupt, or invalid.
      - `(None, None)` if `path` does not exist.
    """
    if not path.is_file():
        return None, None
    try:
        tree = ET.parse(path)
        root = tree.getroot()
    except (ET.ParseError, OSError, LookupError, ValueError, RecursionError) as err:
        # LookupError: unknown declared encoding; ValueError: codec decode failure; RecursionError:
        # pathological nesting. One unreadable source must not cost the other classes their reports.
        return None, f"{type(err).__name__}: {err}"
    if root.tag != "testsuite":
        return None, f"unexpected root tag <{root.tag}> (expected <testsuite>)"
    for attr in REQUIRED_INT_ATTRS:
        raw = root.get(attr)
        if raw is None:
            return None, f"missing required attribute '{attr}'"
        try:
            value = int(raw)
        except ValueError:
            return None, f"non-integer attribute {attr}={raw!r}"
        if value < 0:
            return None, f"negative attribute {attr}={value}"
    return tree, root


def discover_candidate_classes(canonical_dir: Path, checkpoint_dir: Path) -> list[str]:
    candidates: set[str] = set()
    if canonical_dir.is_dir():
        for entry in canonical_dir.iterdir():
            if entry.is_file() and entry.name.startswith("TEST-") and entry.name.endswith(".xml"):
                cls = entry.name[len("TEST-") : -len(".xml")]
                if cls and cls != SENTINEL_CLASS:
                    candidates.add(cls)
    if checkpoint_dir.is_dir():
        for entry in checkpoint_dir.iterdir():
            if not entry.is_file() or not entry.name.endswith(".xml"):
                continue
            if entry.name.startswith("COMPLETED-"):
                cls = entry.name[len("COMPLETED-") : -len(".xml")]
                if cls and cls != SENTINEL_CLASS:
                    candidates.add(cls)
            elif entry.name.startswith("PARTIAL-"):
                cls = entry.name[len("PARTIAL-") : -len(".xml")]
                if cls and cls != SENTINEL_CLASS:
                    candidates.add(cls)
    return sorted(candidates)


def write_synthetic_error_suite(
    dest_path: Path,
    suite_name: str,
    case_name: str,
    message: str,
    detail: str,
    error_type: str = "ShardInterruptedError",
) -> None:
    safe_suite_name = sanitize_xml_text(suite_name)
    safe_case_name = sanitize_xml_text(case_name)
    safe_message = sanitize_xml_text(message)
    safe_detail = sanitize_xml_text(detail)
    safe_error_type = sanitize_xml_text(error_type)
    suite = ET.Element(
        "testsuite",
        {
            "name": safe_suite_name,
            "tests": "1",
            "skipped": "0",
            "failures": "0",
            "errors": "1",
            "time": "0.0",
        },
    )
    testcase = ET.SubElement(
        suite,
        "testcase",
        {
            "classname": safe_suite_name,
            "name": safe_case_name,
            "time": "0.0",
        },
    )
    error = ET.SubElement(
        testcase,
        "error",
        {
            "message": safe_message,
            "type": safe_error_type,
        },
    )
    error.text = safe_detail
    tree = ET.ElementTree(suite)
    ET.indent(tree, space="  ")
    tree.write(dest_path, encoding="utf-8", xml_declaration=True)


def publish_class(
    cls: str,
    canonical_dir: Path,
    checkpoint_dir: Path,
    published_dir: Path,
    build_outcome: str,
    recovery_events: list[str],
) -> tuple[int, int]:
    """Publish exactly one `TEST-<cls>.xml` into `published_dir`. Returns `(failures, errors)`."""
    canonical_path = canonical_dir / f"TEST-{cls}.xml"
    completed_path = checkpoint_dir / f"COMPLETED-{cls}.xml"
    partial_path = checkpoint_dir / f"PARTIAL-{cls}.xml"
    dest_path = published_dir / f"TEST-{cls}.xml"
    parse_errors: list[str] = []

    # Precedence 1: valid canonical XML -> byte-identical copy.
    tree, root_or_err = parse_valid_suite(canonical_path)
    if tree is not None and isinstance(root_or_err, ET.Element):
        try:
            shutil.copyfile(canonical_path, dest_path)
        except OSError as err:
            dest_path.unlink(missing_ok=True)
            recovery_events.append(f"unreadable canonical TEST-{cls}.xml: {type(err).__name__}: {err}")
            parse_errors.append(f"canonical TEST-{cls}.xml: {type(err).__name__}: {err}")
        else:
            return int(root_or_err.get("failures", "0")), int(root_or_err.get("errors", "0"))
    elif isinstance(root_or_err, str):
        recovery_events.append(f"corrupt canonical TEST-{cls}.xml: {root_or_err}")
        parse_errors.append(f"canonical TEST-{cls}.xml: {root_or_err}")

    # Precedence 2: valid COMPLETED checkpoint (wins over any lingering PARTIAL checkpoint).
    tree, root_or_err = parse_valid_suite(completed_path)
    if tree is not None and isinstance(root_or_err, ET.Element):
        try:
            shutil.copyfile(completed_path, dest_path)
        except OSError as err:
            dest_path.unlink(missing_ok=True)
            parse_errors.append(f"COMPLETED-{cls}.xml: {type(err).__name__}: {err}")
        else:
            recovery_events.append(f"recovered completed checkpoint for {cls}")
            return int(root_or_err.get("failures", "0")), int(root_or_err.get("errors", "0"))
    elif isinstance(root_or_err, str):
        parse_errors.append(f"COMPLETED-{cls}.xml: {root_or_err}")

    # Precedence 3: valid PARTIAL checkpoint -> preserve completed testcases and append interruption error.
    tree, root_or_err = parse_valid_suite(partial_path)
    if tree is not None and isinstance(root_or_err, ET.Element):
        try:
            root = root_or_err
            tests_count = int(root.get("tests", "0")) + 1
            failures_count = int(root.get("failures", "0"))
            errors_count = int(root.get("errors", "0")) + 1
            root.set("tests", str(tests_count))
            root.set("errors", str(errors_count))
            interrupted_case = ET.SubElement(
                root,
                "testcase",
                {
                    "classname": cls,
                    "name": "[interrupted before suite completion]",
                    "time": "0.0",
                },
            )
            ET.SubElement(
                interrupted_case,
                "error",
                {
                    "message": f"Shard step interrupted before test class completed (outcome={build_outcome})",
                    "type": "ShardInterruptedError",
                },
            )
            ET.indent(tree, space="  ")
            xml_bytes = ET.tostring(root, encoding="utf-8", xml_declaration=True)
            dest_path.write_bytes(xml_bytes)
        except (ET.ParseError, OSError, LookupError, ValueError, RecursionError) as err:
            dest_path.unlink(missing_ok=True)
            parse_errors.append(f"PARTIAL-{cls}.xml: {type(err).__name__}: {err}")
        else:
            recovery_events.append(f"recovered partial checkpoint for {cls}")
            return failures_count, errors_count
    elif isinstance(root_or_err, str):
        parse_errors.append(f"PARTIAL-{cls}.xml: {root_or_err}")

    # Precedence 4: every present XML source for this class was corrupt/unreadable.
    detail = "; ".join(parse_errors) if parse_errors else f"no readable XML source for {cls}"
    write_synthetic_error_suite(
        dest_path=dest_path,
        suite_name=cls,
        case_name="[unreadable JUnit XML]",
        message=f"All JUnit XML sources for {cls} were corrupt/unreadable: {detail}",
        detail=detail,
        error_type="CorruptJUnitXmlError",
    )
    recovery_events.append(f"unrecoverable corrupt XML for {cls}: {detail}")
    return 0, 1


def salvage(
    canonical_dir: Path,
    checkpoint_dir: Path,
    published_dir: Path,
    build_outcome: str,
) -> int:
    if published_dir.exists():
        shutil.rmtree(published_dir)
    published_dir.mkdir(parents=True, exist_ok=True)

    candidates = discover_candidate_classes(canonical_dir, checkpoint_dir)
    recovery_events: list[str] = []
    if not candidates:
        recovery_events.append(
            f"no canonical or checkpoint JUnit XML found (canonical={canonical_dir}, checkpoints={checkpoint_dir})"
        )

    total_failures = 0
    total_errors = 0
    for cls in candidates:
        failures, errors = publish_class(
            cls=cls,
            canonical_dir=canonical_dir,
            checkpoint_dir=checkpoint_dir,
            published_dir=published_dir,
            build_outcome=build_outcome,
            recovery_events=recovery_events,
        )
        total_failures += failures
        total_errors += errors

    if build_outcome == "success":
        if not recovery_events:
            return 0
        summary = f"BUILD_OUTCOME=success required XML recovery ({len(recovery_events)} event(s)): " + "; ".join(
            recovery_events
        )
        write_synthetic_error_suite(
            dest_path=published_dir / SENTINEL_FILENAME,
            suite_name=SENTINEL_CLASS,
            case_name="shard XML recovery on success outcome",
            message=summary,
            detail="\n".join([f"BUILD_OUTCOME={build_outcome}", *recovery_events]),
        )
        print(f"::error title=integration shard publisher::{escape_gha(summary)}")
        return 1

    if not recovery_events and (total_failures + total_errors) >= 1:
        return 0

    if recovery_events:
        reason = f"BUILD_OUTCOME={build_outcome} with {len(recovery_events)} recovery event(s): " + "; ".join(
            recovery_events
        )
        detail_lines = [f"BUILD_OUTCOME={build_outcome}", *recovery_events]
    else:
        reason = (
            f"BUILD_OUTCOME={build_outcome} with zero failures/errors in published XML "
            "(inter-class interruption or non-test failure)"
        )
        detail_lines = [reason]

    write_synthetic_error_suite(
        dest_path=published_dir / SENTINEL_FILENAME,
        suite_name=SENTINEL_CLASS,
        case_name="shard interruption or incomplete run",
        message=reason,
        detail="\n".join(detail_lines),
    )
    return 0


def main(argv: list[str]) -> int:
    if len(argv) != 5:
        print(
            "usage: salvage-partial-junit-xml.py "
            "<canonical-test-dir> <checkpoint-dir> <published-out-dir> <build-outcome>",
            file=sys.stderr,
        )
        return 2
    return salvage(
        canonical_dir=Path(argv[1]),
        checkpoint_dir=Path(argv[2]),
        published_dir=Path(argv[3]),
        build_outcome=argv[4],
    )


if __name__ == "__main__":
    sys.exit(main(sys.argv))
