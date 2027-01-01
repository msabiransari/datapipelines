#!/usr/bin/env bash
# compose-env-audit.sh — the compose env-contract guard (T32).
#
# The operator trap this kills: a key that works in dev (host env) was silently absent
# under compose until someone added a pass-through line — deploy/compose.yml
# passed only a hand-picked subset of DATAPIPELINES_* variables. The class, not the
# instance: compose now passes EVERY such variable the app binds, each with the same
# default application.yml ships, and this script fails when either side drifts.
#
# Checks (exit 1 on any failure):
#   1. Every DATAPIPELINES_* placeholder in application.yml has a pass-through line in
#      the compose `datapipelines` service environment.
#   2. A same-name pass-through `${VAR:-default}` carries EXACTLY the application.yml
#      default (a diverged default is a third authority — the file's own rule).
#   3. A value that is NOT a same-name placeholder (a literal, or sourced from another
#      variable like ${JWT_SECRET}) must be in the DECLARED_OVERRIDES allowlist below,
#      and every allowlist entry must still be in use (stale entries fail too).
#   4. No compose DATAPIPELINES_* line the app never binds.
#   5. ONE AUTHORITY over the two tracked env files (081). Every bound variable is
#      declared ACTIVELY in exactly one of deploy/env/defaults.env (non-secret defaults)
#      and deploy/secrets.env.example (secrets + this deployment's own values) — never
#      both, never neither — except the POSTURE-dependent pair, which is declared in
#      NEITHER because its default is the posture and lives in the profile ymls. A
#      defaults.env value must be application.yml's shipped default unless it is in
#      DEFAULTS_ENV_OVERRIDES with a reason.
#   6. THE NAME LIST. deploy/secrets.env.example additionally names, commented out, every
#      variable defaults.env declares, with defaults.env's value — the "all the env
#      names" file. A commented value that has drifted from defaults.env fails, so the
#      convenience copy cannot become a second authority.
#   7. THE POSTURE FORM. The two posture-dependent keys are passed by compose in the
#      valueless mapping form (`DATAPIPELINES_AUTH_COOKIE_SECURE:`), the only form that
#      leaves the variable UNSET when no file sets it. `${VAR:-}` and `${VAR:+…}` both
#      yield an empty string, which outranks the profile — 075's live defect.
#   8. JVM code-loading environment names are refused, even if allowlisted.
#   9. Every name outside DATAPIPELINES_* must have a FOREIGN_ALLOWLIST reason;
#      entries no longer passed by compose are stale and fail too.
#  10. ONE VALUE, TWO READERS (#845/#862). A DATAPIPELINES_* placeholder WITH a default anywhere
#      else in compose.yml (the renderer service's anchored environment reads the app's
#      values) is a variable the app binds, and its default is application.yml's — so the
#      renderer's inputs and the app's configured values cannot diverge on a default install.
#  11. THE RENDERER'S OWN ENV (#862). The x-lake-render-env anchor is the ONE place the
#      renderer's environment is spelled: it must carry EXACTLY the six non-secret inputs —
#      each the same-name pass-through with application.yml's default (check 10 covers the
#      values) — and nothing else: no secret and no other app value crosses into the
#      renderer (S3 signing stays in DuckDB). The egress-config service must use the anchor,
#      the proxy must start only after the renderer completes, and the proxy must mount the
#      renderer's volume read-only with nocopy (no image content copied into it first).
#  12. THE RENDERER RUNS THE APP'S IMAGE AS THE APP'S USER (#862 review R4). The egress-config
#      service's image is the datapipelines service's image, in compose.yml AND in
#      compose.local-build.yml (the renderer is the app jar's EgressProxyConfigMain: another
#      image renders with another renderer, or none), and it sets no `user:` — the image's own
#      non-root user owns the volume's mountpoint (Dockerfile), so root is never needed.
#  13. THE LOCALE DEFAULT APPLIES ONLY WHEN UNSET (#1246). Explicit empty locale reaches
#      startup validation as empty, where it is refused.
#  15. THE PAGES ENROLLMENT READER RUNS THE SERVING IMAGE (#1349). In compose.yml AND in
#      compose.local-build.yml the pages-enrollment-reader image is the datapipelines image, so
#      the one-shot requirements scan derives from the build that will serve. The self-test
#      changes only the reader reference in each file in turn and then passes restored.
#  16. THE PAGES CUSTODIAN OVERLAY (#1350). No deploy/compose*.yml names DP_PAGES_STORE_JVM_TMPDIR, which
#      belongs to the host's operator commands. compose.pages-store.yml defines the custodian alone: its
#      permit helper runs on the host, so no workload there gets the Docker socket or the control
#      credential, and the helper's socket directory is bound read-only.
#
# Values built by CONCATENATION (`${OTHER:+literal}${OTHER2:+,literal}`) are DERIVED,
# not pass-throughs: the demo's bootstrap lists are assembled from the family ON
# markers. They are recognised as that form and still need a DECLARED_OVERRIDES entry.
#
# Scope: every environment name in the compose datapipelines service; DATAPIPELINES_*
# binds are checked against the app contract, and foreign names require explicit intent.
#
# Born 2026-09-02 (051 §B); wired into `./gradlew build` by 075 (T119) — before that it
# ran only when someone remembered, and 074 shipped three keys with no pass-through.
# Self-test: scripts/compose-env-audit.sh --self-test doctors a temp copy and must exit 1.

set -euo pipefail
cd "$(dirname "$0")/.."

APP_YML="modules/app/src/main/resources/application.yml"
COMPOSE="deploy/compose.yml"
DEFAULTS_ENV="deploy/env/defaults.env"
SECRETS_EXAMPLE="deploy/secrets.env.example"
LOCAL_BUILD="deploy/compose.local-build.yml"
PAGES_STORE="deploy/compose.pages-store.yml"

# Extract the declarations from the two local, immutable image IDs. This uses
# only the operator-visible files, independently of the application decoder.
pages_intersection() {
  local first=$1 second=$2 target=$3 image index=0
  [[ $first != "$second" ]] || { echo "Two distinct builds required" >&2; return 2; }
  for image in "$first" "$second"; do
    docker run --name "$APP_COMPOSE_PROJECT-inventory-$index" --label "pages.fixture=$APP_COMPOSE_PROJECT" \
      --network none --read-only --entrypoint cat "$image" /app/datapipelines.jar >"build-$index.jar"
    echo "Inventory $index image=$image"
    index=$((index + 1))
  done
  python3 - "$target" <<'PY'
import hashlib
import io
import json
from pathlib import Path
import sys
import zipfile


def inventory(index):
    with zipfile.ZipFile(f"build-{index}.jar") as boot:
        pages, = [path for path in boot.namelist() if path.startswith("BOOT-INF/lib/pages-") and path.endswith(".jar")]
        with zipfile.ZipFile(io.BytesIO(boot.read(pages))) as module:
            raw = module.read("co/datapipelines/pages/build-capabilities.json")
    body = json.loads(raw)
    print(f"Build {index} sha256={hashlib.sha256(raw).hexdigest()} {body}")
    return body


def common_ranges(left, right):
    common = {}
    for name in sorted(left.keys() & right.keys()):
        low = max(left[name][0], right[name][0])
        high = min(left[name][1], right[name][1])
        if low <= high:
            common[name] = [low, high]
    return common


first, second = inventory(0), inventory(1)
fleet = {"catalogIds": sorted(set(first["catalogIds"]) & set(second["catalogIds"]))}
for field in ("schemas", "writers"):
    fleet[field] = common_ranges(first[field], second[field])
encoded = json.dumps(fleet, separators=(",", ":")).encode()
digest = hashlib.sha256(encoded).hexdigest()
print(f"Independent intersection sha256={digest} {encoded.decode()}")
Path(sys.argv[1]).write_bytes(encoded)
Path("expected.sha256").write_text(digest + "\n")
PY
}

# Use the rendered pod's image, policy and file projection. The database, proxy,
# secret inputs and loopback mapping belong to the disposable local stack.
pages_chart_inputs() {
  local helm=$1 chart=$2 path=${3:-} digest=${4:-}
  local -a args=(--set existingSecret=isolated --set-string "image.repository=${IMAGE_TAG%:*}" --set-string "image.tag=${IMAGE_TAG##*:}")
  if [[ -n $path ]]; then
    args+=(--set pages.admissionMode=stock --set pages.fleetConfigMap=checked-pages
      --set-string "pages.fleetCapabilitiesFile=$path" --set-string "pages.fleetCapabilitiesSha256=$digest")
  fi
  "$helm" template dp "$chart" "${args[@]}" >release.yaml
  python3 - "$LOCAL_BUILD" "$IMAGE_TAG" "$path" <<'PY'
import json
from pathlib import Path
import sys
import yaml

overlay, image, path = sys.argv[1:]
pods = [doc["spec"]["template"]["spec"] for doc in yaml.safe_load_all(Path("release.yaml").read_text())
        if doc and doc["kind"] == "Deployment"]
pod, = [spec for spec in pods if any(c["image"] == image for c in spec["containers"])]
app, = [c for c in pod["containers"] if c["image"] == image]
inputs = [entry for entry in app["env"] if entry["name"].startswith("DP_PAGES_")]
policy = {entry["name"]: entry["value"] for entry in inputs}
if len(inputs) != len(policy) or bool(path) != bool(policy):
    sys.exit("Ambiguous rendered admission policy")
mounts = [mount for mount in app["volumeMounts"] if mount["name"] == "pages-fleet"]
volumes = [volume for volume in pod["volumes"] if volume["name"] == "pages-fleet"]
target = Path(overlay)
model = yaml.safe_load(target.read_text())
service = model["services"]["datapipelines"]
service["image"] = app["image"]
service["environment"].update(policy)
if path:
    mount, = mounts
    volume, = volumes
    config = volume["configMap"]
    if config["name"] != "checked-pages" or config["items"] != [{"key": "inventory.json", "path": mount["subPath"]}]:
        sys.exit("Wrong chart inventory projection")
    if not mount["readOnly"] or mount["mountPath"] != path:
        sys.exit("Unexpected chart mount")
    service["volumes"] = [{"type": "bind", "source": path, "target": mount["mountPath"], "read_only": mount["readOnly"]}]
elif mounts or volumes:
    sys.exit("Unexpected virgin Pages mount")
target.write_text(json.dumps(model))
print("Rendered admission inputs:", sorted(policy))
PY
}

# Opt-in packaged stock control. Supply a fresh project, loopback port and locally built image.
# Keep the database for inspection. The ordinary static audit never starts Docker.
pages_stock_boot() (
  set -euo pipefail
  local project=${APP_COMPOSE_PROJECT:?} port=${APP_HOST_PORT:?} image=${IMAGE_TAG:?}
  [[ $project =~ ^dp[0-9]+[b-z][a-z0-9]*$ && $port =~ ^127\.0\.0\.1:[1-9][0-9]{3,4}$ ]] ||
    { echo "Expected a fresh Pages lane project and loopback port" >&2; exit 2; }
  case ${PAGES_PENDING_CONTROLS:-0} in
    0) ;;
    1|receiver|retained|pins|upgrade|writer|races|budget|reverse|deadline)
      [[ -n ${PAGES_PEER_IMAGE:-} ]] || { echo "Admission checks need a peer image" >&2; exit 2; }
      ;;
    *) echo "Unknown Pages boot group" >&2; exit 2 ;;
  esac
  local volumes containers networks expected
  volumes=$(docker volume ls -q --filter "name=$project")
  containers=$(docker ps -aq --filter "label=com.docker.compose.project=$project")
  networks=$(docker network ls -q --filter "label=com.docker.compose.project=$project")
  [[ -z $volumes$containers$networks ]] || { echo "Project already in use" >&2; exit 2; }
  expected=$(docker image inspect "$image" --format '{{.Id}}')
  # Both upstream images declare VOLUME even for the one-shot role initializer.
  # Name those otherwise anonymous mounts in a private copy of the launcher inputs.
  local fixture
  fixture=$(mktemp -d)
  trap 'rm -rf -- "$fixture"' EXIT
  cp app.sh "$fixture/"
  mkdir "$fixture/deploy"
  ln -s "$PWD"/deploy/{env,postgres,sample-data,secrets.env,secrets.env.example,compose.yml,compose.pages-fleet.yml} "$fixture/deploy/"
  cp "$LOCAL_BUILD" "$fixture/$LOCAL_BUILD"
  cd "$fixture"
  cat >>"$LOCAL_BUILD" <<'YAML'
  postgres-roles:
    volumes:
      - role-data:/var/lib/postgresql/data
  redis:
    volumes:
      - redis-data:/data
volumes:
  role-data:
    name: ${COMPOSE_PROJECT_NAME:?}-role-data
  redis-data:
    name: ${COMPOSE_PROJECT_NAME:?}-redis-data
YAML
  # Keep the daemon defaults intact when its automatic bridge pool is full.
  # Only this launcher's private project receives the explicitly allocated range.
  if [[ -n ${PAGES_FIXTURE_SUBNET:-} ]]; then
    python3 - "$PAGES_FIXTURE_SUBNET" <<'PY'
from ipaddress import IPv4Network
import json
import subprocess
import sys

subnet = IPv4Network(sys.argv[1])
if not subnet.subnet_of(IPv4Network("10.0.0.0/8")) or subnet.prefixlen != 27:
    sys.exit("Expected a single private /27")
routes = json.loads(subprocess.check_output(["ip", "-4", "-j", "route", "show", "table", "all"]))
if any(subnet.overlaps(IPv4Network(row["dst"], strict=False)) for row in routes if row.get("dst", "default") != "default"):
    sys.exit("Conflicting route for the proposed rehearsal subnet")
PY
    cat >>"$LOCAL_BUILD" <<'YAML'
networks:
  default:
    ipam:
      config:
        - subnet: ${PAGES_FIXTURE_SUBNET:?}
YAML
  fi
  if [[ -n ${1:-} ]]; then
    pages_chart_inputs "$1" "$2"
  fi
  docker compose -p "$project" -f "$COMPOSE" -f "$LOCAL_BUILD" --env-file "$DEFAULTS_ENV" \
    --env-file deploy/secrets.env config --format json | python3 -c '
import json, sys
model = json.load(sys.stdin)
project, image = sys.argv[1:]
if model["name"] != project or model["services"]["datapipelines"]["image"] != image:
    sys.exit("Wrong project or image")
for key, volume in model["volumes"].items():
    if volume.get("external") or volume["name"] != project + "-" + key:
        sys.exit("Unexpected rendered volume: " + key)
for key, value in model["services"]["datapipelines"]["environment"].items():
    if key.startswith("DP_PAGES_") and value is not None:
        sys.exit("Expected virgin stock without admission inputs: " + key)
' "$project" "$image"
  trap './app.sh --stop >/dev/null && rm -rf -- "$fixture"' EXIT
  # The launcher can print a first-login credential. Keep stdout private.
  ./app.sh --start --no-build >/dev/null
  local app database id name
  containers=$(docker ps -aq --filter "label=com.docker.compose.project=$project")
  for id in $containers; do
    volumes=$(docker inspect "$id" --format '{{range .Mounts}}{{if eq .Type "volume"}}{{println .Name}}{{end}}{{end}}')
    for name in $volumes; do
      [[ $name == "$project-"* ]] || { echo "Unexpected mounted volume" >&2; exit 1; }
      echo "$id $name"
    done
  done
  app=$(docker ps -q --filter "label=com.docker.compose.project=$project" --filter label=com.docker.compose.service=datapipelines)
  database=$(docker ps -q --filter "label=com.docker.compose.project=$project" --filter label=com.docker.compose.service=postgres)
  [[ $(docker inspect "$app" --format '{{.Image}}') == "$expected" ]]
  # Compose preserves unresolved pass-through names in Config.Env. Check PID 1 directly.
  docker exec "$app" sh -c 'test -r /proc/1/environ && cat /proc/1/environ' |
    python3 -c 'import sys
entries = sys.stdin.buffer.read().split(b"\0")
if not any(entry.startswith(b"PATH=") for entry in entries):
    sys.exit("Cannot verify process environment")
if any(entry.startswith(b"DP_PAGES_") for entry in entries):
    sys.exit("Unexpected Pages override in virgin process")'
  verify_pages_stock "$database" "$port" "$expected" virgin

  if [[ -n ${PAGES_PEER_IMAGE:-} ]]; then
    local peer path digest
    peer=$(docker image inspect "$PAGES_PEER_IMAGE" --format '{{.Id}}')
    path=$fixture/intersection.json
    pages_intersection "$expected" "$peer" "$path"
    read -r digest <expected.sha256
    chmod 0444 "$path"
    ./app.sh --stop >/dev/null
    if [[ -n ${1:-} ]]; then
      pages_chart_inputs "$1" "$2" "$path" "$digest"
    else
      export DP_PAGES_ADMISSION_MODE=stock
      export DP_PAGES_FLEET_CAPABILITIES_FILE="$path"
      export DP_PAGES_FLEET_CAPABILITIES_SHA256="$digest"
    fi
    ./app.sh --start --no-build >/dev/null
    app=$(docker ps -q --filter "label=com.docker.compose.project=$project" --filter label=com.docker.compose.service=datapipelines)
    [[ $(docker inspect "$app" --format '{{.Image}}') == "$expected" ]]
    docker inspect "$app" --format '{{json .Mounts}}' | python3 -c '
import json, sys
path = sys.argv[1]
matches = [m for m in json.load(sys.stdin) if m["Destination"] == path]
if len(matches) != 1 or matches[0]["Source"] != path or matches[0]["RW"]:
    sys.exit("Fleet mount differs from the operator input")' "$path"
    docker exec "$app" cat "$path" | cmp - "$path"
    docker exec "$app" cat /proc/1/environ | python3 -c '
import sys
actual = {item for item in sys.stdin.buffer.read().split(b"\0") if item.startswith(b"DP_PAGES_")}
expected = {b"DP_PAGES_ADMISSION_MODE=stock",
            b"DP_PAGES_FLEET_CAPABILITIES_FILE=" + sys.argv[1].encode(),
            b"DP_PAGES_FLEET_CAPABILITIES_SHA256=" + sys.argv[2].encode()}
if actual != expected:
    sys.exit("Process differs from the operator stock inputs")' "$path" "$digest"
    verify_pages_stock "$database" "$port" "$expected" pinned
    if [[ ${PAGES_PENDING_CONTROLS:-0} != 0 ]]; then
      pages_pending_controls "$app" "$database" "$project" "$path"
    fi
  fi
)

# Reboot the launcher's effective configuration from identical database copies.
# Use a private environment file for secrets, never argv, and verify the child's actual inputs.
pages_pending_controls() {
  python3 - "$1" "$2" "$3" "$4" <<'PY'
import hashlib
import io
import json
import os
from pathlib import Path
import select
import subprocess
import zipfile
import sys
import time
import urllib.error
import urllib.request
import uuid

app, database, project, checked = sys.argv[1:]
mode = "DP_PAGES_ADMISSION_MODE"
file_key = "DP_PAGES_FLEET_CAPABILITIES_FILE"
pin = "DP_PAGES_FLEET_CAPABILITIES_SHA256"
directory = Path.cwd()
inventory = Path(checked)
baseline = inventory.read_bytes()
pending = directory / "pending"
pending.mkdir(mode=0o755)
(pending / "V999982__admission_control.sql").write_text("SELECT 1;\n")


def docker(*args, data=None):
    result = subprocess.run(["docker", *args], input=data, capture_output=True, timeout=90)
    if result.returncode:
        sys.exit(f"Failed fixture operation: {args[0]} ({result.returncode})")
    return result.stdout.decode().strip()


def query(statement, db=None):
    command = 'psql -XAt -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "${1:-$POSTGRES_DB}"'
    return docker("exec", "-i", database, "sh", "-c", command, "history", db or "", data=statement.encode())


def history(db):
    return query("SELECT row_to_json(h) FROM flyway_schema_history h ORDER BY installed_rank;", db)


def environment(container):
    return dict(entry.split("=", 1) for entry in json.loads(docker("inspect", container, "--format", "{{json .Config.Env}}"))
                if "=" in entry)


def probe(port):
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/ready", timeout=1) as result:
            return result.status == 200 and json.load(result).get("status") == "UP"
    except (urllib.error.URLError, TimeoutError, ConnectionError):
        return False



def private_probes(port, root, address, version, digest, token=None, marker=None):
    import http.client
    base_path = f"/pages-admin/{root}/pages"
    tree = f"/api/system/v1/workspaces/{root}/pages/tree"
    sample = f"{base_path}/{address}/sample?version={version}&hash={digest}"
    paths = [tree, tree + "/search?q=Fixture", base_path, f"{base_path}/{address}", sample]
    if not token:
        paths.extend([base_path, "/api/v1/promotion/push"])
    for index, path in enumerate(paths):
        connection = http.client.HTTPConnection("127.0.0.1", int(port), timeout=5 if token else 0.4)
        try:
            headers = {"Accept": "text/html" if index in (2, 3, 4) else "application/json"}
            if token:
                headers["Cookie"] = "dp_session=" + token
            write = index >= 5
            if write:
                headers["Content-Type"] = "application/json"
            connection.request("POST" if write else "GET", path, b"{}" if write else None, headers)
            response = connection.getresponse()
            data = response.read()
            if token:
                if response.status != 200 or (index == 4 and marker.encode() not in data):
                    sys.exit(f"Viewer control failed at {index}: HTTP {response.status}")
            elif 200 <= response.status < 300 or any(value in data for value in (b"Synthetic", b"Welcome", b"Fixture")):
                sys.exit(f"Refused replica admitted request {index}")
        except (OSError, http.client.HTTPException):
            if token:
                raise
        finally:
            connection.close()


def human_user_sql(user_id, email, display_name, is_admin=False):
    directory_id = uuid.uuid4()
    admin_literal = "true" if is_admin else "false"
    return (
        "INSERT INTO public.auth_identities"
        "(id,normalized_email,side,local_account_id,state,ever_active,generation,revision) "
        f"VALUES ('{directory_id}','{email}','system','{user_id}','ACTIVE',TRUE,"
        "nextval('public.auth_directory_generation_seq'),1);\n"
        "INSERT INTO users(id,email,display_name,provider,provider_subject,is_active,is_admin,"
        "kind,auth_identity_id,auth_identity_side) "
        f"VALUES ('{user_id}','{email}','{display_name}','test','{user_id}',TRUE,{admin_literal},"
        f"'human','{directory_id}','system');"
    )


def authorize_viewer(db, workspace):
    import base64
    import hmac
    identity = uuid.uuid4()
    sign_in = uuid.uuid4()
    email = f"{identity}@example.invalid"
    query(f"""
        {human_user_sql(identity, email, "Viewer", is_admin=False)}
        INSERT INTO workspace_members(workspace_id,user_id,role) VALUES ('{workspace}','{identity}','viewer');
        INSERT INTO member_authenticators(member_id,status,secret_sealed,encryption_key_version,epoch,last_accepted_step,enrolled_at)
        VALUES ('{identity}','ACTIVE',decode('01'||repeat('00',31),'hex'),1,1,0,now());
        INSERT INTO oauth_system_ceremonies(id,member_id,origin,login_method,factor_epoch,created_at,expires_at)
        VALUES ('{sign_in}','{identity}','https://audit.example','pwd',1,now(),now() + interval '8 hours');
    """, db)
    def encode(value):
        return base64.urlsafe_b64encode(value).rstrip(b"=")
    now = int(time.time())
    claims = dict(sub=str(identity), email=email, name="Viewer", iss="datapipelines", iat=now, exp=now+3600,
                  active_workspace=f"boot-{workspace}", mfa_at=now, mfa_epoch=1, primary_at=now,
                  sign_in=str(sign_in))
    signed = encode(b'{"alg":"HS256","typ":"JWT"}') + b"." + encode(json.dumps(claims).encode())
    key = base64.b64decode(base["DATAPIPELINES_JWT_SECRET"])
    return (signed + b"." + encode(hmac.digest(key, signed, "sha256"))).decode()


def observe(container, diagnostic, post_migration, sample=None):
    deadline = time.monotonic() + 150
    samples = 0
    # Docker drops the published mapping on exit. Capture it once while starting
    # so a refusal between the state and readiness probes still reaches the verdict.
    port = docker("port", container, "8080/tcp").split(":")[-1]
    while time.monotonic() < deadline:
        state = json.loads(docker("inspect", container, "--format", "{{json .State}}"))
        if not state["Running"]:
            if not diagnostic or not state["ExitCode"] or state["OOMKilled"]:
                sys.exit("Unexpected process exit")
            logs = docker("logs", container)
            migrated = "Successfully applied" in logs
            if diagnostic not in logs or migrated != post_migration:
                sys.exit("Wrong migration phase or diagnostic: " + diagnostic)
            if post_migration and logs.index("Successfully applied") >= logs.index(diagnostic):
                sys.exit("Admission decision preceded migration")
            return samples
        samples += 1
        if sample and diagnostic:
            private_probes(port, *sample)
        if probe(port):
            if diagnostic:
                sys.exit("Refused process reached readiness")
            return samples
        time.sleep(0.4)
    sys.exit("Startup outcome missing")


base = environment(app)
image = docker("inspect", app, "--format", "{{.Image}}")
network, = json.loads(docker("inspect", app, "--format", "{{json .NetworkSettings.Networks}}"))
if network != project + "_default" or base[mode] != "stock" or base[file_key] != checked:
    sys.exit("Unverified parent")
if hashlib.sha256(baseline).hexdigest() != base[pin]:
    sys.exit("Parent digest mismatch")
original = query("SELECT current_database();")
owner = query("SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = current_database();")
if any(not name.isidentifier() or not name.isascii() for name in (original, owner)):
    sys.exit("Unexpected fixture database or owner")
docker("stop", app)
before = history(original)
if not before or "999982" in before:
    sys.exit("Missing private baseline or fixture already applied")


def change_resource(case: str) -> Path:
    """Keep every other entry, including the Spring Boot loader and stored library compression."""
    replacement = directory / (case + ".jar")
    with zipfile.ZipFile("build-0.jar") as source, zipfile.ZipFile(replacement, "w") as target:
        pages, = [name for name in source.namelist() if name.startswith("BOOT-INF/lib/pages-") and name.endswith(".jar")]
        for entry in source.infolist():
            data = source.read(entry)
            if entry.filename == pages:
                modified = io.BytesIO()
                with zipfile.ZipFile(io.BytesIO(data)) as module, zipfile.ZipFile(modified, "w") as out:
                    if module.namelist().count(resource) != 1:
                        sys.exit("No unique packaged declaration")
                    for item in module.infolist():
                        if item.filename != resource:
                            out.writestr(item, module.read(item))
                        elif case == "invalid":
                            out.writestr(item, b"{}")
                data = modified.getvalue()
            target.writestr(entry, data)
    replacement.chmod(0o444)
    return replacement


# Seed the storage boundary directly. A receiver cannot author these rows.
# Each clone contains only the family under test, with one retained identity.
def seed_receiver(db: str, case: str) -> None:
    workspace, actor, design, operation = (uuid.uuid4() for _ in range(4))
    page = {"name": "About", "site": "community", "route": "/about", "title": "About us",
            "metadata": {"description": "Who we are", "index": True}, "layout": "single-column@1",
            "theme": {"preset": "light"}, "access_policy": "public-directory",
            "slots": {"main": [{"id": "intro", "component": "heading@1", "props": {"text": "Welcome"}}]},
            "parameters": {}, "bindings": {}}
    shape = {"name": "Entry", "fields": [{"id": "label", "label": "Label", "type": "STRING", "nullable": False}],
             "projections": {"public": ["label"], "editor": ["label"]}}
    family = "shape" if case == "draft_shape" else "page"
    body = shape if family == "shape" else page
    name = body["name"]
    canonical = json.dumps(body, separators=(",", ":"), sort_keys=True)
    digest = hashlib.sha256(canonical.encode()).hexdigest()
    # All SQL payloads are bounded fixture literals. Keep this invariant explicit.
    if "'" in canonical:
        sys.exit("Unexpected quote in receiver fixture")
    query(f"""
        INSERT INTO workspaces(id,name,display_name) VALUES ('{workspace}','boot-{workspace}','Receiver');
        {human_user_sql(actor, f"{actor}@example.invalid", "Writer", is_admin=True)}
    """, db)
    if case == "staged":
        payload = json.dumps({"definition": body, "version": 1, "pins": []}, sort_keys=True, separators=(",", ":")).encode()
        checksum = hashlib.sha256(payload).hexdigest()
        query(f"""
            INSERT INTO promotion_receive(workspace_id,operation_id,peer_actor_id,peer_key_id,target_deployment,plan_sha256)
            VALUES ('{workspace}','{operation}','{actor}','fixture','receiver','{checksum}');
            INSERT INTO promotion_receipt(workspace_id,operation_id,step_id,family,format_version,payload_sha256,receipt_bytes)
            VALUES ('{workspace}','{operation}',1,'page',1,'{checksum}',decode('01','hex'));
            INSERT INTO promotion_staged_version(workspace_id,family,canonical_identity,logical_name,display_name,version,
                portable_bytes,body_hash,format_version,pins_json,local_requirements_json,impact_facts_json,
                source_operation_id,source_step_id)
            VALUES ('{workspace}','page','{len(name)}:{name}','{name}','{name}',1,decode('{payload.hex()}','hex'),
                '{digest}',1,'[]','[]','{{}}','{operation}',1);
        """, db)
        return
    status = "DRAFT" if case.startswith("draft_") else "RELEASED"
    timestamp = "NULL" if status == "DRAFT" else "now()"
    query(f"""
        INSERT INTO {family}s(workspace_id,id,name,next_version) VALUES ('{workspace}','{design}','{name}',2);
        INSERT INTO {family}_versions(workspace_id,object_id,version,status,schema_format,body_json,body_hash,pins_json,
            requirements_json,created_by,released_at)
        VALUES ('{workspace}','{design}',1,'{status}',1,'{canonical}','{digest}','[]','[]','{actor}',{timestamp});
    """, db)


def receiver_state(db: str) -> str:
    return query("""SELECT
        (SELECT count(*) FROM page_versions WHERE status='DRAFT'),
        (SELECT count(*) FROM shape_versions WHERE status='DRAFT'),
        (SELECT count(*) FROM page_versions WHERE status='RELEASED'),
        (SELECT count(*) FROM promotion_staged_version WHERE family='page'),
        (SELECT count(*) FROM pages),(SELECT count(*) FROM shapes);""", db)


def private_snapshot(db: str) -> str:
    # Independent cross-connection readback of every ordinary, pointer, pin and inbound row.
    tables = ("pages", "shapes", "page_versions", "shape_versions", "promotion_staged_version",
              "promotion_receive", "promotion_receipt")
    rows = [query(f"SELECT row_to_json(t) FROM {table} t ORDER BY row_to_json(t)::text;", db) for table in tables]
    return hashlib.sha256(json.dumps(rows).encode()).hexdigest()


def enrollment_inputs(marker: Path) -> dict[str, str]:
    prefix = "datapipelines.pages."
    return {mode: "enrolled", prefix + "installation-id": str(uuid.uuid4()),
            prefix + "witness-target": json.dumps({"kind": "directory", "path": "/private-marker"}),
            prefix + "enrollment-file": str(marker)}


def stock_metadata(settings: dict[str, str], db: str) -> None:
    """Use the exact packaged Flyway and private logins to build the provider baseline."""
    local = directory / "stock"
    local.mkdir(mode=0o755)
    libraries = local / "lib"
    libraries.mkdir(mode=0o755)
    with zipfile.ZipFile("build-0.jar") as source:
        for entry in source.namelist():
            if entry.startswith("BOOT-INF/lib/") and entry.endswith(".jar"):
                dest = libraries / Path(entry).name
            elif entry.startswith("BOOT-INF/classes/db/migration/") and entry.endswith(".sql"):
                dest = local / "db" / "migration" / Path(entry).name
            else:
                continue
            dest.parent.mkdir(parents=True, exist_ok=True)
            with dest.open("xb") as target:
                target.write(source.read(entry))
            dest.chmod(0o444)
    helper = local / "Stock.java"
    helper.write_text("""
import java.util.Map;
import org.flywaydb.core.Flyway;

/** Upgrade setup only. The application under test starts without this class on its classpath. */
public final class Stock {
    public static void main(String[] arguments) {
        Flyway.configure()
            .dataSource(System.getenv("SPRING_DATASOURCE_URL"), System.getenv("SPRING_FLYWAY_USER"),
                        System.getenv("SPRING_FLYWAY_PASSWORD"))
            .locations("classpath:db/migration")
            .placeholders(Map.of("runtimeRole", System.getenv("SPRING_DATASOURCE_USERNAME")))
            .target("77").load().migrate();
    }
}
""")
    subprocess.run(["javac", "-proc:none", "-cp", str(libraries / "*"), str(helper)], check=True, timeout=60)
    (local / "Stock.class").chmod(0o444)
    env = directory / "migration.env"
    with env.open("xb") as out:
        for key in ("SPRING_DATASOURCE_URL", "SPRING_DATASOURCE_USERNAME", "SPRING_FLYWAY_USER", "SPRING_FLYWAY_PASSWORD"):
            if any(ch in settings[key] for ch in ("\n", "\r")):
                sys.exit("Unsafe migration environment")
            out.write((key + "=" + settings[key] + "\n").encode())
    try:
        docker("run", "--name", project + "-baseline", "--label", "pages.fixture=" + project, "--network", network,
               "--env-file", str(env), "--mount", f"type=bind,src={local},dst=/stock,readonly",
               "--entrypoint", "java", image, "-cp", "/stock:/stock/lib/*", "Stock")
    finally:
        env.unlink()
    rows = query("SELECT version || ':' || checksum FROM flyway_schema_history WHERE version IS NOT NULL AND success "
                 "ORDER BY installed_rank;", db).splitlines()
    expected = sorted(int(f.name.split("__")[0][1:]) for f in (local / "db/migration").glob("V*__*.sql")
                      if int(f.name.split("__")[0][1:]) <= 77)
    if [int(row.split(":")[0]) for row in rows] != expected or expected[-1] != 77:
        sys.exit("Pre-Pages migration set differs from the packaged stock history")
    if query("SELECT to_regclass('public.pages') IS NULL AND to_regclass('public.shapes') IS NULL;", db) != "t":
        sys.exit("Pages tables exist before upgrade")
    print("Verified stock through V77", len(rows), hashlib.sha256("|".join(rows).encode()).hexdigest(), flush=True)


from functools import cache


@cache
def command_fixture() -> Path:
    """Compile a private client against image bytes. The production application has no write route."""
    local = directory / "command"
    local.mkdir(mode=0o755)
    with zipfile.ZipFile("build-0.jar") as archive:
        for path in archive.namelist():
            if path.endswith("/") or not path.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/")):
                continue
            relative = Path(path).relative_to("BOOT-INF")
            if ".." in relative.parts:
                sys.exit("Unexpected class path")
            target = local / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            with target.open("xb") as stream:
                stream.write(archive.read(path))
            target.chmod(0o444)
    client = local / "PrivateSave.java"
    client.write_text("""
import co.datapipelines.DatapipelinesApplication;
import co.datapipelines.application.pages.DesignCommands;
import co.datapipelines.application.pages.DesignEdit;
import co.datapipelines.pages.DesignAddress;
import co.datapipelines.pages.DesignKind;
import co.datapipelines.pages.ExpectedDesign;
import co.datapipelines.pages.PagesErrorCodes;
import co.datapipelines.typesystem.DatapipelinesException;
import co.datapipelines.typesystem.guard.WriterBusy;
import org.springframework.boot.SpringApplication;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

/** Isolated writer peer. Nothing here is part of a shipped classpath or a servlet. */
public final class PrivateSave {
    public static void main(String[] args) throws Exception {
        try (var context = SpringApplication.run(DatapipelinesApplication.class, "--server.port=0")) {
            var real = context.getBean(DesignCommands.class);
            var workspace = UUID.fromString(args[0]);
            var actor = UUID.fromString(args[1]);
            var page = new DesignAddress(workspace, DesignKind.PAGE, UUID.fromString(args[2]));
            if (args[3].startsWith("release:")) {
                var head = real.release(page, new ExpectedDesign(1, args[3].substring(8), 1L), actor);
                System.out.println("PRIVATE_RELEASE " + head.getRevision());
                return;
            }
            var edit = new DesignEdit(page, actor, args[3].equals("new") ? null : args[3]);
            var body = Files.readAllBytes(Path.of("/body.json"));
            if (args.length > 4) {
                var gate = Path.of("/tmp/go");
                System.out.println("PRIVATE_READY " + ProcessHandle.current().pid());
                long end = System.nanoTime() + 90_000_000_000L;
                while (!Files.isRegularFile(gate)) {
                    if (System.nanoTime() > end) throw new IllegalStateException("Missing save signal");
                    Thread.sleep(50);
                }
            }
            try {
                var saved = real.save(edit, body);
                System.out.println("PRIVATE_COMMIT " + saved.getRevision());
            } catch (DatapipelinesException refusal) {
                if (PagesErrorCodes.INSTANCE.status(refusal.getCode()) != 409) throw refusal;
                if (refusal.getCode().equals("page.incompatible") && refusal.getMessage().contains("schemas.page@2")) {
                    System.out.println("PRIVATE_REFUSAL 409 page.incompatible schemas.page@2");
                } else if (refusal.getCode().equals("page.release.busy") && WriterBusy.MESSAGE.equals(refusal.getMessage())
                    && refusal.getDetails().equals(Map.of("lock_wait_seconds", Integer.parseInt(args[4])))) {
                    System.out.println("PRIVATE_REFUSAL 409 page.release.busy lock_wait_seconds=" + args[4]);
                } else {
                    throw refusal;
                }
            }
        }
    }
}
""")
    subprocess.run(["javac", "-proc:none", "-cp", f"{local}/classes:{local}/lib/*", str(client)], check=True, timeout=60)
    return local


class DeploymentSession:
    """Keep one operator backend live across peer terminations, readiness and final readback."""
    def __init__(self, db: str):
        self.db = db
        self.process = None

    def __enter__(self):
        self.process = subprocess.Popen(["docker", "exec", "-i", database, "sh", "-c",
                                         'exec psql -XqAt -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$1"', "fence", self.db],
                                        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
        self.pid = int(self.execute("SELECT pg_backend_pid()"))
        return self

    def execute(self, sql: str, timeout: int = 10) -> str:
        self.process.stdin.write(sql + ";\n")
        self.process.stdin.flush()
        if not select.select([self.process.stdout], [], [], timeout)[0]:
            sys.exit("Operator statement did not answer within the fixture deadline")
        line = self.process.stdout.readline()
        if not line:
            sys.exit("Operator connection closed")
        return line.strip()

    def __exit__(self, *exc):
        self.process.stdin.close()
        try:
            self.process.wait(timeout=10)
        finally:
            self.process.stdout.close()


def await_blocker(db: str, blocker: int, fragment: str, exclude=0) -> int:
    """Observe a real SQL wait, never infer a blocked peer from a delayed response."""
    limit = time.monotonic() + 12
    while time.monotonic() < limit:
        victim = query(f"""SELECT pid FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock'
                           AND pid<>{exclude} AND {blocker}=ANY(pg_blocking_pids(pid)) AND query ILIKE '%{fragment}%';""", db)
        if victim.isdecimal():
            print("backend", victim, "blocked by", blocker, fragment, flush=True)
            return int(victim)
        time.sleep(0.07)
    sys.exit("No PostgreSQL wait observed: " + fragment)


def inventory_admission(session, maximum: int) -> bool:
    """Independent read under the deployment lock, including staged bytes and rollback candidates."""
    rows = session.execute("""
        SELECT json_build_object(
            'ordinary', (SELECT coalesce(json_agg(json_build_array(schema_format,body_hash,body_json)),'[]') FROM page_versions),
            'overlay', (SELECT coalesce(json_agg(json_build_array(format_version,body_hash,
                          convert_from(portable_bytes,'UTF8')::jsonb->'definition')),'[]')
                        FROM promotion_staged_version WHERE family='page'))
    """)
    state = json.loads(rows)
    formats = []
    for version, digest, body in state["ordinary"] + state["overlay"]:
        expected = hashlib.sha256(json.dumps(body, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        if expected != digest or version != (2 if "demo" in body else 1):
            sys.exit("Operator could not decode a retained version")
        formats.append(version)
    if not formats:
        sys.exit("Operator admission would be vacuous")
    if state["overlay"]:
        proof = session.execute("""
            WITH origins AS (
                SELECT workspace_id,pins_json FROM page_versions
                  WHERE status='RELEASED' AND version=1
                UNION ALL
                SELECT workspace_id,pins_json FROM promotion_staged_version WHERE family='page'
            )
            SELECT count(*),count(h.object_id) FROM origins o CROSS JOIN LATERAL jsonb_array_elements(o.pins_json) pin
              LEFT JOIN shapes s ON s.workspace_id=o.workspace_id AND s.name=pin->>'name'
              LEFT JOIN shape_versions h ON h.workspace_id=s.workspace_id AND h.object_id=s.id
                AND h.version=(pin->>'version')::integer AND h.body_hash=pin->>'digest' AND h.status='RELEASED'
        """)
        if proof != "2|2":
            sys.exit("An ordinary rollback or staged pin failed exact resolution")
    print("Admission under fence", session.pid, "formats", sorted(formats), "proposed", maximum, flush=True)
    return max(formats) <= maximum



def seed_private(db):
    workspace, actor, design, operation = (uuid.uuid4() for _ in range(4))
    query(f"""
        INSERT INTO workspaces(id,name,display_name) VALUES ('{workspace}','boot-{workspace}','Receiver');
        {human_user_sql(actor, f"{actor}@example.invalid", "Private writer", is_admin=True)}
    """, db)
    entry = {"name": "FaqEntry", "fields": [
        {"id": name, "label": name.title(), "type": "STRING", "nullable": False} for name in ("question", "answer")],
        "projections": {"public": ["question", "answer"], "editor": ["question", "answer"]}}
    canonical = json.dumps(entry, sort_keys=True, separators=(",", ":"))
    digest = hashlib.sha256(canonical.encode()).hexdigest()
    query(f"""
        INSERT INTO shapes(workspace_id,id,name,next_version) VALUES ('{workspace}','{design}','FaqEntry',2);
        INSERT INTO shape_versions(workspace_id,object_id,version,status,schema_format,body_json,body_hash,pins_json,
            requirements_json,created_by,released_at)
        VALUES ('{workspace}','{design}',1,'RELEASED',1,'{canonical}','{digest}','[]','[]','{actor}',now());
        UPDATE shapes SET current_version=1 WHERE id='{design}';
    """, db)
    token = authorize_viewer(db, workspace)
    return workspace, actor, operation, token


def stage_copy(db, workspace, actor, operation, address):
    raw = query(f"SELECT body_json,pins_json,body_hash FROM page_versions WHERE object_id='{address}' AND version=1;", db)
    body, pins, _ = raw.split("|")
    if len(json.loads(pins)) != 1:
        sys.exit("Expected exactly one rollback pin")
    definition = json.loads(body)
    definition["name"] = "Overlay"
    definition["route"] = "/overlay"
    def compact(value):
        return json.dumps(value, sort_keys=True, separators=(",", ":"))

    portable = [dict(family=pin["family"], name=pin["name"], version=pin["version"], body_hash=pin["digest"])
                for pin in json.loads(pins)]
    payload = compact(dict(definition=definition, version=1, pins=portable)).encode()
    checksum = hashlib.sha256(payload).hexdigest()
    staged_hash = hashlib.sha256(compact(definition).encode()).hexdigest()
    query(f"""
        INSERT INTO promotion_receive(workspace_id,operation_id,peer_actor_id,peer_key_id,target_deployment,plan_sha256)
        VALUES ('{workspace}','{operation}','{actor}','fixture','receiver','{checksum}');
        INSERT INTO promotion_receipt(workspace_id,operation_id,step_id,family,format_version,payload_sha256,receipt_bytes)
        VALUES ('{workspace}','{operation}',1,'page',2,'{checksum}',decode('01','hex'));
        INSERT INTO promotion_staged_version(workspace_id,family,canonical_identity,logical_name,display_name,version,
            portable_bytes,body_hash,format_version,pins_json,local_requirements_json,impact_facts_json,
            source_operation_id,source_step_id)
        VALUES ('{workspace}','page','7:Overlay','Overlay','Overlay',1,decode('{payload.hex()}','hex'),
            '{staged_hash}',2,'{pins}','[]','{{}}','{operation}',1);
    """, db)


def writer_controls(fixture=None) -> None:
    location = command_fixture()
    db = "admission_writes_" + str(uuid.uuid4()).replace("-", "")
    query(f'CREATE DATABASE "{db}" OWNER "{owner}" TEMPLATE "{original}";', "postgres")
    workspace, actor, page = (uuid.uuid4() for _ in range(3))
    query(f"""
        INSERT INTO workspaces(id,name,display_name) VALUES ('{workspace}','private-{workspace}','Private');
        {human_user_sql(actor, f"{actor}@example.invalid", "Fixture", is_admin=True)}
    """, db)
    fleet = json.loads(baseline)
    for group in ("schemas", "writers"):
        if fleet[group]["page"] != [1, 2]:
            sys.exit("Expected a format-2-capable local writer")
        fleet[group]["page"] = [1, 1]
    narrow = json.dumps(fleet, separators=(",", ":")).encode()
    static = {"name": "Fixture", "site": "community", "route": "/fixture", "title": "Fixture",
              "metadata": {"description": "Private", "index": True}, "layout": "single-column@1",
              "theme": {"preset": "light"}, "access_policy": "public-directory",
              "slots": {"main": [{"id": "intro", "component": "heading@1", "props": {"text": "Welcome"}}]},
              "parameters": {}, "bindings": {}}
    sampled = dict(static, demo={"inputs": {}, "rows": {}})
    def launch(case, address, body, fleet_bytes, digest, seconds):
        private = directory / case
        private.mkdir(mode=0o755)
        save = private / "body.json"
        save.write_bytes(json.dumps(body).encode())
        save.chmod(0o444)
        mounted = private / "fleet.json"
        mounted.write_bytes(fleet_bytes)
        mounted.chmod(0o444)
        inputs = base.copy()
        inputs["SPRING_DATASOURCE_URL"] = inputs["SPRING_DATASOURCE_URL"].replace("/" + original, "/" + db)
        inputs[pin] = hashlib.sha256(fleet_bytes).hexdigest()
        if seconds:
            inputs["DATAPIPELINES_RELEASE_DEPENDENCIES_LOCK_WAIT_SECONDS"] = str(seconds)
        env = directory / "command.env"
        with env.open("xb") as stream:
            stream.write("".join(k + "=" + v + "\n" for k, v in inputs.items()).encode())
        try:
            child = docker("create", "--name", project + "-" + case, "--label", "pages.fixture=" + project,
                           "--network", network, "--env-file", str(env), "--mount", f"type=bind,src={location},dst=/command,readonly",
                           "--mount", f"type=bind,src={save},dst=/body.json,readonly",
                           "--mount", f"type=bind,src={mounted},dst={checked},readonly", "--entrypoint", "java", image, "-cp",
                           "/command:/command/classes:/command/lib/*", "PrivateSave", str(workspace), str(actor), str(address), digest, *([str(seconds)] if seconds else []))
        finally:
            env.unlink()
        if environment(child) != inputs:
            sys.exit("Unexpected writer inputs")
        running.add(child)
        docker("start", child)
        if seconds:
            deadline = time.monotonic() + 75
            while time.monotonic() < deadline:
                if "PRIVATE_READY 1" in docker("logs", child):
                    print(case, "outside service", child, "startup pin", inputs[pin], "budget", seconds, flush=True)
                    return child
                if docker("inspect", child, "--format", "{{.State.Running}}") != "true":
                    sys.exit("Writer exited before its command gate: " + case)
                time.sleep(0.3)
            sys.exit("Writer never reached its command gate")
        return child

    def stop_peer(child):
        if docker("inspect", child, "--format", "{{.State.Running}}") == "true":
            docker("stop", "--time", "3", child)
        if docker("inspect", child, "--format", "{{.State.Running}}") != "false":
            sys.exit("Peer still running")
        running.discard(child)

    def complete(child, case, verdict):
        try:
            if docker("wait", child) != "0":
                import re
                failures = re.findall(r"(?:Caused by: |Exception in thread .main. )([\w.]+)", docker("logs", child))
                sys.exit("Writer process failed: " + case + " " + str(failures[-4:]))
            records = [line for line in docker("logs", child).splitlines() if line.startswith("PRIVATE_")]
            if records and records[0] == "PRIVATE_READY 1":
                records = records[1:]
            if records != [verdict]:
                sys.exit("Unexpected command result for " + case + ": " + str(records))
            print(case, child, verdict, flush=True)
        finally:
            stop_peer(child)

    running = set()

    def command(case, body, fleet_bytes, digest, verdict):
        child = launch(case, page, body, fleet_bytes, digest, 0)
        print(case, "startup pin", hashlib.sha256(fleet_bytes).hexdigest(), flush=True)
        complete(child, case, verdict)

    def read_back(expected, version):
        row = query(f"SELECT schema_format,body_hash,body_json FROM page_versions WHERE object_id='{page}';", db)
        schema, digest, body = row.split("|", 2)
        if schema != str(version) or json.loads(body) != expected:
            sys.exit("Ordinary version differs")
        if digest != hashlib.sha256(json.dumps(expected, sort_keys=True, separators=(",", ":")).encode()).hexdigest():
            sys.exit("Stored digest differs from independent digest")
        return digest

    def signal(child):
        docker("exec", child, "touch", "/tmp/go")

    def check_grants(backend, elapsed):
        import re
        logs = subprocess.run(["docker", "logs", database], capture_output=True, check=True, timeout=15)
        grants = []
        # PostgreSQL's extended protocol prints the same argument at bind and execute.
        # Count only executed lock_timeout assignments on the replacement connection.
        assignment = False
        for line in (logs.stderr + logs.stdout).decode().splitlines():
            if f"[{backend}]" not in line:
                continue
            if "LOG:" in line:
                assignment = "execute " in line and "set_config('lock_timeout'" in line
            if assignment and "parameters:" in line:
                amount = re.search(r"\$1 = '(\d+)ms'", line)
                if amount:
                    grants.append(int(amount.group(1)))
                assignment = False
        if len(grants) < 2 or not 59000 <= grants[0] <= 60000 or not 0 < grants[1] <= 60000 - 1000 * elapsed + 150:
            sys.exit(f"Replacement did not carry its deadline to the workspace: {grants}")
        print("Replacement deadlines in ms", grants[:2], "elapsed before unlock", elapsed, flush=True)

    def races(order):
        nonlocal db
        first = uuid.uuid4()
        body = dict(static, name="Other", route="/other")
        complete(launch("seed_a", first, body, narrow, "new", 0), "seed_a", "PRIVATE_COMMIT 1")
        complete(launch("seed_b", page, static, narrow, "new", 0), "seed_b", "PRIVATE_COMMIT 1")
        old = read_back(static, 1)
        first_hash = query(f"SELECT body_hash FROM page_versions WHERE object_id='{first}';", db)
        def first_draft():
            return query(f"""SELECT p.revision,v.version,v.body_hash,v.pins_json FROM pages p
                             JOIN page_versions v ON v.object_id=p.id AND v.workspace_id=p.workspace_id
                             WHERE p.id='{first}' AND v.status='DRAFT' ORDER BY v.version;""", db)

        original_draft = first_draft()
        if not original_draft or first_hash not in original_draft:
            sys.exit("Missing first draft before rollout")
        preserved = private_snapshot(db)
        key = int("4450504147455332", 16)
        def assert_unchanged():
            if private_snapshot(db) != preserved or read_back(static, 1) != old:
                sys.exit("Independent observer found a partial save")

        def check_fence():
            flag = query(f"SELECT pg_try_advisory_lock({key});", db)
            if flag != "f":
                sys.exit("Another change could join before readmission")

        def retire(peer, session, pid):
            # A disconnected socket cannot wake a backend asleep on a PostgreSQL lock.
            # Cancel only the observed peer in this new database under this exact holder.
            if query(f"""SELECT pg_cancel_backend(pid) FROM pg_stat_activity
                          WHERE datname=current_database() AND pid={pid} AND wait_event_type='Lock'
                          AND {session.pid}=ANY(pg_blocking_pids(pid))
                          AND query ILIKE '%pg_advisory_xact_lock_shared%';""", db) != "t":
                sys.exit("Operator cannot cancel the identified waiting command")
            stop_peer(peer)
            if query(f"SELECT count(*) FROM pg_stat_activity WHERE pid={pid};", db) != "0":
                sys.exit("Retired transaction survived shutdown")
            assert_unchanged()
            check_fence()
            print("Retired, rollback independently visible with operator still fenced", pid, preserved, flush=True)

        if order == "deadline":
            # The first wait consumes most of the three-second bound. A fresh allowance
            # at the workspace would keep this process waiting well beyond four seconds.
            with DeploymentSession(db) as fence, DeploymentSession(db) as row:
                peer = launch("cumulative", page, sampled, baseline, old, 3)
                row.execute(f"BEGIN; SELECT id FROM workspaces WHERE id='{workspace}' FOR NO KEY UPDATE")
                fence.execute(f"SELECT pg_advisory_lock({key})")
                begin = time.monotonic()
                signal(peer)
                backend = await_blocker(db, fence.pid, "pg_advisory_xact_lock_shared")
                target = time.monotonic() + 1.7
                while time.monotonic() < target:
                    check_fence()
                    time.sleep(0.08)
                if fence.execute(f"SELECT pg_advisory_unlock({key})") != "t":
                    sys.exit("Original deployment operator lost the fence")
                if await_blocker(db, row.pid, "FOR NO KEY UPDATE") != backend:
                    sys.exit("Writer changed backend between guard points")
                second = time.monotonic()
                bound = begin + 6
                while query(f"SELECT count(*) FROM pg_locks WHERE pid={backend} AND NOT granted;", db) != "0":
                    if time.monotonic() >= bound:
                        sys.exit("Second wait exceeded its independent fixture cap")
                    time.sleep(0.05)
                elapsed = time.monotonic() - begin
                if not 2.8 <= elapsed < 4.25 or time.monotonic() - second >= 2.3:
                    sys.exit("The second guard did not inherit the original deadline")
                print("One deadline", backend, "both waits", elapsed, "second wait", time.monotonic() - second, flush=True)
                complete(peer, "cumulative", "PRIVATE_REFUSAL 409 page.release.busy lock_wait_seconds=3")
                assert_unchanged()
                row.execute("ROLLBACK; SELECT 1")
            return

        if order == "budget":
            busy = "PRIVATE_REFUSAL 409 page.release.busy lock_wait_seconds=1"
            with DeploymentSession(db) as authority:
                authority.execute(f"SELECT pg_advisory_lock({key})")
                rushed = launch("rushed", page, sampled, baseline, old, 1)
                competitor = launch("contender", first, dict(body, title="Contested"), baseline, first_hash, 1)
                started = time.monotonic()
                signal(rushed)
                waiter = await_blocker(db, authority.pid, "pg_advisory_xact_lock_shared")
                signal(competitor)
                contender = await_blocker(db, authority.pid, "pg_advisory_xact_lock_shared", waiter)
                if waiter == contender:
                    sys.exit("Both attempts reported the same writer")
                deadline = time.monotonic() + 6
                while query(f"SELECT count(*) FROM pg_locks WHERE pid={waiter} AND NOT granted;", db) != "0":
                    if time.monotonic() > deadline:
                        sys.exit("Busy refusal missed the guard budget")
                    time.sleep(0.05)
                elapsed = time.monotonic() - started
                if elapsed < 0.85 or elapsed > 4:
                    sys.exit("Unexpected timeout duration")
                print("Writer wait", waiter, elapsed, flush=True)
                complete(rushed, "rushed", busy)
                complete(competitor, "contender", busy)
                if first_draft() != original_draft:
                    sys.exit("Second writer changed the old draft")
                assert_unchanged()
                check_fence()
                if not inventory_admission(authority, 2) or authority.execute(f"SELECT pg_advisory_unlock({key})") != "t":
                    sys.exit("Failed to reopen compatible fleet")
                command("after_busy", sampled, baseline, old, "PRIVATE_COMMIT 2")
                print("Retry digest", read_back(sampled, 2), flush=True)
            return

        if order == "reverse":
            with DeploymentSession(db) as operator:
                client = launch("downgrade_peer", page, sampled, baseline, old, 60)
                operator.execute(f"SELECT pg_advisory_lock({key})")
                signal(client)
                pid = await_blocker(db, operator.pid, "pg_advisory_xact_lock_shared")
                retire(client, operator, pid)
                assert_unchanged()
                check_fence()
                if not inventory_admission(operator, 1) or operator.execute(f"SELECT pg_advisory_unlock({key})") != "t":
                    sys.exit("Expected readable format 1")
            command("retry_narrow", sampled, narrow, old, "PRIVATE_REFUSAL 409 page.incompatible schemas.page@2")
            assert_unchanged()
            eligible = dict(static, title="Still compatible")
            command("eligible", eligible, narrow, old, "PRIVATE_COMMIT 2")
            refreshed = read_back(eligible, 1)
            # Isolate writer-first on a new copy still requiring only format 1.
            prior = db
            db = "writer_first"
            query(f'CREATE DATABASE "{db}" OWNER "{owner}" TEMPLATE "{prior}";', "postgres")
            client = launch("writer_first", page, sampled, baseline, refreshed, 60)
            with DeploymentSession(db) as hold, DeploymentSession(db) as operator:
                hold.execute(f"BEGIN; SELECT id FROM workspaces WHERE id='{workspace}' FOR NO KEY UPDATE")
                signal(client)
                writer = await_blocker(db, hold.pid, "FOR NO KEY UPDATE")
                operator.process.stdin.write(f"SELECT pg_advisory_lock({key}) IS NOT NULL;\n")
                operator.process.stdin.flush()
                if await_blocker(db, writer, "pg_advisory_lock") != operator.pid:
                    sys.exit("Wrong downgrade process waited")
                hold.execute("COMMIT; SELECT 1")
                if not select.select([operator.process.stdout], [], [], 10)[0] or not operator.process.stdout.readline().strip():
                    sys.exit("Downgrade never obtained the deployment lock")
                complete(client, "writer_first", "PRIVATE_COMMIT 3")
                read_back(sampled, 2)
                if inventory_admission(operator, 1):
                    sys.exit("Downgrade cannot cover the new writer")
                check_fence()
                denied = launch("proposed_reader", first, body, narrow, first_hash, 0)
                try:
                    status = docker("wait", denied)
                    refusal = docker("logs", denied)
                    if status == "0" or "Pages admission refused retained for PAGE" not in refusal or "Tomcat started on port" in refusal:
                        sys.exit("Narrow reader entered service after the format-2 save")
                    print("Proposed reader stayed outside service", denied, flush=True)
                finally:
                    stop_peer(denied)
                check_fence()
                if not inventory_admission(operator, 2) or operator.execute(f"SELECT pg_advisory_unlock({key})") != "t":
                    sys.exit("Healthy writers remain excluded")
            return

        with DeploymentSession(db) as operator:
            prior = launch("old", first, dict(body, title="Before"), narrow, first_hash, 60)
            operator.execute(f"SELECT pg_advisory_lock({key})")
            signal(prior)
            waiting = await_blocker(db, operator.pid, "pg_advisory_xact_lock_shared")
            if operator.execute("SELECT count(*) FROM pg_locks WHERE pid=pg_backend_pid() AND locktype='advisory' AND granted") != "1":
                sys.exit("Rollout lock disappeared")
            docker("pause", prior)
            try:
                check_fence()
                if docker("inspect", prior, "--format", "{{.State.Paused}}") != "true":
                    sys.exit("Old peer escaped the stop barrier")
                if await_blocker(db, operator.pid, "pg_advisory_xact_lock_shared") != waiting:
                    sys.exit("Original transaction disappeared while the peer was paused")
                assert_unchanged()
            finally:
                docker("unpause", prior)
            retire(prior, operator, waiting)
            query(f'ALTER DATABASE "{db}" SET log_min_duration_statement = 0;', "postgres")
            replacement = launch("replacement", page, sampled, baseline, old, 60)
            start_wait = time.monotonic()
            signal(replacement)
            new_pid = await_blocker(db, operator.pid, "pg_advisory_xact_lock_shared")
            check_fence()
            if private_snapshot(db) != preserved:
                sys.exit("Save became visible before rollout")
            if not inventory_admission(operator, 2):
                sys.exit("Replacement cannot be admitted")
            with DeploymentSession(db) as row:
                row.execute(f"BEGIN; SELECT id FROM workspaces WHERE id='{workspace}' FOR NO KEY UPDATE")
                while time.monotonic() - start_wait < 1.5:
                    check_fence()
                    time.sleep(0.08)
                elapsed = time.monotonic() - start_wait
                if operator.execute(f"SELECT pg_advisory_unlock({key})") != "t":
                    sys.exit("Wrong deployment owner")
                if await_blocker(db, row.pid, "FOR NO KEY UPDATE") != new_pid:
                    sys.exit("Replacement changed transaction at the workspace")
                check_fence()
                check_grants(new_pid, elapsed)
                row.execute("COMMIT; SELECT 1")
            complete(replacement, "replacement", "PRIVATE_COMMIT 2")
            print("Replacement committed", new_pid, read_back(sampled, 2), flush=True)
            if not inventory_admission(operator, 2):
                sys.exit("Post-commit operator inventory mismatch")
        # Seed the format-2 rollback and staged samples after the old fleet has retired.
        # The replacement itself must be the first command that introduces format 2.
        materials = writer_controls((db, *seed_private(db)))
        with DeploymentSession(db) as reader:
            reader.execute(f"SELECT pg_advisory_lock({key})")
            if not inventory_admission(reader, 2) or reader.execute(f"SELECT pg_advisory_unlock({key})") != "t":
                sys.exit("Post-rollout reader inventory mismatch")
        boot("next_reader", source=db, private=materials)
        if read_back(sampled, 2) != query(f"SELECT body_hash FROM page_versions WHERE object_id='{page}' AND schema_format=2;", db):
            sys.exit("Next-reader digest differs")
        if first_draft() != original_draft:
            sys.exit("New reader changed the old draft")
        print("Original draft and pins still match", original_draft, flush=True)

    try:
        if not fixture and os.environ.get("PAGES_PENDING_CONTROLS") in ("races", "budget", "reverse", "deadline"):
            races(os.environ["PAGES_PENDING_CONTROLS"])
            return
        if fixture and len(fixture) == 3:
            db, workspace, actor = fixture
            command("approved_write", dict(static, name="Eligible", route="/eligible"), baseline, "new", "PRIVATE_COMMIT 1")
            return read_back(dict(static, name="Eligible", route="/eligible"), 1)
        if fixture:
            db, workspace, actor, operation, token = fixture
            saved = []
            for suffix in ("A", "B"):
                page = uuid.uuid4()
                body = {"name":"Faq","site":"community","route":"/questions","title":"Questions","metadata":{"description":"Synthetic questions","index":True},"layout":"single-column@1","theme":{"preset":"light"},"access_policy":"public-directory","slots":{"main":[{"id":"entries","component":"table@1","binding":"faq","props":{"caption":"Questions","columns":[{"field":"question","label":"Question"}]}}]},"parameters":{},"bindings":{"faq":{"type":"faq","records":"FaqEntry@1/public","cardinality":"many","required":True}},"demo":{"inputs":{},"rows":{"faq":[{"question":"Synthetic question 1347","answer":"Synthetic answer"}]}}}
                body.update(name="Fixture" + suffix, route="/fixture-" + suffix.lower())
                body["bindings"]["faq"]["records"] = "FaqEntry@1/public"
                marker = "Synthetic question " + suffix
                body["demo"]["rows"]["faq"][0]["question"] = marker
                command("fixture_" + suffix, body, baseline, "new", "PRIVATE_COMMIT 1")
                digest = read_back(body, 2)
                saved.append((workspace, page, 1, digest, token, marker))
                if suffix == "A":
                    command("release_a", body, baseline, "release:" + digest, "PRIVATE_RELEASE 2")
                    replacement = json.loads(json.dumps(body))
                    replacement["demo"]["rows"]["faq"][0]["question"] = "Synthetic current"
                    command("newer_a", replacement, baseline, "new", "PRIVATE_COMMIT 3")
                    retained = query(f"SELECT status,body_hash,pins_json FROM page_versions WHERE object_id='{page}' AND version=1;", db)
                    if not retained.startswith("RELEASED|" + digest + "|["):
                        sys.exit("Pinned rollback version was lost")
            stage_copy(db, workspace, actor, operation, saved[0][1])
            return saved
        command("initial", static, narrow, "new", "PRIVATE_COMMIT 1")
        old = read_back(static, 1)
        snapshot = private_snapshot(db)
        command("incompatible", sampled, narrow, old, "PRIVATE_REFUSAL 409 page.incompatible schemas.page@2")
        if private_snapshot(db) != snapshot:
            sys.exit("Incompatible edit changed the saved state")
        print("Refusal preserved snapshot", snapshot, flush=True)
        command("retry", sampled, baseline, old, "PRIVATE_COMMIT 2")
        print("Format 2 saved", read_back(sampled, 2), flush=True)
    finally:
        for child in tuple(running):
            stop_peer(child)


resource = "co/datapipelines/pages/build-capabilities.json"
def boot(case, diagnostic="", changes=None, content=baseline, packaged=None, pins=None, source=None, private=None):
    db = "admission_" + case.removeprefix("repair_")
    # TEMPLATE copies schema ownership, but defaults the new database owner to the cloning login.
    template = "template0" if case == "upgrade" else (source or original)
    if not case.startswith("repair_"):
        query(f'CREATE DATABASE "{db}" OWNER "{owner}" TEMPLATE "{template}";', "postgres")
    if not source and case != "upgrade" and history(db) != before:
        sys.exit("Database clone differs")
    receiver = {"draft_page": "1|0|0|0|1|0", "draft_shape": "0|1|0|0|0|1",
                "released": "0|0|1|0|1|0", "staged": "0|0|0|1|0|0"}.get(case)
    seed = {"enrolled": "released", "stock_peer": "released", "bad_retained": "released", "bad_staged": "staged"}.get(case, case)
    if seed in ("released", "staged"):
        receiver = "0|0|1|0|1|0" if seed == "released" else "0|0|0|1|0|0"
    if private:
        receiver = receiver_state(db)
    elif receiver:
        seed_receiver(db, seed)
        if receiver_state(db) != receiver:
            sys.exit("Unexpected initial receiver inventory")
    if case.startswith("repair_"):
        control = query("SELECT json_agg(row_to_json(t)) FROM page_versions t;", source)
        staged = query("SELECT encode(portable_bytes,'hex'),body_hash FROM promotion_staged_version WHERE family='page';", source)
        if case == "repair_bad_retained":
            ordinary, = [item for item in json.loads(control) if item["status"] == "RELEASED" and item["version"] == 1]
            canonical = json.dumps(ordinary["body_json"], sort_keys=True, separators=(",", ":"))
            if "'" in canonical:
                sys.exit("Unexpected character in the repair body")
            query(f"UPDATE page_versions SET body_json='{canonical}',body_hash='{ordinary['body_hash']}' "
                  f"WHERE object_id='{ordinary['object_id']}' AND version=1;", db)
        else:
            payload, digest = staged.split("|")
            query(f"UPDATE promotion_staged_version SET portable_bytes=decode('{payload}','hex'),body_hash='{digest}' "
                  "WHERE family='page';"
                  "UPDATE promotion_receipt SET payload_sha256=encode(sha256("
                  "(SELECT portable_bytes FROM promotion_staged_version WHERE family='page')),'hex') WHERE family='page';", db)
        if private_snapshot(db) != private_snapshot(source):
            sys.exit("Repair did not restore the same private inventory")
    if case.startswith("bad_retained"):
        invalid = json.dumps({"demo": {}}, separators=(",", ":"))
        query(f"UPDATE page_versions SET body_json='{invalid}',body_hash=encode(sha256(convert_to('{invalid}','UTF8')),'hex') "
              "WHERE status='RELEASED' AND version=1;", db)
    if case.startswith("bad_staged"):
        query("""UPDATE promotion_staged_version SET portable_bytes=convert_to('{}','UTF8'),
                 body_hash=encode(sha256(convert_to('{}','UTF8')),'hex');
                 UPDATE promotion_receipt SET payload_sha256=encode(sha256(convert_to('{}','UTF8')),'hex');""", db)
    snapshot = private_snapshot(db) if receiver else ""
    previous_history = history(db) if private else None
    settings = base.copy()
    url = "SPRING_DATASOURCE_URL"
    prefix, separator, query_string = settings[url].partition("?")
    if not prefix.endswith("/" + original):
        sys.exit("Unexpected metadata URL")
    settings[url] = prefix.rsplit("/", 1)[0] + "/" + db + separator + query_string
    settings["SPRING_FLYWAY_LOCATIONS"] = "classpath:db/migration,classpath:db/downgrade-barrier,filesystem:/pending"
    if case == "upgrade":
        del settings["SPRING_FLYWAY_LOCATIONS"]
        for key in (mode, file_key, pin):
            del settings[key]
        stock_metadata(settings, db)
    for key, value in (changes or {}).items():
        if value is None:
            del settings[key]
        else:
            settings[key] = value
    args = ["create", "--name", project + "-" + case, "--label", "pages.fixture=" + project, "--network", network,
            "--publish", "127.0.0.1::8080", "--mount", f"type=bind,src={pending},dst=/pending,readonly"]
    if pins:
        marker, inputs = pins
        settings.update(inputs)
        if case == "explicit_stock":
            settings[mode] = "stock"
        elif case == "implicit_stock":
            del settings[mode]
        args.extend(["--mount", f"type=bind,src={marker},dst={marker},readonly"])
    if packaged:
        args.extend(["--mount", f"type=bind,src={packaged},dst=/app/datapipelines.jar,readonly"])
    if content is not None:
        mounted = directory / (case + ".json")
        mounted.write_bytes(content)
        mounted.chmod(0o444)
        args.extend(["--mount", f"type=bind,src={mounted},dst={checked},readonly"])
    if any("\n" in value or "\r" in value for value in settings.values()):
        sys.exit("Unsafe environment file")
    env_file = directory / "child.env"
    with env_file.open("xb") as stream:
        stream.write("".join(key + "=" + value + "\n" for key, value in settings.items()).encode())
    try:
        child = docker(*args, "--env-file", str(env_file), image)
    finally:
        env_file.unlink()
    if environment(child) != settings:
        sys.exit("Effective child environment differs")
    try:
        docker("start", child)
        if pins:
            mounts = json.loads(docker("inspect", child, "--format", "{{json .Mounts}}"))
            bound, = [mount for mount in mounts if mount["Destination"] == str(marker)]
            if bound["Source"] != str(marker) or bound["RW"] or docker("exec", child, "cat", str(marker)) != "{}":
                sys.exit("Enrollment file is not the read-only test input")
            observed = docker("exec", child, "cat", "/proc/1/environ").split(chr(0))
            if any(key + "=" + value not in observed for key, value in settings.items()
                   if key.startswith(("datapipelines.pages.", "DP_PAGES_"))):
                sys.exit("PID 1 did not receive the enrollment inputs")
        elif case == "stock_peer":
            if any(name.startswith("datapipelines.pages.") for name in settings):
                sys.exit("Stock control received an enrollment pin")
        samples = observe(child, diagnostic, bool(receiver), private[0][:4] if private else None)
        if private:
            if diagnostic:
                logs = docker("logs", child)
                if previous_history == history(db):
                    sys.exit("Missing fresh migration before the refusal")
                if not samples or "Tomcat started on port" in logs or "Started DatapipelinesApplication" in logs:
                    sys.exit("A refused process admitted its listener")
                if "HikariPool-2" in logs or "Started content pool" in logs or "Pages listener admitted" in logs:
                    sys.exit("Content pool or Pages listener was admitted")
                print(case, "private probes", samples, "migration before refusal", flush=True)
            else:
                port = docker("port", child, "8080/tcp").split(":")[-1]
                executions = "SELECT count(*) FROM pipeline_executions;"
                initial = query(executions, db)
                for sample in private:
                    private_probes(port, *sample)
                    if query(executions, db) != initial:
                        sys.exit("Saved sample started a pipeline execution")
                print(case, "viewer read both private samples", flush=True)
        if case in ("explicit_stock", "implicit_stock"):
            logs = docker("logs", child)
            conflict = next(line for line in logs.splitlines() if diagnostic in line)
            if any(key not in conflict or settings[key] in logs for key in settings if key.startswith("datapipelines.pages.")):
                sys.exit("Missing pin name or disclosed enrollment value")
        after = history(db)
        if receiver and (receiver_state(db) != receiver or private_snapshot(db) != snapshot):
            sys.exit("Ordinary or staged visibility changed")
        if case == "upgrade":
            migration = query("SELECT script,checksum,success FROM flyway_schema_history WHERE version='82';", db)
            if not migration.startswith("V82__") or not migration.endswith("|t") or "999982" in after:
                sys.exit("No successful Pages upgrade through the real application initializer")
            print("upgrade", child, "probes", samples, "history", hashlib.sha256(after.encode()).hexdigest(), migration, flush=True)
            return
        if diagnostic and not receiver:
            if not samples or after != before:
                sys.exit("Missing probes or changed migration history")
        elif not query("SELECT success FROM flyway_schema_history WHERE version = '999982';", db) == "t":
            sys.exit("Pending migration did not run")
        print(case, child, "probes", samples, "history", hashlib.sha256(after.encode()).hexdigest(),
              diagnostic or "V999982 applied and ready", receiver or "", snapshot, flush=True)
    finally:
        if docker("inspect", child, "--format", "{{.State.Running}}") == "true":
            docker("stop", child)


def pinned_inputs():
    marker = directory / "protected-marker"
    marker.write_bytes(b"{}")
    marker.chmod(0o444)
    return marker, enrollment_inputs(marker)


if os.environ.get("PAGES_PENDING_CONTROLS") in ("writer", "races", "budget", "reverse", "deadline"):
    writer_controls()
elif os.environ.get("PAGES_PENDING_CONTROLS") == "upgrade":
    boot("upgrade", content=None)
    upgraded = "admission_upgrade"
    samples = writer_controls((upgraded, *seed_private(upgraded)))
    boot("upgraded_copy", source=upgraded, private=samples)
elif os.environ.get("PAGES_PENDING_CONTROLS") == "pins":
    enrollment = pinned_inputs()
    for case in ("explicit_stock", "implicit_stock"):
        boot(case, mode + " conflicts with configured enrollment pins", pins=enrollment)
    boot("control")
elif os.environ.get("PAGES_PENDING_CONTROLS") == "retained":
    retained_db = "private_inventory"
    query(f'CREATE DATABASE "{retained_db}" OWNER "{owner}" TEMPLATE "{original}";', "postgres")
    identity = seed_private(retained_db)
    private = writer_controls((retained_db, *identity))
    boot("enrolled", mode + " enrolled requires the unavailable participant verifier",
         pins=pinned_inputs(), source=retained_db, private=private)
    boot("approved", source=retained_db, private=private)
    print("Eligible stock write", writer_controls(("admission_approved", *identity[:2])), flush=True)
    boot("stock_peer")
    for case, location in (("bad_retained", "retained"), ("bad_staged", "promotion_staged_version")):
        boot(case, f"Pages admission refused {location} for PAGE", source=retained_db, private=private)
        boot("repair_" + case, source=retained_db, private=private)
    boot("released")
    boot("staged")
elif os.environ.get("PAGES_PENDING_CONTROLS") == "receiver":
    disabled = {"DATAPIPELINES_DEPLOYMENT_AUTHORING_ENABLED": "false"}
    boot("draft_page", "- page: About", disabled)
    boot("draft_shape", "- shape: Entry", disabled)
    boot("released", changes=disabled)
    boot("staged", changes=disabled)
else:
    boot("control")
    boot("unknown", mode + " must be stock or enrolled", {mode: "unknown"})
    missing = ", ".join("datapipelines.pages." + name for name in ("installation-id", "witness-target", "enrollment-file"))
    boot("incomplete", mode + " requires missing enrollment settings: " + missing, {mode: "enrolled"})
    narrow = json.loads(baseline)
    for section in ("schemas", "writers"):
        narrow[section]["page"] = [1, 1]
    boot("substitution", pin + " does not match", content=json.dumps(narrow).encode())
    pair = file_key + " requires an absolute path"
    boot("malformed", pair, {pin: "wrong"})
    boot("unpaired_file", pair, {pin: None})
    boot("unpaired_digest", pair, {file_key: None})
    wide = json.loads(baseline)
    wide["writers"]["page"][1] += 1
    over = json.dumps(wide).encode()
    boot("overstated", "Invalid or unsupported " + file_key, {pin: hashlib.sha256(over).hexdigest()}, over)
    boot("absent", "Cannot read " + file_key, content=None)
    boot("missing", "Invalid classpath:/" + resource, packaged=change_resource("missing"))
    boot("invalid", "Invalid classpath:/" + resource, packaged=change_resource("invalid"))
    boot("restored")
if history(original) != before:
    sys.exit("Reference history changed")
PY
}

verify_pages_stock() {
  local database=$1 port=$2 expected=$3 mode=$4
  local migration
  migration=$(docker exec -i "$database" sh -c 'psql -XAt -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' \
    <<<"SELECT script, checksum, success FROM flyway_schema_history WHERE version = '82';")
  [[ $migration =~ ^V82__page_and_shape_designs\.sql\|-?[0-9]+\|t$ ]]
  curl --fail --silent --show-error --max-time 5 "http://$port/ready" |
    python3 -c 'import json, sys; sys.exit(json.load(sys.stdin).get("status") != "UP")'
  echo "$mode stock ready project=$APP_COMPOSE_PROJECT port=$port image=$expected migration=$migration"
}
if [[ ${1:-} == --pages-project-guard ]]; then
  # Stop at the first image lookup. Even a broken project check cannot reach the daemon.
  # shellcheck source=scripts/lib/docker-stub.sh
  source scripts/lib/docker-stub.sh
  work=$(mktemp -d)
  trap 'rm -rf -- "$work"' EXIT
  write_docker_stub "$work/bin/docker" "$work/calls" <<'FAKE'
case "$1 $2" in
  'volume ls'|'ps -aq'|'network ls')
    if [[ $1 == "$occupied" ]]; then echo occupied; fi
    exit 0 ;;
esac
FAKE
  export PATH="$work/bin:$PATH" IMAGE_TAG=guard PAGES_PENDING_CONTROLS=0
  export occupied
  lane=1349
  fresh=dp${lane}b
  loopback=127.0.0.1:9350
  probe_project() {
    local status=0
    : >"$work/calls"
    APP_COMPOSE_PROJECT=$1 APP_HOST_PORT=$2 bash "$0" --pages-stock-boot >"$work/result" 2>&1 || status=$?
    if [[ $status != "$3" ]] || ! grep -Fq "$4" "$work/result"; then
      echo "Unexpected refusal for '$1' on $2 (occupied=${occupied:-none}, exit $status)" >&2
      exit 1
    fi
  }
  invalid='Expected a fresh Pages lane project and loopback port'
  occupied=
  for name in dp "dp$lane" "dp${lane}a" "dp$lane-b" "dp${lane}B" dpb "x$fresh" datapipelines 'two words'; do
    probe_project "$name" "$loopback" 2 "$invalid"
    [[ ! -s $work/calls ]]
  done
  for port in 8350 0.0.0.0:9350 127.0.0.1:80; do
    probe_project "$fresh" "$port" 2 "$invalid"
    [[ ! -s $work/calls ]]
  done
  for name in "$fresh" "dp$((lane - 1))zu" dp7c; do
    probe_project "$name" "$loopback" 97 'docker-stub:'
    [[ $(head -n 1 "$work/calls") == "volume ls -q --filter name=$name" ]] ||
      { echo "Missing first volume check for $name" >&2; exit 1; }
  done
  for occupied in volume ps network; do
    probe_project "$fresh" "$loopback" 2 'Project already in use'
    diff -u - "$work/calls" <<LISTINGS
volume ls -q --filter name=$fresh
ps -aq --filter label=com.docker.compose.project=$fresh
network ls -q --filter label=com.docker.compose.project=$fresh
LISTINGS
  done
  exit 0
fi
if [[ ${1:-} == --pages-mode-guard ]]; then
  # Even a broken validator must not be able to start a service from this check.
  # shellcheck source=scripts/lib/docker-stub.sh
  source scripts/lib/docker-stub.sh
  work=$(mktemp -d)
  trap 'rm -rf -- "$work"' EXIT
  write_docker_stub "$work/bin/docker" "$work/calls" </dev/null
  while IFS='|' read -r input message; do
    if env "$input" APP_COMPOSE_PROJECT=pagesmodeguard APP_HOST_PORT=127.0.0.1:39152 PATH="$work/bin:$PATH" \
      ./app.sh --start --no-build >"$work/result" 2>&1 </dev/null; then
      echo "Launcher accepted $input" >&2
      exit 1
    fi
    grep -F "$message" "$work/result"
    [[ ! -s $work/calls ]] || { echo "Launcher reached Docker before refusing $input" >&2; exit 1; }
  done <<'REFUSED'
DP_PAGES_ADMISSION_MODE=unknown|DP_PAGES_ADMISSION_MODE must be stock or enrolled
DP_PAGES_STORE_JVM_TMPDIR=/var/tmp|DP_PAGES_STORE_JVM_TMPDIR belongs to the host's operator commands and is refused on Compose
DP_PAGES_STORE_JVM_TMPDIR=|DP_PAGES_STORE_JVM_TMPDIR belongs to the host's operator commands and is refused on Compose
REFUSED
  exit 0
fi
if [[ ${1:-} == --pages-stock-boot ]]; then
  pages_stock_boot "${@:2}"
  exit 0
fi
if [[ "${1:-}" == "--self-test" ]]; then
  tmp=$(mktemp -d)
  trap 'rm -rf "$tmp"' EXIT
  mkdir -p "$tmp/modules/app/src/main/resources" "$tmp/deploy/env" "$tmp/scripts"
  cp scripts/compose-env-audit.sh "$tmp/scripts/compose-env-audit.sh"
  cp "$APP_YML" "$tmp/$APP_YML"
  cp "$COMPOSE" "$tmp/$COMPOSE"
  cp "$DEFAULTS_ENV" "$tmp/$DEFAULTS_ENV"
  cp "$SECRETS_EXAMPLE" "$tmp/$SECRETS_EXAMPLE"
  cp "$LOCAL_BUILD" "$tmp/$LOCAL_BUILD"
  cp "$PAGES_STORE" "$tmp/$PAGES_STORE"
  # One defect per check class: a removed pass-through line (1), a diverged default (2),
  # a foreign literal without an allowlist entry (3), a line the app never binds (4), a
  # variable dropped from defaults.env (5), a drifted commented mirror (6), and a posture
  # key given a `${VAR:-}` default instead of the valueless form (7), a refused JVM
  # loader variable (8), an unlisted foreign environment name (9), a renderer-input
  # default the app does not ship, outside the service block (10), and the renderer's
  # anchor carrying an unknown name / missing one of the six (11), and the renderer run as
  # root with a local-build image that is not the app's (12). A locale default that
  # consumes an explicit empty value exercises (13).
  python3 - "$tmp/$COMPOSE" "$tmp/$DEFAULTS_ENV" "$tmp/$SECRETS_EXAMPLE" "$tmp/$LOCAL_BUILD" <<'PY'
import sys, re
p, defaults, secrets_example, local_build = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
t = open(p).read()
origins = "${DATAPIPELINES_AUTH_GOOGLE_APPROVED_ORIGINS-https://oauth2.googleapis.com,https://www.googleapis.com,https://openidconnect.googleapis.com}"
assert t.count(origins) == 1, "expected one unset-only Google origins expansion"
t = t.replace(origins, origins.replace("-https", ":-https", 1))
locale = "${DATAPIPELINES_ORG_LOCALE-en-US}"
assert t.count(locale) == 1, "expected one unset-only locale expansion"
t = t.replace(locale, "${DATAPIPELINES_ORG_LOCALE:-en-US}")
# Class 12: the renderer given root, and its local-build image diverged from the app's.
t = re.sub(r"(?m)^(  egress-config:\n)", r'\g<1>    user: "0"\n', t, count=1)
lb = open(local_build).read()
lb = re.sub(r"(?ms)^(  egress-config:\n.*?^    image: ).*?$", r"\g<1>ghcr.io/datapipelines/datapipelines:1.0.0", lb, count=1)
open(local_build, "w").write(lb)
t = t.replace("DATAPIPELINES_AUDIT_RETENTION_DAYS:-365", "DATAPIPELINES_AUDIT_RETENTION_DAYS:-7")
t = t.replace("      DATAPIPELINES_ORG_WEEK_START: ${DATAPIPELINES_ORG_WEEK_START:-monday}\n", "")
# Class 10: the RENDERER ANCHOR's max-age default (line-anchored to the 2-space
# indent — the app service's own 6-space pass-through must stay untouched), since
# #862 replaced the inline config with the anchored renderer environment.
t = re.sub(r"(?m)^  (DATAPIPELINES_LAKE_READS_EGRESS_MAX_AGE_SECONDS: \$\{DATAPIPELINES_LAKE_READS_EGRESS_MAX_AGE_SECONDS:-)960\}$",
           r"  \g<1>20}", t)
# Class 11: the renderer's anchor carries a name it must not (and loses PATH_STYLE,
# so the renderer and the app would diverge on it) — one replacement, two failures.
t = re.sub(r"(?m)^  DATAPIPELINES_LAKE_S3_PATH_STYLE: \$\{DATAPIPELINES_LAKE_S3_PATH_STYLE:-false\}$",
           "  DATAPIPELINES_LAKE_STORAGE_PATH_STYLE: ${DATAPIPELINES_LAKE_STORAGE_PATH_STYLE:-false}", t)
t = t.replace("      DATAPIPELINES_AUTH_COOKIE_SECURE:\n",
              "      DATAPIPELINES_AUTH_COOKIE_SECURE: ${DATAPIPELINES_AUTH_COOKIE_SECURE:-}\n")
# INSIDE the service's environment block. Appending it at EOF put it outside the block
# the audit parses, so checks 3 and 4 never fired and the self-test was green on 1/2/5
# alone (found 2026-09-06 by printing the doctored run's failures instead of its exit code
# — MISTAKES.md: a guard that cannot go red is not a guard).
t = t.replace("      DATAPIPELINES_UI_THEME: ${DATAPIPELINES_UI_THEME:-dark}\n",
              "      DATAPIPELINES_MADE_UP_KEY: hard-coded\n"
              "      LOADER_PATH: ${LOADER_PATH:-/app/lib}\n"
              "      MADE_UP_FOREIGN: x\n")
open(p, "w").write(t)
e = open(defaults).read()
e = re.sub(r"^DATAPIPELINES_ORG_TIMEZONE=.*\n", "", e, flags=re.M)
open(defaults, "w").write(e)
s = open(secrets_example).read()
s = s.replace("# DATAPIPELINES_UI_THEME=dark", "# DATAPIPELINES_UI_THEME=drifted")
open(secrets_example, "w").write(s)
PY
  status=0
  output=$(cd "$tmp" && bash scripts/compose-env-audit.sh 2>&1) || status=$?
  printf '%s\n' "$output"
  if [[ "$status" -ne 1 ]]; then
    echo "SELF-TEST FAILED: doctored audit exited $status, expected 1" >&2; exit 1
  fi
  if ! grep -q '^  8 ' <<< "$output" || ! grep -q '^  9 ' <<< "$output" || ! grep -q '^  10 ' <<< "$output" \
     || ! grep -q '^  11 ' <<< "$output" || [[ $(grep -c '^  12 ' <<< "$output") -ne 2 ]] \
     || ! grep -q '^  13 DATAPIPELINES_ORG_LOCALE ' <<< "$output" \
     || ! grep -q '^  14 DATAPIPELINES_AUTH_GOOGLE_APPROVED_ORIGINS ' <<< "$output"; then
    echo "SELF-TEST FAILED: missing an expected diagnostic from checks 8 through 14" >&2; exit 1
  fi
  # Class 15, one file at a time: only the reader reference differs, then the restored copy passes.
  for doctored in "$COMPOSE" "$LOCAL_BUILD"; do
    cp "$doctored" "$tmp/original"
    cp "$COMPOSE" "$tmp/$COMPOSE"
    cp "$DEFAULTS_ENV" "$tmp/$DEFAULTS_ENV"
    cp "$SECRETS_EXAMPLE" "$tmp/$SECRETS_EXAMPLE"
    cp "$LOCAL_BUILD" "$tmp/$LOCAL_BUILD"
    python3 - "$tmp/$doctored" <<'PY'
import re, sys
path = sys.argv[1]
text = open(path).read()
doctored, count = re.subn(r"(?ms)^(  pages-enrollment-reader:\n.*?^    image: ).*?$", r"\g<1>ghcr.io/datapipelines/other-build:1", text, count=1)
assert count == 1, "expected one pages-enrollment-reader image line"
open(path, "w").write(doctored)
PY
    status=0
    output=$(cd "$tmp" && bash scripts/compose-env-audit.sh 2>&1) || status=$?
    if [[ $status -ne 1 || $(grep -c '^  [0-9]' <<< "$output") -ne 1 ]] || ! grep -q "^  15 $doctored: " <<< "$output"; then
      printf '%s\n' "$output"
      echo "SELF-TEST FAILED: a reader image change in $doctored alone was not identified by check 15" >&2; exit 1
    fi
    cp "$tmp/original" "$tmp/$doctored"
    if ! (cd "$tmp" && bash scripts/compose-env-audit.sh >/dev/null 2>&1); then
      echo "SELF-TEST FAILED: the restored reader reference in $doctored did not pass" >&2; exit 1
    fi
    echo "self-test: check 15 identified the reader image change in $doctored and passed restored"
  done
  # Class 16, one change at a time on otherwise shipped files, then restored.
  while IFS='|' read -r file anchor planted; do
    python3 - "$tmp/$file" "$anchor" "$planted" <<'PY'
import sys
path = sys.argv[1]
anchor, planted = (argument.replace("\\n", "\n") for argument in sys.argv[2:])
text = open(path).read()
assert text.count(anchor) == 1, f"expected one {anchor!r}"
open(path, "w").write(text.replace(anchor, planted))
PY
    status=0
    output=$(cd "$tmp" && bash scripts/compose-env-audit.sh 2>&1) || status=$?
    if [[ $status -ne 1 || $(grep -c '^  [0-9]' <<< "$output") -ne 1 ]] || ! grep -q "^  16 $file: " <<< "$output"; then
      printf '%s\n' "$output"
      echo "SELF-TEST FAILED: '$planted' in $file was not identified by check 16 alone" >&2; exit 1
    fi
    cp "$file" "$tmp/$file"
  done <<PLANTS
$PAGES_STORE|      DP_PAGES_PERMIT_SOCKET: |      DP_PAGES_STORE_JVM_TMPDIR: /tmp\n      DP_PAGES_PERMIT_SOCKET: 
$PAGES_STORE|  pages-wal-custodian:|  pages-permit-helper:\n    image: x\n  pages-wal-custodian:
$PAGES_STORE|      - pages-wal-spool:|      - /run/docker.sock:/run/docker.sock:ro\n      - pages-wal-spool:
$PAGES_STORE|        target: /run/dp-pages/permit\n        read_only: true|        target: /run/dp-pages/permit
$PAGES_STORE|      DP_PAGES_PERMIT_SOCKET: |      DP_PAGES_PERMIT_CONTROL_DIR: /control\n      DP_PAGES_PERMIT_SOCKET: 
PLANTS
  (cd "$tmp" && bash scripts/compose-env-audit.sh >/dev/null) || { echo "SELF-TEST FAILED: the restored overlay did not pass" >&2; exit 1; }
  echo "self-test: check 16 identified all five overlay changes and passed restored"
  bash scripts/compose-env-audit.sh --pages-mode-guard
  echo "self-test OK: doctored compose correctly fails the audit"; exit 0
fi

python3 - "$APP_YML" "$COMPOSE" "$DEFAULTS_ENV" "$SECRETS_EXAMPLE" "$LOCAL_BUILD" "$PAGES_STORE" <<'PY'
import glob, re, sys

app_yml, compose, defaults_env, secrets_example, local_build, pages_store = sys.argv[1:7]

# The app's env contract: every DATAPIPELINES_* placeholder application.yml binds,
# with its shipped default ('' when the placeholder carries none or an empty one).
bound = {}
for name, default in re.findall(r"\$\{(DATAPIPELINES_[A-Z0-9_]+)(?::([^}]*))?\}", open(app_yml).read()):
    # A NESTED fallback chain (`${VAR:${other.property:}}`) is not a declaration of VAR's
    # default — it is one reader falling back to another property. 075's
    # `spring.profiles.active` is the only such line: the variable's real default is declared
    # where the app BINDS it (`datapipelines.posture`), further down this same file. Taking
    # the chain's text as a default would report every compose line as diverged.
    if default and default.startswith("${"):
        continue
    bound.setdefault(name, default or "")

# The compose `datapipelines` service environment.
t = open(compose).read()
svc = re.search(r"^  datapipelines:\n.*?^    environment:\n(.*?)(?=^    [a-z_]+:)", t, re.M | re.S)
if not svc:
    sys.exit(f"compose-env-audit: could not locate the datapipelines service environment block in {compose}")
passed = dict(re.findall(r"^      (DATAPIPELINES_[A-Z0-9_]+): (.*)$", svc.group(1), re.M))
# The VALUELESS mapping form — `DATAPIPELINES_AUTH_COOKIE_SECURE:` with nothing after the
# colon. Compose leaves the variable UNSET when no env file supplies it, which is the only
# way a profile default survives a compose boot (081 §B). It is not a pass-through and has
# no default to compare, so it is collected separately.
unset_unless_set = set(re.findall(r"^      (DATAPIPELINES_[A-Z0-9_]+):\s*$", svc.group(1), re.M))

# Inventory valued AND valueless names independently of the app's namespace — EVERY key
# at the block's indent, lower-case and dotted ones included: Spring Boot's loader reads
# `loader.path` from the environment as `loader.path`, `loader_path` or `LOADER_PATH`
# (launch.SystemPropertyUtils), and Spring resolves `spring.config.import` verbatim.
names_in_block = set(re.findall(r"^      ([^\s#:][^:\s]*):", svc.group(1), re.M))
foreign_names = {name for name in names_in_block if not name.startswith("DATAPIPELINES_")}

# These change JVM code loading. The refusal is independent of the allowlist below and is
# matched on the loader's own normalization (upper-cased, dots to underscores).
DENIED_NAMES = {"LOADER_PATH", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"}
denied_in_block = {name for name in names_in_block if name.upper().replace(".", "_") in DENIED_NAMES}
FOREIGN_ALLOWLIST: dict[str, str] = {
    "DP_PAGES_ADMISSION_MODE": "Deployment choice kept outside restores. Omit only on independently verified virgin stock.",
    "DP_PAGES_FLEET_CAPABILITIES_FILE": "Absolute path of the read-only intersection for the admitted builds.",
    "DP_PAGES_FLEET_CAPABILITIES_SHA256": "Independent lowercase SHA-256 digest of the checked inventory bytes.",
    "SAMPLE_DB_USER": "App bootstrap datasource manifest username (datasources.md §8A.2)",
    "SAMPLE_PG_PASSWORD": "App bootstrap PostgreSQL datasource manifest credential (datasources.md §8A.2)",
    "SAMPLE_MYSQL_PASSWORD": "App bootstrap MySQL datasource manifest credential (datasources.md §8A.2)",
    "SAMPLE_LAKE_MANIFEST_URL": "App bootstrap lake datasource manifest URL (datasources.md §8A.2)",
    "SAMPLE_LAKE_CATALOG_REF": "App bootstrap lake datasource catalog reference (datasources.md §8A.2)",
    "SPRING_DATASOURCE_URL": "Spring metadata JDBC URL on the compose network (deployment.md §5.1)",
    "SPRING_DATASOURCE_USERNAME": "Spring metadata JDBC username (deployment.md §5.1)",
    "SPRING_DATASOURCE_PASSWORD": "Spring metadata JDBC password from secrets.env (deployment.md §5.1)",
    "SPRING_FLYWAY_USER": "Login the start-up migrations run as (deployment.md §4.1.1)",
    "SPRING_FLYWAY_PASSWORD": "That login's password from secrets.env (deployment.md §4.1.1)",
    "GOOGLE_CLIENT_ID": "Google login provider client ID read by application.yml (auth.md §5.1)",
    "GOOGLE_CLIENT_SECRET": "Google login provider client secret read by application.yml (auth.md §5.1)",
    "GITHUB_CLIENT_ID": "GitHub login provider client ID read by application.yml (auth.md §5.1)",
    "GITHUB_CLIENT_SECRET": "GitHub login provider client secret read by application.yml (auth.md §5.1)",
}

# Values that deliberately differ from a same-name pass-through, each with its reason.
# Every entry must stay in use — an unused entry is stale and fails the audit.
DECLARED_OVERRIDES = {
    # The Redis host on the compose network is the SERVICE name, not application.yml's
    # loopback default (adopted 2026-09-02, 051 §B — the whole point of the compose stack).
    "DATAPIPELINES_REDIS_HOST": "compose-internal service name 'redis'",
    # Both halves of the Redis address are the compose network's, not the env file's:
    # deploy/env/defaults.env carries the laptop's PUBLISHED port (6381), and passing it
    # through would point the container at a port nothing listens on inside the network.
    "DATAPIPELINES_REDIS_PORT": "compose-internal port 6379, not the laptop's published 6381",
    # 075 removed the three RENAMED secrets that used to live here — the old JWT_SECRET,
    # ENCRYPTION_KEY and REDIS_PASSWORD spellings: deploy/secrets.env now carries
    # every secret under the SAME name the app binds, so the same file can be sourced
    # by a bare `java -jar`, a systemd EnvironmentFile or a Kubernetes Secret. A rename
    # that exists only inside compose is exactly what environments.md forbids.
    #
    # DERIVED values (`${OTHER:+literal}` concatenation): the demo's two bootstrap lists
    # are assembled by compose from the family ON markers, because a compose file cannot
    # split a comma list and the app's key IS a comma list (configuration.md §3.18).
    "DATAPIPELINES_BOOTSTRAP_DATASOURCES_FILE": "derived from SAMPLE_NYC_ON / SAMPLE_TRADE_ON / SAMPLE_LAKE_ON",
    "DATAPIPELINES_BOOTSTRAP_EXAMPLES_FILE": "derived from SAMPLE_NYC_ON / SAMPLE_TRADE_ON / SAMPLE_LAKE_ON",
    # 224 — the demo key is passed in the UNSET-fallback form (`-`, no colon): an operator's
    # EXPLICITLY EMPTY value in deploy/secrets.env is the kill switch, and `:-` would
    # resurrect the committed default and make the feature impossible to turn off under
    # compose. The default itself still mirrors application.yml's.
    "DATAPIPELINES_DEMO_API_KEY": "unset-fallback form (`-` not `:-`): an explicitly EMPTY value is the kill switch",
    "DATAPIPELINES_AUTH_GOOGLE_APPROVED_ORIGINS": "unset-only fallback preserves an explicitly cleared origin list",
    "DATAPIPELINES_ORG_LOCALE": "unset-only fallback so an explicit empty locale reaches startup validation",
    # #845 — the managed reads' egress proxy is the compose-internal SERVICE (egress-proxy:3128), the Redis host's
    # precedent; application.yml ships it empty because a compose-less install has no proxy.
    "DATAPIPELINES_LAKE_READS_EGRESS_PROXY": "compose-internal service name 'egress-proxy:3128'",
}

# Vars whose compose default deliberately mirrors the DOCKERFILE's ENV, not application.yml
# (089 §D). A bare `java -jar` — which deploy/env/defaults.env also feeds — has no bundled
# DuckDB extension directory, so the app default is empty; the shipped image pre-populates
# the path below, and compose's `${VAR:-<path>}` fills it in only when the variable is unset
# or empty, so an explicit operator value in deploy/secrets.env still wins. defaults.env
# keeps the empty app default and check 5 compares THAT against application.yml as usual.
IMAGE_DEFAULT_VARS = {
    "DATAPIPELINES_DUCKDB_EXTENSION_DIRECTORY": "/opt/duckdb/extensions",
    # D-T16: JavaScript uses the pre-installed platform isolate in the image.
    "DATAPIPELINES_SCRIPT_JS_ISOLATE_DIR": "/opt/graaljs",
}

# A value assembled ENTIRELY from `${OTHER:+literal}` fragments — the concatenation form.
# Recognised so check 3 reports it as DERIVED rather than as a stray literal, and so a
# fragment that accidentally references the key ITSELF is still caught.
DERIVED = re.compile(r'^"?(?:\$\{[A-Z0-9_]+:\+[^}]*\})+"?$')

# THE POSTURE-DEPENDENT KEYS (081 §B). Their default is the posture and lives ONLY in
# application-development.yml / application-hardened.yml; no env file may name them, and
# compose must pass them in the valueless form. PostureDefaultsSpecDriftTest pins the yml
# half of the same rule and fails if this list and the ymls disagree.
POSTURE_VARS = {
    "DATAPIPELINES_DEPLOYMENT_AUTHORING_ENABLED",
    "DATAPIPELINES_AUTH_COOKIE_SECURE",
}

# SECRETS: credentials, and refused in a tracked file under any circumstance.
SECRET_VARS = {
    "DATAPIPELINES_JWT_SECRET",
    "DATAPIPELINES_DB_ENCRYPTION_KEY",
    "DATAPIPELINES_REDIS_PASSWORD",
    "DATAPIPELINES_AUTH_LOCAL_BOOTSTRAP_PASSWORD",
    "DATAPIPELINES_AUTH_LOCAL_BOOTSTRAP_PASSWORD_HASH",
    "DATAPIPELINES_DEPLOYMENT_PROMOTION_SERVER_KEY",
    "DATAPIPELINES_DEPLOYMENT_PROMOTION_TARGET_KEY",
    # 137 — the SMTP credentials (for Postmark both are the server token).
    "DATAPIPELINES_MAIL_USERNAME",
    "DATAPIPELINES_MAIL_PASSWORD",
    # #785 — the managed lake's writer pair and DuckDB's read-only pair (configuration.md §3.36).
    "DATAPIPELINES_LAKE_S3_ACCESS_KEY",
    "DATAPIPELINES_LAKE_S3_SECRET_KEY",
    "DATAPIPELINES_LAKE_S3_READER_ACCESS_KEY",
    "DATAPIPELINES_LAKE_S3_READER_SECRET_KEY",
}
# THIS DEPLOYMENT'S OWN VALUES: not secret, but the product cannot pick them, so they
# have no tracked default either. They sit beside the secrets in secrets.env.example.
IDENTITY_VARS = {
    "DATAPIPELINES_AUTH_BASE_URL",
    "DATAPIPELINES_AUTH_BOOTSTRAP_ADMIN_EMAIL",
    "DATAPIPELINES_DEPLOYMENT_PROMOTION_TARGET_URL",
    # 137 — the mail server and addresses are this deployment's own (configuration.md §3.27).
    "DATAPIPELINES_MAIL_HOST",
    "DATAPIPELINES_MAIL_FROM",
    "DATAPIPELINES_MAIL_REPLY_TO",
    "DATAPIPELINES_MAIL_OPS_TO",
    "DATAPIPELINES_MAIL_MESSAGE_STREAM",
    # #785 — the managed lake's bucket, region and S3-compatible endpoint (configuration.md §3.36).
    "DATAPIPELINES_LAKE_S3_BUCKET",
    "DATAPIPELINES_LAKE_S3_REGION",
    "DATAPIPELINES_LAKE_S3_ENDPOINT",
}

# defaults.env values that deliberately differ from application.yml's shipped default,
# each with its reason. Anything not listed here must match the app default exactly.
DEFAULTS_ENV_OVERRIDES = {
    "DATAPIPELINES_POSTURE":
        "the shipped deployment is a laptop; any other environment sets it in secrets.env",
    "DATAPIPELINES_REDIS_HOST":
        "compose.laptop-infra.yml publishes Redis on the host, not on a loopback default",
    "DATAPIPELINES_REDIS_PORT":
        "compose.laptop-infra.yml publishes 6381 (6379 collides with other local stacks)",
    "DATAPIPELINES_OBSERVABILITY_LOGGING_FORMAT":
        "console is readable on a terminal; a log collector sets json in secrets.env",
}

def active(path):
    """KEY=value assignments that are NOT commented out, in file order."""
    return re.findall(r"^([A-Z][A-Z0-9_]*)=(.*)$", open(path).read(), re.M)

def commented(path):
    """`# KEY=value` lines — the name list, not a declaration."""
    return re.findall(r"^#\s*([A-Z][A-Z0-9_]*)=(.*)$", open(path).read(), re.M)

failures = []
# Keep each launcher value independent. An empty literal is a supplied value, even on stock.
for key in ("DP_PAGES_ADMISSION_MODE", "DP_PAGES_FLEET_CAPABILITIES_FILE", "DP_PAGES_FLEET_CAPABILITIES_SHA256"):
    if len(re.findall(r"^      " + key + r":[ \t]*$", svc.group(1), re.M)) != 1:
        failures.append(f"9 expected one unset-unless-supplied Pages launcher input {key}")
for name in sorted(denied_in_block):
    failures.append(f"8 compose passes {name} to the app container — refused: it changes what code "
                    f"the JVM runs (deployment.md §9); remove the line")
for name in sorted(foreign_names - FOREIGN_ALLOWLIST.keys()):
    failures.append(f"9 compose passes {name}, outside DATAPIPELINES_* and not in "
                    f"compose-env-audit.sh's FOREIGN_ALLOWLIST — add it with the reason, or remove the line")
for name in sorted(FOREIGN_ALLOWLIST.keys() - names_in_block):
    failures.append(f"9 FOREIGN_ALLOWLIST names {name} but compose no longer passes it — stale entry")
for name in sorted(bound):
    if name in POSTURE_VARS:
        if name not in unset_unless_set:
            failures.append(f"7 compose must pass {name} in the VALUELESS form "
                            f"(`      {name}:`) — it is posture-dependent, and any "
                            f"`${{{name}:-…}}` sets the variable to empty, which outranks "
                            f"the profile that carries the posture's default")
        continue
    if name in unset_unless_set:
        failures.append(f"7 compose passes {name} in the valueless form, but it is not "
                        f"posture-dependent — give it the `${{{name}:-{bound[name]}}}` "
                        f"pass-through so the shipped default reaches the container")
    if name not in passed:
        failures.append(f"1 compose is missing the pass-through line for {name} "
                        f"(application.yml binds it) — add `      {name}: ${{{name}:-{bound[name]}}}`")
for name, value in sorted(passed.items()):
    if name in POSTURE_VARS:
        continue
    m = re.match(r"^\$\{" + name + r"(?::-?([^}]*))?\}$", value)
    if m:
        # `$$` is Compose's escape for a literal `$` — the container receives one dollar.
        # Comparing the raw text would report a diverged default for a value that is, in the
        # only place it matters (the process environment), identical. 072: the org currency
        # symbol is the first default in the file that needed it.
        default = (m.group(1) or "").replace("$$", "$")
        if name in IMAGE_DEFAULT_VARS:
            if default != IMAGE_DEFAULT_VARS[name]:
                failures.append(f"2 compose default for {name} is '{default}' but the image bundles "
                                f"'{IMAGE_DEFAULT_VARS[name]}' — mirror the Dockerfile ENV, or drop "
                                f"this script's IMAGE_DEFAULT_VARS entry for it")
        elif default != bound.get(name):
            failures.append(f"2 compose default for {name} is '{default}' but application.yml ships "
                            f"'{bound.get(name)}' — the compose default must mirror the app default")
    elif name in DECLARED_OVERRIDES:
        pass
    elif DERIVED.match(value.strip()):
        failures.append(f"3 compose DERIVES {name} by concatenation ('{value}') — that is a legal form, but it "
                        f"must be declared in compose-env-audit.sh's DECLARED_OVERRIDES with the reason")
    else:
        failures.append(f"3 compose value for {name} is '{value}', not the same-name pass-through — "
                        f"declare it in compose-env-audit.sh's DECLARED_OVERRIDES with a reason, or make it a pass-through")
    if name not in bound:
        failures.append(f"4 compose passes {name} but application.yml never binds it — a dead line")

for name in sorted(DECLARED_OVERRIDES):
    if name not in passed:
        failures.append(f"3 DECLARED_OVERRIDES names {name} but compose no longer passes it — stale allowlist entry")

# 5/6. ONE AUTHORITY over the two tracked files (081). The owner's ruling was "only one
# env with defaults + secrets" — so every variable is declared ACTIVELY in exactly one of
# them, and the posture pair in neither. secrets.env.example additionally NAMES every
# other variable in a commented block (the "all the env names" file), and those commented
# values must equal defaults.env's or the convenience copy becomes a second authority.
defaults_active = dict(active(defaults_env))
secrets_active = dict(active(secrets_example))
secrets_named = dict(commented(secrets_example))

expected_secrets_side = SECRET_VARS | IDENTITY_VARS
for name in sorted(bound):
    in_defaults = name in defaults_active
    in_secrets = name in secrets_active
    if name in POSTURE_VARS:
        if in_defaults or in_secrets:
            where = defaults_env if in_defaults else secrets_example
            failures.append(f"5 {where} declares {name}, which is posture-dependent — its "
                            f"default belongs ONLY to application-development.yml / "
                            f"application-hardened.yml; comment it out or delete the line")
        elif name not in secrets_named:
            failures.append(f"5 neither tracked file NAMES {name} — add it to "
                            f"{secrets_example}'s commented list so a deployer can find it")
        continue
    if in_defaults and in_secrets:
        failures.append(f"5 {name} is declared in BOTH {defaults_env} and {secrets_example} "
                        f"— exactly one file owns each variable")
    elif name in expected_secrets_side:
        if not in_secrets:
            kind = "a secret" if name in SECRET_VARS else "this deployment's own value"
            failures.append(f"5 {secrets_example} is missing {name} — it is {kind} and has "
                            f"no tracked default; add `{name}=` with a one-line comment")
        elif secrets_active[name] != "":
            failures.append(f"5 {secrets_example} ships {name}={secrets_active[name]!r} — a "
                            f"value in this template is a published credential; leave it empty")
        if in_defaults:
            failures.append(f"5 {defaults_env} declares {name}, which belongs in "
                            f"{secrets_example} — a tracked file must never carry it")
    elif not in_defaults:
        failures.append(f"5 {defaults_env} is missing {name} — it is the file every loader "
                        f"reads first; add `{name}={bound[name]}` with a one-line comment")
    else:
        want = bound[name]
        got = defaults_active[name]
        if name in DEFAULTS_ENV_OVERRIDES:
            if got == want:
                failures.append(f"5 {defaults_env} sets {name}={got!r}, which is now the same "
                                f"as application.yml's default — drop the stale "
                                f"DEFAULTS_ENV_OVERRIDES entry in this script")
        elif got != want:
            failures.append(f"5 {defaults_env} shows {name}={got!r} but application.yml ships "
                            f"{want!r} — either fix the line or declare the difference in "
                            f"this script's DEFAULTS_ENV_OVERRIDES with a reason")

for name in sorted(set(defaults_active) | set(secrets_active)):
    if name.startswith("DATAPIPELINES_") and name not in bound:
        where = defaults_env if name in defaults_active else secrets_example
        failures.append(f"5 {where} declares {name}, which application.yml never binds — a "
                        f"dead line in a file deployers copy from")
for name in sorted(DEFAULTS_ENV_OVERRIDES):
    if name not in defaults_active:
        failures.append(f"5 DEFAULTS_ENV_OVERRIDES names {name}, which {defaults_env} no "
                        f"longer declares — stale allowlist entry")

# 6. The commented name list mirrors defaults.env exactly.
for name, value in sorted(defaults_active.items()):
    if name not in secrets_named:
        failures.append(f"6 {secrets_example} does not name {name} — its commented list is "
                        f"the 'every variable you may set' reference; add `# {name}={value}`")
    elif secrets_named[name] != value:
        failures.append(f"6 {secrets_example} shows `# {name}={secrets_named[name]}` but "
                        f"{defaults_env} sets {value!r} — the commented mirror has drifted")

# The sample-data pins and the metadata-DB settings are not DATAPIPELINES_*
# variables, so nothing above reaches them; they are named here because
# scripts/sample-data/check-published.sh, scripts/sample-data-lake/check-published.sh
# (the lake pair, 089 §E) and both compose files read them out of defaults.env by name.
for name in ("SAMPLE_BASE_URL", "SAMPLE_VERSION", "SAMPLE_TRADE_BASE_URL",
             "SAMPLE_TRADE_VERSION", "SAMPLE_LAKE_BASE_URL", "SAMPLE_LAKE_VERSION",
             "SAMPLE_DB_USER",
             "SAMPLE_PG_PROVISION_USER", "POSTGRES_USER", "SPRING_FLYWAY_USER",
             "SPRING_DATASOURCE_URL", "SPRING_DATASOURCE_USERNAME"):
    if name not in defaults_active:
        failures.append(f"5 {defaults_env} is missing {name} — check-published.sh and the "
                        f"compose files read it from this file by name")

# 10. ONE VALUE, TWO READERS (#845): every defaulted DATAPIPELINES_* placeholder OUTSIDE the
# service's environment block (the egress proxy's rendered config) is a variable the app
# binds, carrying application.yml's default. A placeholder with no default asserts none.
outside_block = t[: svc.start(1)] + t[svc.end(1):]
outside_defaults = re.findall(r"\$\{(DATAPIPELINES_[A-Z0-9_]+):?-([^}]*)\}", outside_block)
for name, default in outside_defaults:
    default = default.replace("$$", "$")
    if name not in bound:
        failures.append(f"10 compose reads {name} outside the datapipelines service, but application.yml never "
                        f"binds it — a second reader of a value the app does not have")
    elif default != bound[name]:
        failures.append(f"10 compose renders {name} with default '{default}' outside the datapipelines service, but "
                        f"application.yml ships '{bound[name]}' — the two readers of one value would diverge")

# 11. THE RENDERER'S OWN ENV (#862). The x-lake-render-env anchor is the ONE place the
# renderer's environment is spelled: exactly the six non-secret inputs, each the same-name
# pass-through with application.yml's default, nothing else (S3 signing stays in DuckDB),
# the egress-config service using the anchor, the proxy gated on its completion and
# mounting its volume read-only.
RENDERER_ENV = [
    "DATAPIPELINES_LAKE_ENABLED",
    "DATAPIPELINES_LAKE_S3_BUCKET",
    "DATAPIPELINES_LAKE_S3_ENDPOINT",
    "DATAPIPELINES_LAKE_S3_REGION",
    "DATAPIPELINES_LAKE_S3_PATH_STYLE",
    "DATAPIPELINES_LAKE_READS_EGRESS_MAX_AGE_SECONDS",
]
anchor = re.search(r"^x-lake-render-env: &lake-render-env\n(.*?)(?=^[a-z])", t, re.M | re.S)
if not anchor:
    failures.append("11 deploy/compose.yml lost the x-lake-render-env anchor — the renderer's "
                    "environment is no longer spelled in one place")
else:
    anchor_env = dict(re.findall(r"^  ([A-Z0-9_]+): (.*)$", anchor.group(1), re.M))
    for name in sorted(set(anchor_env) - set(RENDERER_ENV)):
        failures.append(f"11 the renderer environment (x-lake-render-env) carries {name} — the renderer reads "
                        f"exactly the six inputs and nothing else; no secret or other app value crosses into it")
    for name in RENDERER_ENV:
        if name not in anchor_env:
            failures.append(f"11 the renderer environment (x-lake-render-env) is missing {name} — the renderer "
                            f"and the app would diverge on it")
            continue
        if name not in bound:
            failures.append(f"11 the renderer environment names {name}, which application.yml never binds — "
                            f"a second reader of a value the app does not have")
            continue
        m = re.match(r"^\$\{" + name + r"(?::-?([^}]*))?\}$", anchor_env[name])
        if not m:
            failures.append(f"11 the renderer environment value for {name} is '{anchor_env[name]}' — not the "
                            f"same-name pass-through form")
        elif (m.group(1) or "") != bound[name]:
            failures.append(f"11 the renderer environment default for {name} is '{m.group(1)}' but application.yml "
                            f"ships '{bound[name]}' — the two readers of one value would diverge")
    if "environment: *lake-render-env" not in t:
        failures.append("11 the egress-config service does not use the x-lake-render-env anchor "
                        "(`environment: *lake-render-env` missing)")
if "condition: service_completed_successfully" not in t:
    failures.append("11 the egress-proxy service does not gate on the renderer's completion "
                    "(service_completed_successfully missing)")
proxy_mount = re.search(r"^      - type: volume\n        source: egress-config\n        target: /etc/envoy\n"
                        r"        read_only: true\n        volume:\n          nocopy: true$", t, re.M)
if not proxy_mount:
    failures.append("11 the egress-proxy does not mount the renderer's volume read-only at /etc/envoy with nocopy — "
                    "without nocopy the Envoy image's root-owned default config is copied into the fresh volume "
                    "first and the non-root renderer cannot write (#862 review R4)")

# 12. THE RENDERER RUNS THE APP'S IMAGE AS THE APP'S USER (#862 review R4).
def service_block(text, name):
    m = re.search(r"^  " + re.escape(name) + r":\n(.*?)(?=^  \S|^\S|\Z)", text, re.M | re.S)
    return m.group(1) if m else None

def service_image(block):
    m = re.search(r"^    image: *(\S+) *$", block or "", re.M)
    return m.group(1) if m else None

renderer_checked = 0
for label, text in ((compose, t), (local_build, open(local_build).read())):
    app_block, renderer_block = service_block(text, "datapipelines"), service_block(text, "egress-config")
    if renderer_block is None:
        failures.append(f"12 {label} has no egress-config service — the proxy's renderer would run another "
                        f"image's renderer, or none")
        continue
    app_image, renderer_image = service_image(app_block), service_image(renderer_block)
    if renderer_image is None or renderer_image != app_image:
        failures.append(f"12 {label}: the egress-config image is '{renderer_image}' but the datapipelines image is "
                        f"'{app_image}' — the renderer is the app jar's EgressProxyConfigMain and must be the same image")
    if re.search(r"^    user:", renderer_block, re.M):
        failures.append(f"12 {label}: the egress-config service sets `user:` — the renderer runs as the image's own "
                        f"non-root user, which owns the volume's mountpoint (Dockerfile); root is never needed")
    renderer_checked += 1

# 15. The Pages enrollment reader runs the image that will serve, in both file sets.
for label, text in ((compose, t), (local_build, open(local_build).read())):
    app_image = service_image(service_block(text, "datapipelines"))
    reader_block = service_block(text, "pages-enrollment-reader")
    reader_image = service_image(reader_block)
    if reader_block is None or reader_image != app_image:
        failures.append(f"15 {label}: the pages-enrollment-reader image is '{reader_image}' but the datapipelines image "
                        f"is '{app_image}' — the enrollment scan must run the build that will serve")

# 16. The host keeps the permit helper, its control credential and the Docker socket.
def active(path):
    return "".join(line for line in open(path) if not line.lstrip().startswith("#"))

for path in sorted(glob.glob("deploy/compose*.yml")):
    if "DP_PAGES_STORE_JVM_TMPDIR" in active(path):
        failures.append(f"16 {path}: DP_PAGES_STORE_JVM_TMPDIR belongs to the host's operator commands, never to a service")
overlay = active(pages_store)
services = re.findall(r"^  (\S+):$", re.search(r"^services:\n(.*?)(?=^\S|\Z)", overlay, re.M | re.S).group(1), re.M)
if services != ["pages-wal-custodian"]:
    failures.append(f"16 {pages_store}: services are {services}, expected the custodian alone — the permit helper runs on the host")
if "docker.sock" in overlay or "PERMIT_CONTROL" in overlay or "PERMIT_S3" in overlay:
    failures.append(f"16 {pages_store}: a workload must not see the Docker socket or the permit control store")
socket = re.search(r"- type: bind\n\s+source: \$\{DP_PAGES_PERMIT_SOCKET_DIRECTORY:\?[^}]*\}\n\s+target: /run/dp-pages/permit\n\s+read_only: true\n", overlay)
if not socket:
    failures.append(f"16 {pages_store}: the host helper's socket directory must be bound read-only at /run/dp-pages/permit")

# 13. Locale must preserve empty values all the way to startup validation.
locale_name = "DATAPIPELINES_ORG_LOCALE"
locale_expression = "${DATAPIPELINES_ORG_LOCALE-en-US}"
if passed.get(locale_name) != locale_expression or bound.get(locale_name) != "en-US":
    failures.append(f"13 {locale_name} must use exactly {locale_expression} with application.yml default en-US "
                    "so an explicit empty locale reaches startup validation")

# 14. Never restore origins the operator explicitly removed.
origins_name = "DATAPIPELINES_AUTH_GOOGLE_APPROVED_ORIGINS"
origins_default = "https://oauth2.googleapis.com,https://www.googleapis.com,https://openidconnect.googleapis.com"
origins_expression = "${" + origins_name + "-" + origins_default + "}"
if passed.get(origins_name) != origins_expression or bound.get(origins_name) != origins_default:
    failures.append(f"14 {origins_name} must use exactly {origins_expression} and the same application.yml default "
                    "so an explicit empty list trusts only the issuer origin")

if failures:
    print(f"compose-env-audit: {len(failures)} failure(s)")
    for f in failures:
        print("  " + f)
    sys.exit(1)
print(f"compose-env-audit: OK ({len(bound)} app env vars; {len(passed)} compose pass-throughs "
      f"+ {len(unset_unless_set)} posture keys passed only when set; {len(DECLARED_OVERRIDES)} "
      f"declared compose overrides; {len(FOREIGN_ALLOWLIST)} allowlisted foreign names; "
      f"{len(RENDERER_ENV)} renderer inputs anchored (check 11); renderer image = app image, non-root, "
      f"in {renderer_checked} compose files (check 12); unset-only locale and Google origin defaults (checks 13 and 14); "
      f"enrollment reader image = app image in 2 compose files (check 15); custodian overlay isolated (check 16); "
      f"one authority each — {len(defaults_active)} active in "
      f"{defaults_env} ({len(DEFAULTS_ENV_OVERRIDES)} declared to differ from application.yml), "
      f"{len(secrets_active)} in {secrets_example}, {len(POSTURE_VARS)} owned by the posture "
      f"profiles; {len(secrets_named)} names in the commented reference list)")
PY
