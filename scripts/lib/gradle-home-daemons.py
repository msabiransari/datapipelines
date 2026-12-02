#!/usr/bin/env python3
"""Stop the Gradle and Kotlin daemons that run from directories, then confirm nothing does.

    python3 -I scripts/lib/gradle-home-daemons.py <root/> [<root/> ...]
    python3 -I scripts/lib/gradle-home-daemons.py --self-test     synthetic records; signals nothing

Called by scripts/verification-metadata-cold.sh before it removes a cold Gradle home or a TestKit
cache (DEVELOPMENT.md §6.3, #695). Each root is absolute and ends in `/`, so `.../replay1/` never
matches `.../replay10/`. Never `./gradlew --stop`: that stops the daemons of every checkout.

A process RUNS FROM a root when it has the caller's uid, its executable's base name is `java`,
and the argument after its first `-cp`, `-classpath` or `--class-path` (or the value of
`--class-path=`) has a `:`-separated entry that starts with the root (or is the root itself).
It is an OWNED DAEMON when, in addition, EVERY entry of that classpath is under one and the
same root AND an argument after the classpath IS a daemon main class. A path that only appears
in another argument (`-D...`, `-javaagent:...`) is not ownership: such a process is not ours.

Only an owned daemon is signalled: a pidfd is opened, uid and command line are read AGAIN (changed
or gone = it exited; never signalled), then SIGTERM through the pidfd, up to 60 s, then SIGKILL,
up to 10 s. A signal that cannot be sent counts that process as alive. A process that runs from a
root and is no owned daemon is printed `left alone` and never signalled. Then the helper scans
again, for at most 30 s, until nothing runs from any root (a stopped daemon's workers exit late).

Exit 0: no process of this user runs from any of the roots. 1: something still does (each PID
named, with why). 2: bad arguments; nothing was scanned. --self-test exits 0 green, 1 red.
"""

from __future__ import annotations

import os
import select
import signal
import sys
import time
from collections.abc import Callable, Sequence
from dataclasses import dataclass, field
from pathlib import Path

DAEMON_MAIN_CLASSES = frozenset({
    "org.gradle.launcher.daemon.bootstrap.GradleDaemon",
    "org.jetbrains.kotlin.daemon.KotlinCompileDaemon",
})
CLASSPATH_FLAGS = ("-cp", "-classpath", "--class-path")
TERM_WAIT_SECONDS = 60.0
KILL_WAIT_SECONDS = 10.0
SETTLE_SECONDS = 30.0
SETTLE_POLL_SECONDS = 0.5
OWNED, RUNS_FROM = "owned daemon", "left alone"


@dataclass(frozen=True)
class Proc:
    """One process record: what selection reads."""

    pid: int
    uid: int
    argv: tuple[str, ...]


@dataclass
class System:
    """Everything the helper reads from or does to the machine; the self-test injects fakes."""

    scanner: Callable[[], list[Proc]]
    opener: Callable[[int], int]
    reader: Callable[[int], Proc | None]
    sender: Callable[[int, int], None]
    waiter: Callable[[int, float], bool]
    clock: Callable[[], float]
    sleeper: Callable[[float], None]
    closer: Callable[[int], None]
    uid: int
    out: Callable[[str], None] = field(default=print)


def classpath(argv: Sequence[str]) -> tuple[int, list[str]] | None:
    """Index of the classpath argument and its entries, from the first classpath flag."""
    for i, arg in enumerate(argv[1:], start=1):
        if arg in CLASSPATH_FLAGS and i + 1 < len(argv):
            return i + 1, argv[i + 1].split(":")
        if arg.startswith("--class-path="):
            return i, arg.split("=", 1)[1].split(":")
    return None


def under(entry: str, root: str) -> bool:
    return entry.startswith(root) or entry == root[:-1]


def classify(proc: Proc, roots: Sequence[str], uid: int) -> tuple[str, str] | None:
    """(OWNED or RUNS_FROM, the root) for a process that runs from a root; None: not ours."""
    if proc.uid != uid or not proc.argv or os.path.basename(proc.argv[0]) != "java":
        return None
    found = classpath(proc.argv)
    if found is None:
        return None
    at, entries = found
    hits = [r for r in roots if any(under(e, r) for e in entries)]
    if not hits:
        return None
    sole = next((r for r in hits if all(under(e, r) for e in entries)), None)
    if sole is not None and any(a in DAEMON_MAIN_CLASSES for a in proc.argv[at + 1:]):
        return OWNED, sole
    return RUNS_FROM, hits[0]


def stop(proc: Proc, system: System) -> tuple[bool, str]:
    """Stop one owned daemon through its pidfd: (still alive?, how it ended)."""
    try:
        pidfd = system.opener(proc.pid)
    except ProcessLookupError:
        return False, "exited before the pidfd opened (not signalled)"
    except OSError as err:
        return True, f"ALIVE: no pidfd ({err})"
    try:
        if system.reader(proc.pid) != proc:
            return False, "exited: uid or command line changed after the pidfd opened (not signalled)"
        for sig, seconds in ((signal.SIGTERM, TERM_WAIT_SECONDS), (signal.SIGKILL, KILL_WAIT_SECONDS)):
            try:
                system.sender(pidfd, sig)
            except ProcessLookupError:
                return False, f"exited before {sig.name}"
            except OSError as err:
                return True, f"ALIVE: {sig.name} could not be sent ({err})"
            if system.waiter(pidfd, seconds):
                return False, f"ended after {sig.name}"
        return True, "ALIVE after SIGKILL"
    finally:
        system.closer(pidfd)


def settle(roots: Sequence[str], system: System) -> list[Proc]:
    """Scan until nothing of this user runs from a root, or SETTLE_SECONDS passed; the rest."""
    start = system.clock()
    while True:
        rest = [p for p in system.scanner() if classify(p, roots, system.uid)]
        if not rest or system.clock() - start >= SETTLE_SECONDS:
            return rest
        system.sleeper(SETTLE_POLL_SECONDS)


def exit_code(unstopped: Sequence[Proc], remaining: Sequence[Proc]) -> int:
    return 1 if unstopped or remaining else 0


def run(roots: Sequence[str], system: System) -> int:
    bad = [r for r in roots if not (r.startswith("/") and r.endswith("/"))]
    if not roots or bad:
        system.out(f"every root must be absolute and end in '/': {bad or 'none given'}")
        return 2
    unstopped: list[Proc] = []
    for proc in system.scanner():
        verdict = classify(proc, roots, system.uid)
        if verdict is None:
            continue
        kind, root = verdict
        if kind == RUNS_FROM:
            system.out(f"left alone pid={proc.pid}: runs from {root}, not an owned daemon")
            continue
        alive, how = stop(proc, system)
        if alive:
            unstopped.append(proc)
        system.out(f"pid={proc.pid} owned daemon of {root}: {how}")
    remaining = settle(roots, system)
    for proc in remaining:
        system.out(f"STILL RUNS pid={proc.pid} from a root after {SETTLE_SECONDS:.0f} s: {' '.join(proc.argv)[:300]}")
    for proc in unstopped:
        system.out(f"NOT STOPPED pid={proc.pid}")
    code = exit_code(unstopped, remaining)
    system.out(f"gradle-home-daemons: exit={code} unstopped={len(unstopped)} still-running={len(remaining)}")
    return code


def read_proc(pid: int) -> Proc | None:
    try:
        raw = Path(f"/proc/{pid}/cmdline").read_bytes()
        uid_line = next(x for x in Path(f"/proc/{pid}/status").read_text().splitlines() if x.startswith("Uid:"))
        return Proc(pid, int(uid_line.split()[1]), tuple(p.decode(errors="replace") for p in raw.split(b"\0") if p))
    except (OSError, ValueError, IndexError, StopIteration):
        return None


def scan() -> list[Proc]:
    me = os.getpid()
    procs = (read_proc(int(e.name)) for e in Path("/proc").iterdir() if e.name.isdigit() and int(e.name) != me)
    return [p for p in procs if p is not None]


def wait_exit(pidfd: int, seconds: float) -> bool:
    """A pidfd polls readable once its process has exited."""
    return bool(select.select([pidfd], [], [], seconds)[0])


def real_system() -> System:
    return System(scan, os.pidfd_open, read_proc, signal.pidfd_send_signal, wait_exit,
                  time.monotonic, time.sleep, os.close, os.getuid())


# ---- self-test: synthetic records on a scripted machine; nothing is signalled -----------------

@dataclass
class Fake:
    """Scans return the next scripted list (the last repeats); signals and output are recorded."""

    scans: list[list[Proc]]
    reread: Callable[[int], Proc | None] | None = None
    refuse: dict[int, OSError] = field(default_factory=dict)
    ends: Callable[[list[int], float], bool] = lambda sigs, seconds: True
    sent: list[tuple[int, int]] = field(default_factory=list)
    lines: list[str] = field(default_factory=list)
    scanned: int = 0
    now: float = 0.0

    def system(self, uid: int) -> System:
        return System(self.scan, lambda pid: 1000 + pid, self.reread or self.same, self.send, self.wait,
                      lambda: self.now, self.sleep, lambda fd: None, uid, self.lines.append)

    def scan(self) -> list[Proc]:
        self.scanned += 1
        return self.scans[min(self.scanned, len(self.scans)) - 1]

    def same(self, pid: int) -> Proc | None:
        return next((p for p in self.scans[0] if p.pid == pid), None)

    def send(self, fd: int, sig: int) -> None:
        if fd - 1000 in self.refuse:
            raise self.refuse[fd - 1000]
        self.sent.append((fd, sig))

    def wait(self, fd: int, seconds: float) -> bool:
        return self.ends([s for f, s in self.sent if f == fd], seconds)

    def sleep(self, seconds: float) -> None:
        self.now += seconds


def self_test() -> int:
    uid, root, other = 1000, "/w/build/verification-cold/replay1/", "/home/u/.gradle/"
    gd = "org.gradle.launcher.daemon.bootstrap.GradleDaemon"
    kd = "org.jetbrains.kotlin.daemon.KotlinCompileDaemon"
    term, kill = int(signal.SIGTERM), int(signal.SIGKILL)
    gradle = Proc(11, uid, ("/jdk/bin/java", f"-javaagent:{root}wrapper/dists/g/agent.jar", "-cp",
                            f"{root}wrapper/dists/g/lib/gradle-daemon-server-9.7.0.jar", gd, "9.7.0"))
    kcp = ":".join(f"{root}caches/m/k{i}.jar" for i in range(14))
    kotlin = Proc(12, uid, ("/jdk/bin/java", "-Xmx2g", "-cp", kcp, kd, "--daemon-compilerClasspath", kcp))
    h3 = Proc(13, uid, ("java", "-cp", "/w/build/verification-cold/replay10/wrapper/x.jar", gd))
    h4 = Proc(14, uid, ("/jdk/bin/java", f"-Dnote={root}x", f"-javaagent:{root}agent.jar", "-cp", f"{other}x.jar", gd))
    h5 = Proc(15, uid, ("java", "-cp", f"{root}caches/a.jar:{other}caches/b.jar", kd))
    worker = Proc(16, uid, ("java", "-cp", f"{root}caches/worker.jar", "worker.Main"))
    before = Proc(17, uid, ("java", gd, "-cp", f"{root}caches/a.jar", "worker.Main"))
    inside = Proc(18, uid, ("java", "-cp", f"{root}caches/a.jar", f"-Dmain={gd}"))
    h7, h8 = Proc(19, uid + 1, gradle.argv), Proc(20, uid, ("/bin/bash", "-c", f"java -cp {root}x.jar {gd}"))
    spelled = [Proc(21, uid, ("java", "-classpath", f"{root}a.jar", gd)), Proc(22, uid, ("java", f"--class-path={root}a.jar", gd))]
    results: list[tuple[str, bool, str]] = []

    def check(row: str, ok: bool, detail: str = "") -> None:
        results.append((row, ok, detail))

    def runs(fake: Fake, roots: Sequence[str] = (root,)) -> int:
        return run(roots, fake.system(uid))

    def judged(p: Proc) -> str | None:
        v = classify(p, [root], uid)
        return v[0] if v else None

    check("H1 Gradle daemon, one jar under the root", classify(gradle, [root], uid) == (OWNED, root))
    check("H2 Kotlin daemon, 14 entries under the root", judged(kotlin) == OWNED)
    check("H3 .../replay10/ against the root .../replay1/", judged(h3) is None)
    f = Fake([[h4], [h4]])
    check("H4 another home's daemon mentioning the root in -D and -javaagent: not ours, exit 0",
          judged(h4) is None and runs(f) == 0 and not f.sent, str(f.lines))
    f = Fake([[h5]])
    check("H5 classpath half under the root: left alone, exit 1",
          judged(h5) == RUNS_FROM and runs(f) == 1 and not f.sent and "left alone pid=15" in f.lines[0], str(f.lines))
    f = Fake([[worker, before, inside]])
    check("H6 java from the root with no daemon class / class before the classpath / class inside an argument",
          [judged(p) for p in (worker, before, inside)] == [RUNS_FROM] * 3 and runs(f) == 1 and not f.sent, str(f.lines))
    check("H7 an owned daemon's record under another uid", judged(h7) is None)
    check("H8 a shell carrying the root and the main class", judged(h8) is None)
    for label, changed in (("command line changed", Proc(11, uid, ("java", "x"))),
                           ("uid changed", Proc(11, uid + 1, gradle.argv)), ("process gone", None)):
        f = Fake([[gradle]], reread=lambda pid, c=changed: c)
        alive, how = stop(gradle, f.system(uid))
        check(f"H9 {label} after the pidfd opened: exited, no signal", not alive and not f.sent, how)
    f = Fake([[gradle], []], ends=lambda sigs, seconds: sigs == [term] and seconds == TERM_WAIT_SECONDS)
    check("H10 SIGTERM honoured at the end of its wait: exit 0, SIGTERM through the pidfd",
          runs(f) == 0 and f.sent == [(1011, term)], f"{f.sent} {f.lines}")
    f = Fake([[gradle], []], ends=lambda sigs, seconds: kill in sigs)
    check("H10 SIGTERM ignored, SIGKILL ends it: exit 0, both through the pidfd in order",
          runs(f) == 0 and f.sent == [(1011, term), (1011, kill)], f"{f.sent} {f.lines}")
    f = Fake([[gradle]], ends=lambda sigs, seconds: False)
    check("H11 alive after SIGKILL: exit 1, the PID named",
          runs(f) == 1 and "NOT STOPPED pid=11" in f.lines and f.sent[-1] == (1011, kill), str(f.lines))
    f = Fake([[gradle, kotlin], []], refuse={11: PermissionError("refused")})
    check("H12 first SIGTERM refused, second daemon stops: first counted alive, exit 1",
          runs(f) == 1 and f.sent == [(1012, term)] and "NOT STOPPED pid=11" in f.lines, f"{f.sent} {f.lines}")
    f = Fake([[gradle], [worker], [worker], []])
    check("H13 a worker leaves on the third scan: exit 0", runs(f) == 0 and f.scanned == 4, f"{f.scanned} {f.lines}")
    f = Fake([[gradle], [worker]])
    check("H13 a worker that never leaves: exit 1 after the bound, without sleeping",
          runs(f) == 1 and f.now >= SETTLE_SECONDS and any("STILL RUNS pid=16" in x for x in f.lines), str(f.lines[-2:]))
    for roots in ([], ["relative/"], ["/no/final/slash"]):
        f = Fake([[gradle]])
        check(f"H14 roots {roots}: exit 2, nothing scanned", runs(f, roots) == 2 and f.scanned == 0)
    check("H15 -classpath and --class-path= spellings are read", [judged(p) for p in spelled] == [OWNED, OWNED])
    failures = 0
    for row, ok, detail in results:
        failures += not ok
        print(f"{'ok  ' if ok else 'FAIL'} {row}" + ("" if ok or not detail else f"  [{detail}]"))
    print(f"gradle-home-daemons self-test: cases={len(results)} failures={failures}")
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    sys.exit(self_test() if sys.argv[1:] == ["--self-test"] else run(sys.argv[1:], real_system()))
