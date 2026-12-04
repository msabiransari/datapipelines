#!/usr/bin/env python3
"""Report checksum coordinates absent from tracked lockfiles; never gate a build.

Run with python3 -I scripts/verification-metadata-unlocked.py from any directory.
Unlocked compiler configurations, profile drivers and platform POMs can legitimately
appear here. Absence from a lockfile is a review hint, not proof of staleness.
"""

from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path
import re
import subprocess
import sys
import xml.etree.ElementTree as ET


@dataclass(frozen=True, order=True)
class Coordinate:
    """A component identity shared by Gradle XML and dependency locks."""

    group: str
    name: str
    version: str

    def __str__(self) -> str:
        return f"{self.group}:{self.name}:{self.version}"


def read_components(path: Path) -> set[Coordinate]:
    """Read components independently of the XML namespace prefix."""
    root = ET.parse(path).getroot()
    return {
        Coordinate(node.attrib["group"], node.attrib["name"], node.attrib["version"])
        for node in root.findall("{*}components/{*}component")
    }


def read_locks(root: Path) -> tuple[set[Coordinate], int]:
    """Read every tracked Gradle lockfile, excluding generated and lane copies."""
    tracked = subprocess.run(
        ["git", "-C", str(root), "ls-files", "-z"],
        check=True,
        capture_output=True,
    ).stdout.decode().split("\0")
    paths = sorted(
        root / name
        for name in tracked
        if Path(name).name in {"gradle.lockfile", "settings-gradle.lockfile"}
    )
    coordinates: set[Coordinate] = set()
    for path in paths:
        for line in path.read_text(encoding="utf-8").splitlines():
            match = re.fullmatch(r"([^:#=\s]+):([^:=\s]+):([^=\s]+)=.*", line)
            if match:
                coordinates.add(Coordinate(*match.groups()))
    return coordinates, len(paths)


def report(root: Path) -> None:
    """Print the complete inventory and two overlapping review subsets."""
    components = read_components(root / "gradle/verification-metadata.xml")
    locked, count = read_locks(root)
    unmatched = components - locked
    by_group: dict[str, list[Coordinate]] = defaultdict(list)
    versions: dict[tuple[str, str], set[str]] = defaultdict(set)
    for coordinate in locked:
        versions[coordinate.group, coordinate.name].add(coordinate.version)
    for coordinate in sorted(unmatched):
        by_group[coordinate.group].append(coordinate)

    print(
        f"Metadata components: {len(components)}; tracked lockfiles: {count}; "
        f"unique locked coordinates: {len(locked)}"
    )
    print("(a) Components absent from every lockfile (grouped by group)")
    for group, members in sorted(by_group.items()):
        print(f"  {group} ({len(members)})")
        for coordinate in members:
            print(f"    {coordinate}")
    print(f"Total (a): {len(unmatched)}")

    rc = sorted(
        coordinate for coordinate in components
        if coordinate.group == "org.jetbrains.kotlin"
        and coordinate.version in {"2.4.20-RC", "2.4.20-RC3"}
    )
    print("\n(b) Kotlin 2.4.20-RC / 2.4.20-RC3 subset")
    for coordinate in rc:
        print(f"  {coordinate}")
    print(f"Total (b): {len(rc)}")

    superseded = sorted(
        coordinate for coordinate in unmatched
        if versions[coordinate.group, coordinate.name]
    )
    print("\n(c) Unmatched coordinates whose group:name is locked at another version")
    for coordinate in superseded:
        alternatives = ", ".join(sorted(versions[coordinate.group, coordinate.name]))
        print(f"  {coordinate} (locked: {alternatives})")
    print(f"Total (c): {len(superseded)}")
    print("\nReport only: unlocked configurations can legitimately need these entries.")


def main() -> int:
    """Always exit zero; label inventory errors so they cannot look like no matches."""
    try:
        report(Path(__file__).resolve().parents[1])
    except (OSError, ValueError, KeyError, ET.ParseError, subprocess.SubprocessError) as error:
        print(f"REPORT INCOMPLETE: {error}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
