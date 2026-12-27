#!/usr/bin/env python3
"""Rehearse the refusal of a downgrade past the OAuth grants migrations with the packaged jars (#1239).

Usage:
    scripts/rehearse-oauth-grants-downgrade.py \\
        --predecessor-jar OLD.jar --predecessor-commit SHA \\
        --current-jar modules/app/build/libs/datapipelines-app.jar --evidence DIR [--mode standalone|business]

Build first: `:modules:app:bootJar` and `:tests:integration-tests:prepareOauthGrantsRehearsal` here, and `:modules:app:bootJar`
of the predecessor's source. In each product mode, on a PostgreSQL and a Redis of its own:

1. the predecessor's stock jar starts on an empty database and stops;
2. this build's stock jar migrates that database and stops;
3. OauthGrantsRehearsalSeed leaves a pending closure (and, with Business on, an unbound session) through the shipped callers;
4. the predecessor's jar must refuse to start, naming the barrier, with every table unchanged;
5. this build's stock jar must start again, with the rows of the grants unchanged.

The containers are named after --project, are labelled with it, and are the only ones this script touches. No value of a row,
secret or token is printed or recorded: only counts, states, table names and digests. A failed mode keeps its process logs.
"""
import argparse
import base64
import concurrent.futures
import dataclasses
import datetime
import hashlib
import io
import os
import re
import secrets
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MODES = ("standalone", "business")
POSTGRES_IMAGE = "postgres:16-alpine"
REDIS_IMAGE = "redis:7-alpine"
OWNER = "dp_rehearsal_owner"
DATABASE = "rehearsal"
SEED = "co.datapipelines.integration.OauthGrantsRehearsalSeed"
FIXTURE_PACKAGE = "co/datapipelines/integration/"
BARRIER = "Detected applied migration not resolved locally: oauth grants downgrade barrier"
START_SECONDS = 300
STOP_SECONDS = 90
# How long a server that must leave the rows alone stays up after it is ready.
SETTLE_SECONDS = 20
# Every process this rehearsal starts runs as an installation that requires an authenticator. Its loopback base URL would
# otherwise make it the local case, where an authenticator is not required (#1417); a requiring app logs no mode line, so the
# record of what each launch was given comes from here (#1239 round 3).
MFA_MODE = {"DATAPIPELINES_AUTH_MFA_REQUIRED": "true"}

# What the closure and the session consist of. Every other table is compared too; a server that runs may write those.
GRANT_ROWS = (
    "public.flyway_schema_history",
    "public.oauth_grants",
    "public.oauth_revocations",
    "public.oauth_revocation_targets",
    "public.oauth_signing_keys",
    "public.oauth_system_clients",
    "public.write_admissions",
    "public.write_fences",
    "public.write_recovery_work",
    "public.write_transition_decisions",
    "public.write_transition_fences",
    "public.write_transitions",
)
BUSINESS_ROWS = (
    "business_auth.flyway_schema_history",
    "business_auth.oauth_sign_in_proofs",
    "business_auth.opening_grants",
    "business_auth.sessions",
)
PENDING_CLOSURE = """
SELECT count(*) FROM public.write_transitions t
  JOIN public.write_transition_decisions d USING (transition_id)
  JOIN public.write_admissions a USING (decision_id)
  JOIN public.oauth_revocation_targets o USING (transition_id)
  JOIN public.oauth_revocations r ON r.id = o.revocation_id
 WHERE t.proof_kind = 'oauth_internal' AND t.state = 'pending' AND a.state = 'admitted' AND r.state = 'PENDING'"""
UNBOUND_SESSION = """
SELECT count(*) FROM business_auth.sessions WHERE state = 'UNBOUND' AND subject_principal_id IS NULL AND protocol"""
CONSTRAINTS = """
SELECT concat_ws(' ', conrelid::regclass, conname, convalidated, pg_get_constraintdef(oid)) FROM pg_constraint
 WHERE connamespace IN (SELECT oid FROM pg_namespace WHERE nspname IN ('public', 'business_auth'))
UNION ALL
SELECT concat_ws(' ', tgrelid::regclass, CASE WHEN tgisinternal THEN tgconstraint::text ELSE tgname END, tgtype, tgenabled)
  FROM pg_trigger"""
SWITCHED_OFF = """
SELECT (SELECT count(*) FROM pg_constraint WHERE NOT convalidated) + (SELECT count(*) FROM pg_trigger WHERE tgenabled <> 'O')"""


class Failure(Exception):
    """A step of the rehearsal that did not go as it must."""


@dataclasses.dataclass(frozen=True)
class Build:
    name: str
    commit: str
    jar: Path


@dataclasses.dataclass(frozen=True)
class Outcome:
    port_opened: bool
    ready: bool
    stopped_by_itself: bool
    exit_code: int
    text: str


def require(condition: bool, message: str) -> None:
    if not condition:
        raise Failure(message)


def run(*command: str, stdin: str | None = None) -> str:
    done = subprocess.run(command, input=stdin, capture_output=True, text=True, check=False)
    if done.returncode != 0:
        raise Failure(f"{command[0]} {command[1]} exited {done.returncode}: {done.stderr.strip()[:600]}")
    return done.stdout


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def java() -> str:
    home = os.environ.get("JAVA_HOME")
    return str(Path(home) / "bin" / "java") if home else "java"


def fixture_classes(jar: Path) -> int:
    """How many classes of the test fixtures the jar carries, its own nested jars included."""
    with zipfile.ZipFile(jar) as outer:
        count = sum(FIXTURE_PACKAGE in name for name in outer.namelist())
        for name in outer.namelist():
            if name.endswith(".jar"):
                with zipfile.ZipFile(io.BytesIO(outer.read(name))) as nested:
                    count += sum(entry.startswith(FIXTURE_PACKAGE) for entry in nested.namelist())
    return count


class Installation:
    """One product mode on a PostgreSQL and a Redis of its own."""

    def __init__(self, project: str, mode: str, work: Path) -> None:
        self.project = project
        self.business = mode == "business"
        self.work = work
        self.password = secrets.token_hex(24)
        self.jwt_secret = base64.b64encode(secrets.token_bytes(64)).decode()
        self.encryption_key = base64.b64encode(secrets.token_bytes(32)).decode()
        self.postgres = f"{project}-rehearsal-{mode}-postgres"
        self.redis = f"{project}-rehearsal-{mode}-redis"
        self.started: list[str] = []
        # One line per process start: the step and the authenticator mode its environment carried.
        self.launches: list[str] = []
        self.postgres_port = 0
        self.redis_port = 0

    def __enter__(self) -> "Installation":
        try:
            environment = self.work / "postgres.env"
            environment.touch(mode=0o600)
            environment.write_text(f"POSTGRES_USER={OWNER}\nPOSTGRES_PASSWORD={self.password}\nPOSTGRES_DB={DATABASE}\n")
            self.container(self.postgres, "--env-file", str(environment), "--tmpfs", "/var/lib/postgresql/data", POSTGRES_IMAGE)
            self.container(self.redis, "--tmpfs", "/data", REDIS_IMAGE, "redis-server", "--maxmemory-policy", "noeviction")
            self.postgres_port = self.port(self.postgres, 5432)
            self.redis_port = self.port(self.redis, 6379)
            self.await_postgres()
            self.provision()
        except BaseException:
            self.remove()
            raise
        return self

    def __exit__(self, *_: object) -> None:
        self.remove()

    def container(self, name: str, *arguments: str) -> None:
        exposed = "5432" if name == self.postgres else "6379"
        label = f"com.docker.compose.project={self.project}"
        run("docker", "run", "--detach", "--name", name, "--label", label, "--publish", f"127.0.0.1::{exposed}", *arguments)
        self.started.append(name)

    def remove(self) -> None:
        for name in self.started:
            subprocess.run(["docker", "rm", "--force", "--volumes", name], capture_output=True, check=False)
        self.started.clear()

    @staticmethod
    def port(name: str, inside: int) -> int:
        return int(run("docker", "port", name, f"{inside}/tcp").splitlines()[0].rsplit(":", 1)[1])

    def await_postgres(self) -> None:
        end = time.monotonic() + 60
        # The image starts a private server first; only the final one listens on TCP.
        while subprocess.run(
            ["docker", "exec", self.postgres, "pg_isready", "-h", "127.0.0.1", "-U", OWNER, "-d", DATABASE],
            capture_output=True,
            check=False,
        ).returncode:
            require(time.monotonic() < end, "PostgreSQL did not start")
            time.sleep(0.5)

    def sql(self, statements: str) -> str:
        psql = ("docker", "exec", "-i", self.postgres, "psql", "-U", OWNER, "-d", DATABASE, "-v", "ON_ERROR_STOP=1", "-qAt")
        return run(*psql, stdin=statements)

    def number(self, query: str) -> int:
        return int(self.sql(query + ";"))

    def provision(self) -> None:
        """The two logins, made by the provisioning the product ships."""
        login = (ROOT / "deploy/postgres/login.sql").read_text()
        ownership = (ROOT / "deploy/postgres/ownership.sql").read_text()

        def setting(name: str, value: str) -> str:
            return f"SELECT set_config('dp.{name}', '{value}', false) IS NULL;\n"

        self.sql(
            setting("kind", "application")
            + setting("password", self.password)
            + "".join(setting("login", name) + login + "\n" for name in ("dp_runtime", "dp_migrator"))
            + setting("owner", "dp_migrator")
            + ownership
        )

    def jdbc_url(self) -> str:
        return f"jdbc:postgresql://127.0.0.1:{self.postgres_port}/{DATABASE}"

    def environment(self, extra: dict[str, str]) -> dict[str, str]:
        kept = {name: os.environ[name] for name in ("PATH", "JAVA_HOME", "LANG") if name in os.environ}
        secret = {"DATAPIPELINES_JWT_SECRET": self.jwt_secret, "DATAPIPELINES_DB_ENCRYPTION_KEY": self.encryption_key}
        return kept | {"HOME": str(self.work)} | secret | MFA_MODE | extra

    def launched(self, step: str, environment: dict[str, str]) -> None:
        """Records the authenticator mode a process start was given, read from the environment it was handed."""
        name = next(iter(MFA_MODE))
        self.launches.append(f"{step}: {name}={environment.get(name, '(unset)')}")

    def boot(self, build: Build, step: str, hold: int = 0) -> Outcome:
        """Runs a stock jar until it is ready or has ended by itself, then stops it."""
        settings = {
            "server.port": "0",
            "management.server.port": "0",
            "spring.datasource.url": self.jdbc_url(),
            "spring.datasource.username": "dp_runtime",
            "spring.flyway.url": self.jdbc_url(),
            "spring.flyway.user": "dp_migrator",
            "datapipelines.metadata.migrator.username": "dp_migrator",
            "datapipelines.metadata.runtime.username": "dp_runtime",
            "datapipelines.redis.host": "127.0.0.1",
            "datapipelines.redis.port": str(self.redis_port),
            "datapipelines.redis.password": "",
            "datapipelines.auth.local.enabled": "true",
            "datapipelines.auth.base-url": "http://localhost:18080",
            "datapipelines.scheduler.enabled": "false",
            "datapipelines.business.enabled": str(self.business).lower(),
            "datapipelines.observability.logging.format": "console",
        }
        passwords = (
            "SPRING_DATASOURCE_PASSWORD",
            "SPRING_FLYWAY_PASSWORD",
            "DATAPIPELINES_METADATA_MIGRATOR_PASSWORD",
            "DATAPIPELINES_METADATA_RUNTIME_PASSWORD",
        )
        log = self.work / f"{step}.log"
        environment = self.environment(dict.fromkeys(passwords, self.password))
        self.launched(step, environment)
        with log.open("w") as output:
            process = subprocess.Popen(
                [java(), f"-Djava.io.tmpdir={self.work}", "-jar", str(build.jar)] + [f"--{k}={v}" for k, v in settings.items()],
                cwd=self.work,
                env=environment,
                stdout=output,
                stderr=subprocess.STDOUT,
            )
            try:
                ready = self.await_ready(process, log)
                if ready:
                    time.sleep(hold)
                stopped_by_itself = process.poll() is not None
            finally:
                self.stop(process)
        text = log.read_text(errors="replace")
        return Outcome(bool(ports(text)), ready, stopped_by_itself, process.returncode, text)

    @staticmethod
    def await_ready(process: subprocess.Popen, log: Path) -> bool:
        end = time.monotonic() + START_SECONDS
        while process.poll() is None and time.monotonic() < end:
            if any(is_ready(port) for port in ports(log.read_text(errors="replace"))):
                return True
            time.sleep(0.5)
        return False

    @staticmethod
    def stop(process: subprocess.Popen) -> None:
        if process.poll() is None:
            process.send_signal(signal.SIGTERM)
            try:
                process.wait(STOP_SECONDS)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()

    def seed(self, classpath: str) -> str:
        environment = self.environment(
            {
                "REHEARSAL_JDBC_URL": self.jdbc_url(),
                "REHEARSAL_DB_OWNER": OWNER,
                "REHEARSAL_DB_PASSWORD": self.password,
                "REHEARSAL_REDIS_HOST": "127.0.0.1",
                "REHEARSAL_REDIS_PORT": str(self.redis_port),
                "REHEARSAL_BUSINESS": str(self.business).lower(),
            }
        )
        self.launched("3-seed", environment)
        log = self.work / "3-seed.log"
        arguments = self.work / "seed.classpath"
        arguments.write_text(f'-cp "{classpath}"\n')
        with log.open("w") as output:
            done = subprocess.run(
                [java(), f"-Djava.io.tmpdir={self.work}", f"@{arguments}", SEED],
                cwd=ROOT,
                env=environment,
                stdout=output,
                stderr=subprocess.STDOUT,
                timeout=START_SECONDS,
                check=False,
            )
        said = [line for line in log.read_text(errors="replace").splitlines() if re.match(r"(closure|session): \d+ |SEEDED$", line)]
        require(done.returncode == 0 and said[-1:] == ["SEEDED"], f"the seed exited {done.returncode}")
        return "; ".join(said[:-1])

    def excluded(self) -> None:
        """Nobody is connected to the database: the server that ran before is gone."""
        others = "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid()"
        end = time.monotonic() + 30
        while self.number(others):
            require(time.monotonic() < end, "a stopped server is still connected")
            time.sleep(0.5)

    def rows(self) -> dict[str, list[str]]:
        """Every row of every table, by table. One statement reads them all, so they are of one moment."""
        tables = self.sql(
            "SELECT schemaname || '.' || quote_ident(tablename) FROM pg_tables "
            "WHERE schemaname IN ('public', 'business_auth') ORDER BY 1;"
        ).split()
        everything = " UNION ALL ".join(f"SELECT '{table}' AS place, to_jsonb(t)::text AS stored FROM {table} t" for table in tables)
        found: dict[str, list[str]] = {table: [] for table in tables}
        for line in self.sql(f'SELECT place || E\'\\t\' || stored FROM ({everything}) x ORDER BY place, stored COLLATE "C";').splitlines():
            place, stored = line.split("\t", 1)
            found[place].append(stored)
        return found

    def constraints(self) -> list[str]:
        return sorted(self.sql(CONSTRAINTS + ";").splitlines())

    def history(self) -> str:
        schemas = ["public"] + (["business_auth"] if self.business else [])
        version = "SELECT max(version::int) FROM {}.flyway_schema_history WHERE success"
        return ", ".join(f"{schema} V{self.number(version.format(schema))}" for schema in schemas)


def ports(text: str) -> list[str]:
    return re.findall(r"Tomcat started on port (\d+)", text)


def is_ready(port: str) -> bool:
    try:
        with urllib.request.urlopen(f"http://localhost:{port}/ready", timeout=5) as answer:
            return answer.status == 200
    except (urllib.error.URLError, OSError):
        return False


def described(rows: dict[str, list[str]], tables: tuple[str, ...]) -> list[str]:
    return [f"  {table}: {len(rows[table])} rows, sha256 {sha256(chr(10).join(rows[table]).encode())}" for table in tables]


def differing(before: dict[str, list[str]], after: dict[str, list[str]]) -> list[str]:
    return sorted(table for table in before.keys() | after.keys() if before.get(table) != after.get(table))


def rehearse(mode: str, project: str, predecessor: Build, current: Build, classpath: str, work: Path) -> list[str]:
    record = [f"== {mode} =="]
    with Installation(project, mode, work) as at:
        first = at.boot(predecessor, "1-predecessor")
        require(first.ready, "the predecessor did not start on its own schema")
        at.excluded()
        record.append(f"1 predecessor on an empty database: ready; {at.history()}")

        upgraded = at.boot(current, "2-current")
        require(upgraded.ready, "this build did not start on the predecessor's schema")
        at.excluded()
        record.append(f"2 this build, stock: migrated and ready; {at.history()}")

        clean = at.constraints()
        require(at.number(SWITCHED_OFF) == 0, "a constraint or trigger is off before the seed")
        record.append(f"3 seed: {at.seed(classpath)}")
        at.excluded()
        require(at.constraints() == clean, "the seed changed a constraint or a trigger")
        record.append(f"  constraints and triggers: {len(clean)}, all on and validated, the same before and after the seed")
        require(at.number(PENDING_CLOSURE) == 1, "there is no pending closure with its linked write and receipt")
        record.append("  1 pending internal transition with its pending receipt and the admitted write it waits for")
        if at.business:
            require(at.number(UNBOUND_SESSION) == 1, "there is no unbound session")
            record.append("  1 UNBOUND session without a subject")
        else:
            require(at.number("SELECT count(*) FROM pg_namespace WHERE nspname = 'business_auth'") == 0, "standalone has a Business schema")
            record.append("  no business_auth schema")

        watched = GRANT_ROWS + (BUSINESS_ROWS if at.business else ())
        before = at.rows()
        record += ["rows before the downgrade:"] + described(before, watched)

        refused = at.boot(predecessor, "4-predecessor-again")
        at.excluded()
        require(refused.stopped_by_itself and refused.exit_code != 0, "the predecessor did not refuse to start")
        require(not refused.port_opened and not refused.ready, "the predecessor served")
        require(BARRIER in refused.text, "the predecessor did not name the barrier")
        require(not differing(before, at.rows()), f"the predecessor changed {differing(before, at.rows())}")
        record.append(f"4 predecessor again: exit {refused.exit_code}, no port opened; all {len(before)} tables unchanged")
        record.append(f"  {BARRIER}")

        again = at.boot(current, "5-current-again", hold=SETTLE_SECONDS)
        at.excluded()
        require(again.ready, "this build did not start again")
        changed = differing(before, at.rows())
        require(not set(changed) & set(watched), f"this build changed {sorted(set(changed) & set(watched))}")
        record.append(f"5 this build, stock, again: ready for {SETTLE_SECONDS} s; the rows above unchanged")
        record.append(f"  other tables a running server wrote: {', '.join(changed) or 'none'}")
        require(all(line.endswith("=true") for line in at.launches), f"a launch did not require MFA: {at.launches}")
        record += ["launches and the authenticator mode each was given:"] + [f"  {line}" for line in at.launches]
    record.append(f"REHEARSAL {mode} OK")
    return record


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--predecessor-jar", type=Path, required=True, help="The stock jar of the build before these migrations")
    parser.add_argument("--predecessor-commit", required=True, help="The commit that jar was built from")
    parser.add_argument("--current-jar", type=Path, default=ROOT / "modules/app/build/libs/datapipelines-app.jar")
    parser.add_argument(
        "--classpath-file", type=Path, default=ROOT / "tests/integration-tests/build/oauth-grants-rehearsal.classpath"
    )
    parser.add_argument("--evidence", type=Path, required=True, help="An existing directory for downgrade-rehearsal.txt")
    parser.add_argument("--project", default="dp1239", help="Prefix and label of the containers (default: dp1239)")
    parser.add_argument("--mode", choices=MODES, action="append", help="Only this product mode (default: both)")
    args = parser.parse_args()
    if not re.fullmatch(r"dp[0-9]+", args.project):
        parser.error("--project must be dp and a number, so it is never a deployment's")
    for path in (args.predecessor_jar, args.current_jar, args.classpath_file):
        if not path.is_file():
            parser.error(f"{path} does not exist; build it first")
    if not args.evidence.is_dir():
        parser.error(f"{args.evidence} is not a directory")
    return args


def main() -> int:
    args = parse_args()
    commit = run("git", "-C", str(ROOT), "rev-parse", "HEAD").strip()
    if run("git", "-C", str(ROOT), "status", "--porcelain"):
        commit += " with uncommitted changes"
    predecessor = Build("predecessor", args.predecessor_commit, args.predecessor_jar.resolve())
    current = Build("this build", commit, args.current_jar.resolve())
    record = [f"Downgrade rehearsal with packaged jars, {datetime.datetime.now(datetime.timezone.utc):%Y-%m-%dT%H:%M:%SZ}"]
    for build in (predecessor, current):
        record.append(f"{build.name}: commit {build.commit}, jar sha256 {sha256(build.jar.read_bytes())}")
    fixtures = fixture_classes(current.jar)
    record.append(f"fixture classes in this build's jar: {fixtures}")
    classpath = args.classpath_file.read_text().strip()
    work = Path(tempfile.mkdtemp(prefix=f"{args.project}-rehearsal-"))
    modes = args.mode or list(MODES)
    failed = fixtures != 0
    with concurrent.futures.ThreadPoolExecutor(len(modes)) as pool:
        for mode in modes:
            (work / mode).mkdir()
        running = {m: pool.submit(rehearse, m, args.project, predecessor, current, classpath, work / m) for m in modes}
        for mode, result in running.items():
            try:
                record += result.result()
            except (Failure, subprocess.SubprocessError, OSError) as problem:
                failed = True
                record.append(f"REHEARSAL {mode} FAILED: {problem}")
    text = "\n".join(record) + "\n"
    (args.evidence / "downgrade-rehearsal.txt").write_text(text)
    print(text, end="")
    if failed:
        print(f"logs: {work}", file=sys.stderr)
        return 1
    shutil.rmtree(work)
    return 0


if __name__ == "__main__":
    sys.exit(main())
