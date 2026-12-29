#!/usr/bin/env bash
# Shared fixture launcher for PagesStoreIntegrationTest and PagesStoreHelmTest (#1350).
# Invoked with: bash <path-to-custody-fixture.sh> <operation> [args...]
set -euo pipefail

SCRIPT_DIR=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
REPO_ROOT=$(cd -- "$SCRIPT_DIR/../../../../../.." && pwd -P)
CHART_DIR="$REPO_ROOT/deploy/helm/datapipelines"

op=${1:?operation required}
shift

case "$op" in
  run-operator)
    # args: <dist-dir> <tmpdir> <lock-file> <profile-or-empty> -- <cli-args...>
    dist_dir=$1; child_tmp=$2; lock_file=$3; profile=$4; shift 4
    [[ "${1:-}" == "--" ]] && shift
    mkdir -p "$child_tmp"
    env -u JAVA_TOOL_OPTIONS -u JDK_JAVA_OPTIONS -u _JAVA_OPTIONS \
      DP_PAGES_STORE_JVM_TMPDIR="$child_tmp" \
      DP_PAGES_CUSTODY_LOCK_FILE="$lock_file" \
      ${profile:+DP_PAGES_STORE_PROFILE="$profile"} \
      sh "$dist_dir/bin/dp-pages-store" "$@"
    ;;

  run-helper)
    # args: <dist-dir> <tmpdir> <control-dir> -- <helper-args...>
    dist_dir=$1; child_tmp=$2; control_dir=$3; shift 3
    [[ "${1:-}" == "--" ]] && shift
    mkdir -p "$child_tmp" "$control_dir"
    env -u JAVA_TOOL_OPTIONS -u JDK_JAVA_OPTIONS -u _JAVA_OPTIONS \
      DP_PAGES_STORE_JVM_TMPDIR="$child_tmp" \
      DP_PAGES_PERMIT_CONTROL_DIR="$control_dir" \
      "$dist_dir/bin/dp-pages-permit-helper" "$@"
    ;;

  strace-check)
    # Calibrated strace probe (Gate 3): verifies strace observes openat/stat on a control target
    # AND proves the real serving command opens 0 paths under forbidden_dir.
    # args: <control-file> <forbidden-prefix> -- <cmd...>
    control_file=$1; forbidden_prefix=$2; shift 2
    [[ "${1:-}" == "--" ]] && shift
    if ! command -v strace >/dev/null 2>&1; then
      echo "strace binary not installed" >&2
      exit 2
    fi
    trace_log=$(mktemp)
    trap 'rm -f "$trace_log"' EXIT
    # Calibration control: confirm strace records reading control_file.
    strace -f -e trace=openat,openat2,stat,newfstatat -o "$trace_log" cat "$control_file" >/dev/null
    if ! grep -Fq "$control_file" "$trace_log"; then
      echo "strace calibration failed: did not observe $control_file" >&2
      exit 2
    fi
    : > "$trace_log"
    rc=0
    strace -f -e trace=openat,openat2,stat,newfstatat -o "$trace_log" "$@" || rc=$?
    if grep -Fq "$forbidden_prefix" "$trace_log"; then
      echo "FORBIDDEN_OPEN_DETECTED: $forbidden_prefix" >&2
      exit 19
    fi
    exit "$rc"
    ;;

  compose-restart)
    # The shipped Compose overlay against this host's Docker engine. The permit helper runs on the host, as installed,
    # and learns every start of the receiver container from the engine: its Id and StartedAt, never the receiver's word.
    # The drain probe's login arrives in the environment and is only passed through.
    # args: <dist-dir> <work-dir> <postgres-container> <postgres-user> <postgres-database> <system-identifier>
    dist_dir=$1; work=$2; postgres=$3; pg_user=$4; pg_database=$5; source=$6
    project="dp-pages-receiver-$(python3 -c 'import uuid; print(uuid.uuid4().hex[:8])')"
    receiver="$project-pages-wal-custodian-1"
    image=$(awk '$1=="FROM"{print $2}' "$REPO_ROOT/modules/pages-store/Dockerfile")
    sockets=$(mktemp -d /tmp/dpr-XXXXXX); mkdir -p "$work"/{tmp,control,replication,archive}
    python3 - "$work" <<'PY'
import json, pathlib, sys, uuid
work, server = pathlib.Path(sys.argv[1]), dict(host="pg.invalid", port=5432, database="d", schema="s")
(work / "replication/meta").write_text(json.dumps(dict(username="u", password="p")))
(work / "profile.json").write_text(json.dumps(dict(
    installation_id=str(uuid.uuid4()), enrollment_file="/srv/enrollment.json", operator_secret_ref="operator",
    witness_target=dict(kind="directory", path="/srv/witness"),
    metadata_target=dict(server, credential_ref="metadata", replication_secret_ref="meta"), targets={},
    archive_target=dict(kind="directory", path="/var/lib/dp-pages/wal-spool"))))
PY
    # The receiver needs nothing but the socket to ask for its grant, so it gets no network. It ends right after, for
    # want of its primary, and this script decides when the same container starts again.
    cat >"$work/override.yml" <<YAML
services:
  pages-wal-custodian:
    user: "$(id -u):$(id -g)"
    network_mode: none
    restart: "no"
    volumes:
      - "$dist_dir:/opt/dp-pages-store:ro"
YAML
    export PAGES_STORE_IMAGE=$image DP_PAGES_STORE_UPLOAD_CYCLE_SECONDS=30 DP_PAGES_PERMIT_SOCKET_DIRECTORY=$sockets \
      DP_PAGES_OPERATOR_PROFILE_MOUNT=$work/profile.json DP_PAGES_REPLICATION_SECRETS_MOUNT=$work/replication \
      DP_PAGES_ARCHIVE_SECRETS_MOUNT=$work/archive
    compose() { docker compose --project-directory "$work" -p "$project" -f "$REPO_ROOT/deploy/compose.pages-store.yml" -f "$work/override.yml" "$@"; }
    helper() {
      env -u JAVA_TOOL_OPTIONS -u JDK_JAVA_OPTIONS -u _JAVA_OPTIONS DP_PAGES_STORE_JVM_TMPDIR="$work/tmp" \
        DP_PAGES_PERMIT_CONTROL_DIR="$work/control" "$dist_dir/bin/dp-pages-permit-helper" "$@"
    }
    charged() {  # <field>: that field of every charged receiver
      helper read-reservation --system-identifier "$source" | python3 -c '
import json, sys
print(" ".join(g[sys.argv[1]] for g in json.load(sys.stdin)["active_grants"] if g["kind"] == "receiver"))' "$1"
    }
    engine() { docker inspect -f "$1" "$receiver"; }
    session() { docker exec "$postgres" psql -X -At -U "$pg_user" -d "$pg_database" -c "$1"; }
    instant() { date -u -d "$1" +%s%N; }  # the engine and the helper print the same instant with different precision
    started() { instant "$(engine '{{.State.StartedAt}}')"; }
    ended() { docker wait "$receiver" >/dev/null; }
    cleanup() {
      [[ -z ${server:-} ]] || kill "$server" 2>/dev/null || true
      compose down --volumes --timeout 1 >/dev/null 2>&1 || true
      rm -rf -- "$sockets"
    }
    trap cleanup EXIT

    helper provision-reservation --system-identifier "$source" --generation 1 --usable-connections 14 --usable-wal-senders 3 \
      --runtime-allowance 8 --cli-allowance 2 --allowed-aliases pg.invalid:5432 >/dev/null
    env -u JAVA_TOOL_OPTIONS -u JDK_JAVA_OPTIONS -u _JAVA_OPTIONS DP_PAGES_STORE_JVM_TMPDIR="$work/tmp" \
      DP_PAGES_PERMIT_CONTROL_DIR="$work/control" DP_PAGES_RECEIVER_CONTAINER="$receiver" \
      "$dist_dir/bin/dp-pages-permit-helper" serve-receiver --socket "$sockets/helper.sock" --allowed-user "$(id -un)" &
    server=$!
    for _ in $(seq 100); do [[ -S $sockets/helper.sock ]] && break; sleep 0.1; done

    # Exercise the installed broker independently of the receiver. The requester gets only the socket.
    operation=$(python3 -c 'import uuid; print(uuid.uuid4())')
    command_request() {
      env -i PATH="$PATH" python3 - "$sockets/helper.sock" "$source" "$operation" "$@" <<'PYTHON'
import json, socket, struct, sys
path, system, operation, action = sys.argv[1:5]
request = dict(action=action, operation_id=operation, incarnation_id="fixture-command",
               system_identifier=system, kind="CLI", targets=[dict(target="pg.invalid:5432", system_identifier=system)])
body = json.dumps(request, sort_keys=True, separators=(",", ":")).encode()
with socket.socket(socket.AF_UNIX) as client:
    client.settimeout(12)
    client.connect(path)
    client.sendall(struct.pack(">I",len(body)) + body)
    client.shutdown(socket.SHUT_WR)
    if action == "acquire-command" and "lost" in sys.argv:
        sys.exit(0)
    with client.makefile("rb") as result:
        length, = struct.unpack(">I",result.read(4))
        reply = json.loads(result.read(length))
if "pending" in sys.argv:
    assert reply == {"status":"refused"}
    sys.exit(0)
assert set(reply) == {"status", "grants"} and reply["status"] == "ok", reply.get("status")
if action == "acquire-command":
    grant, = reply["grants"]
    assert grant["operation_id"] == operation and grant["system_identifier"] == system
    assert grant["generation"] == 1 and grant["cli_connections"] == 1
    print(grant["grant_id"])
PYTHON
    }
    verify_command() {
      helper read-reservation --system-identifier "$source" | python3 -c '
import json, sys
grants = [g for g in json.load(sys.stdin)["active_grants"] if g["operation_id"] == sys.argv[1]]
assert len(grants) == int(sys.argv[2])
for grant in grants:
    assert (grant["incarnation_id"], grant["cli_connections"],grant["generation"]) == ("fixture-command",1,1)
    assert grant["system_identifier"] == sys.argv[3]' "$operation" "$1" "$source"
    }
    command_request acquire-command lost
    first_reply=$(command_request acquire-command)
    [[ $first_reply == "$(command_request acquire-command)" ]]
    # A live tagged backend keeps the charge, even on an authenticated early release request.
    docker exec -d -e "PGAPPNAME=dp-pages-cli-$operation" "$postgres" psql -U "$pg_user" -d "$pg_database" -c "SELECT pg_sleep(40)"
    count_cli="SELECT count(*) FROM pg_stat_activity WHERE application_name = 'dp-pages-cli-$operation'"
    for _ in $(seq 100); do
      [[ $(session "$count_cli") == 1 ]] && break
      sleep 0.1
    done
    [[ $(session "$count_cli") == 1 ]]
    command_request release-operation pending
    verify_command 1
    session "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = 'dp-pages-cli-$operation'" >/dev/null
    for _ in $(seq 100); do
      [[ $(session "$count_cli") == 0 ]] && break
      sleep 0.1
    done
    [[ $(session "$count_cli") == 0 ]]
    verify_command 1
    command_request release-operation
    verify_command 0
    echo "COMMAND_IDLE replay=1 generation=1 release=drained"

    compose up -d >/dev/null 2>&1; ended
    id=$(engine '{{.Id}}'); first=$(charged operation_id); first_started=$(charged container_started_at)
    [[ $first =~ ^[0-9a-f-]{36}$ && $(charged container_id) == "$id" && $(instant "$first_started") == "$(started)" ]]
    [[ $(engine '{{range .Mounts}}{{.Source}} {{end}}') != *docker.sock* ]]

    docker exec -d -e "PGAPPNAME=dp-pages-wal-$first" "$postgres" psql -U "$pg_user" -d "$pg_database" -c "SELECT pg_sleep(600)"
    for _ in $(seq 100); do
      [[ $(session "SELECT count(*) FROM pg_stat_activity WHERE application_name = 'dp-pages-wal-$first'") == 1 ]] && break; sleep 0.1
    done
    compose start >/dev/null 2>&1; ended
    [[ $(engine '{{.Id}}') == "$id" && $(started) != "$(instant "$first_started")" ]]
    [[ $(charged operation_id) == "$first" && $(charged container_started_at) == "$first_started" ]]
    echo "SUCCESSOR_BLOCKED"

    session "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = 'dp-pages-wal-$first'" >/dev/null
    compose start >/dev/null 2>&1; ended
    second=$(charged operation_id)
    [[ $second =~ ^[0-9a-f-]{36}$ && $second != "$first" && $(charged container_id) == "$id" ]]
    [[ $(engine '{{.Id}}') == "$id" && $(instant "$(charged container_started_at)") == "$(started)" ]]
    echo "SUCCESSOR_ADMITTED same container, one receiver charge"
    ;;

  helm-template-refusal)
    # args: <helm-bin> -- <helm template args...>
    helm_bin=$1; shift
    [[ "${1:-}" == "--" ]] && shift
    "$helm_bin" template dp-refusal "$CHART_DIR" "$@"
    ;;

  helm-rehearsal)
    # Live Kind/Helm rehearsal against the dp1350 fixture. The shipped chart is installed exactly as rendered, and the
    # real custodian streams both fixture primaries through it.
    #   configured    the kubelet restarts the receiver in place. While a session of the previous start is still on a
    #                 primary no successor is admitted; once it is gone the next start is, at the same peak charge.
    #   unconfigured  the same restart without pagesWalCustodian.drainProbe never admits a successor.
    # args: <fixture-dir> <operator-image repository:tag@digest> <release-name> <configured|unconfigured>
    F=$1; op_image=$2; release=$3; probe=$4
    export PATH="$F/bin:$PATH" KUBECONFIG="$F/kubeconfig"
    ns="dp1350"
    [[ $op_image == *:*@sha256:* ]] || { echo "Expected repository:tag@digest" >&2; exit 2; }
    [[ $probe == configured || $probe == unconfigured ]] || exit 2
    op_digest="${op_image##*@}"; op_named="${op_image%@*}"
    kube() { kubectl --context kind-dp1350-fx -n "$ns" "$@"; }

    installation=$(python3 -c 'import uuid; print(uuid.uuid4())')
    slot="dp_pages_$(tr -d - <<<"$installation" | cut -c1-12)"
    declare -A system=([meta]=7724069462425346082 [content]=7724069463729000482)
    declare -A port=([meta]=15362 [content]=15363)
    declare -A database=([meta]=datapipelines [content]=dp1350_content)
    work=$(mktemp -d); manifest="$work/manifest.yaml"; old_session=
    chmod 755 "$work"

    sql() {  # <meta|content> <application-name> <statement>
      PGPASSFILE="$F/pgpass" PGSSLMODE=verify-full PGSSLROOTCERT="$F/tls/$1-ca.crt" PGAPPNAME="$2" \
        psql -X -w -At -v ON_ERROR_STOP=1 -h 127.0.0.1 -p "${port[$1]}" -U "dp1350_$1_admin" -d "${database[$1]}" -c "$3"
    }
    s3_field() { awk -F= -v key="$2" '$1==key{print $2}' "$F/secrets/$1.env"; }
    helper() {  # the operator's own helper command, from the same image, against the same control prefix
      docker run --rm --network host --label dp.lane=1350 --env-file "$work/control.env" \
        -v "$F/tls/s3-truststore.p12:/run/truststore.p12:ro" --entrypoint /opt/dp-pages-store/bin/dp-pages-permit-helper "$op_image" "$@"
    }
    receivers() {  # <system-identifier>: the start of every charged receiver
      helper read-reservation --system-identifier "$1" | python3 -c '
import json, sys
print(" ".join(g["operation_id"] for g in json.load(sys.stdin)["active_grants"] if g["kind"] == "receiver"))'
    }
    restarts() { kube get pod "$pod" -o jsonpath='{.status.containerStatuses[?(@.name=="pages-wal-custodian")].restartCount}'; }
    pod_uid() { kube get pod "$pod" -o jsonpath='{.metadata.uid}'; }
    helper_id() { kube get pod "$pod" -o jsonpath='{.status.containerStatuses[?(@.name=="dp-pages-permit-helper")].containerID}'; }
    streaming() {
      local side
      for side in meta content; do
        [[ $(sql "$side" rehearsal "SELECT active FROM pg_replication_slots WHERE slot_name = '$slot'") == t ]] || return 1
      done
    }
    await() {  # <seconds> <what> <command...>
      local until=$((SECONDS + $1)) what=$2; shift 2
      until "$@"; do
        ((SECONDS < until)) || { echo "Timed out waiting for $what" >&2; kube describe pod "$pod" >&2 || true
          kube logs "$pod" -c pages-wal-custodian --previous >&2 || true; kube logs "$pod" -c dp-pages-permit-helper >&2 || true; return 1; }
        sleep 1
      done
    }
    cleanup() {
      local side
      [[ -z $old_session ]] || kill "$old_session" 2>/dev/null || true
      [[ ! -s $manifest ]] || kube delete -f "$manifest" --ignore-not-found --wait=true --timeout=60s >/dev/null 2>&1 || true
      kube delete pod "${release}-sibling" --ignore-not-found --wait=true --timeout=60s >/dev/null 2>&1 || true
      kube delete pvc -l "app.kubernetes.io/instance=$release" --ignore-not-found --timeout=60s >/dev/null 2>&1 || true
      kube delete secret "${release}-app" "${release}-profile" "${release}-repl" "${release}-archive" "${release}-permit" \
        "${release}-meta-mon" "${release}-content-mon" --ignore-not-found >/dev/null 2>&1 || true
      kube delete configmap "${release}-trust" --ignore-not-found >/dev/null 2>&1 || true
      for side in meta content; do
        sql "$side" rehearsal "SELECT pg_terminate_backend(active_pid) FROM pg_replication_slots WHERE slot_name = '$slot' AND active" >/dev/null 2>&1 || true
        sql "$side" rehearsal "SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots WHERE slot_name = '$slot'" >/dev/null 2>&1 || true
      done
      rm -rf -- "$work"
    }
    trap cleanup EXIT

    (umask 077; cat >"$work/control.env") <<ENV
DP_PAGES_PERMIT_S3_ENDPOINT=https://127.0.0.1:15365
DP_PAGES_PERMIT_S3_BUCKET=dp1350-custody
DP_PAGES_PERMIT_S3_PREFIX=control/helm-rehearsal/${release}
DP_PAGES_PERMIT_S3_ACCESS_KEY=$(s3_field s3-control-writer AWS_ACCESS_KEY_ID)
DP_PAGES_PERMIT_S3_SECRET_KEY=$(s3_field s3-control-writer AWS_SECRET_ACCESS_KEY)
JDK_JAVA_OPTIONS=-Djavax.net.ssl.trustStore=/run/truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit
ENV
    for side in meta content; do
      helper provision-reservation --system-identifier "${system[$side]}" --generation 1 --usable-connections 14 \
        --usable-wal-senders 3 --runtime-allowance 8 --cli-allowance 2 --allowed-aliases "dp1350-pg-$side:5432" >/dev/null
    done

    # Disposable credentials. Every value travels in a private file, never in an argument.
    umask 077
    python3 - "$F" "$work" "$installation" "$release" <<'PY'
import json, pathlib, sys
fixture, work, installation, release = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2]), sys.argv[3], sys.argv[4]
def password(role): return (fixture / "secrets" / (role + ".password")).read_text().strip()
def server(side, database, schema): return dict(host="dp1350-pg-" + side, port=5432, database=database, schema=schema)
keys = dict(line.split("=", 1) for line in (fixture / "secrets/s3-archive-writer.env").read_text().split())
profile = dict(
    installation_id=installation, enrollment_file="/srv/enrollment.json", operator_secret_ref="operator",
    witness_target=dict(kind="directory", path="/srv/witness"),
    metadata_target=dict(server("meta", "datapipelines", "public"), credential_ref="metadata", replication_secret_ref="meta"),
    targets=dict(content=dict(server("content", "dp1350_content", "rehearsal"), reader_role="r", writer_role="w", replication_secret_ref="content")),
    archive_target=dict(kind="object", endpoint="https://dp1350-s3:9000", bucket="dp1350-custody",
                        prefix="archive/helm-rehearsal/" + release, credential_ref="s3"))
(work / "profile.json").write_text(json.dumps(profile))
(work / "s3").write_text(json.dumps(dict(access_key=keys["AWS_ACCESS_KEY_ID"], secret_key=keys["AWS_SECRET_ACCESS_KEY"])))
for side in ("meta", "content"):
    login = "dp1350_%s_repl" % side
    (work / side).write_text(json.dumps(dict(username=login, password=password(login))))
    (work / (side + "-mon.password")).write_text(password("dp1350_%s_mon" % side))
PY
    kube create secret generic "${release}-app" --from-literal=SPRING_DATASOURCE_PASSWORD=placeholder \
      --from-literal=DATAPIPELINES_SECURITY_JWT_SECRET=0123456789abcdef0123456789abcdef \
      --from-literal=DATAPIPELINES_CREDENTIALS_ENCRYPTION_KEY=0123456789abcdef0123456789abcdef >/dev/null
    kube create secret generic "${release}-profile" --from-file="$work/profile.json" >/dev/null
    kube create secret generic "${release}-repl" --from-file="$work/meta" --from-file="$work/content" >/dev/null
    kube create secret generic "${release}-archive" --from-file="$work/s3" >/dev/null
    s3_field s3-control-writer AWS_ACCESS_KEY_ID | tr -d '\n' >"$work/access_key"
    s3_field s3-control-writer AWS_SECRET_ACCESS_KEY | tr -d '\n' >"$work/secret_key"
    kube create secret generic "${release}-permit" --from-file="$work/access_key" --from-file="$work/secret_key" >/dev/null
    for side in meta content; do
      kube create secret generic "${release}-$side-mon" --from-literal="username=dp1350_${side}_mon" \
        --from-file="password=$work/$side-mon.password" >/dev/null
    done
    kube create configmap "${release}-trust" --from-file=truststore.p12="$F/tls/s3-truststore.p12" >/dev/null

    values=(--set "existingSecret=${release}-app" --set pages.admissionMode=enrolled --set pagesWalCustodian.uploadCycleSeconds=30
      --set-string "pagesWalCustodian.image.repository=${op_named%:*}" --set-string "pagesWalCustodian.image.tag=${op_named##*:}"
      --set-string "pagesWalCustodian.image.digest=${op_digest}"
      --set-string "pagesWalCustodian.profileSecret=${release}-profile" --set-string "pagesWalCustodian.replicationSecret=${release}-repl"
      --set-string "pagesWalCustodian.archiveSecret=${release}-archive" --set-string "pagesWalCustodian.permitControlSecret=${release}-permit"
      --set-string pagesWalCustodian.permitS3Endpoint=https://dp1350-s3:9000 --set-string pagesWalCustodian.permitS3Bucket=dp1350-custody
      --set-string "pagesWalCustodian.permitS3Prefix=control/helm-rehearsal/${release}"
      --set-string "pagesWalCustodian.trustStoreConfigMap=${release}-trust" --set-string pagesWalCustodian.spoolSize=1Gi)
    if [[ $probe == configured ]]; then
      values+=(--set-string pagesWalCustodian.drainProbe.host=dp1350-pg-meta --set-string pagesWalCustodian.drainProbe.database=datapipelines
        --set-string "pagesWalCustodian.drainProbe.secret=${release}-meta-mon"
        --set-json "pagesWalCustodian.drainProbe.sources={\"${system[content]}\":{\"host\":\"dp1350-pg-content\",\"port\":5432,\"database\":\"dp1350_content\",\"secret\":\"${release}-content-mon\"}}")
    fi
    helm template "$release" "$CHART_DIR" -n "$ns" "${values[@]}" -s templates/pages-wal-custodian.yaml >"$manifest"
    ! grep -Fq DP_PAGES_STORE_JVM_TMPDIR "$manifest"
    pod="$(awk '/^kind: StatefulSet/{f=1} f && /^  name:/{print $2; exit}' "$manifest")-0"
    kube apply -f "$manifest" >/dev/null
    await 120 "both receivers" streaming
    uid=$(pod_uid); helper_container=$(helper_id); first=$(receivers "${system[content]}")
    [[ $first =~ ^[0-9a-f-]{36}$ && $(receivers "${system[meta]}") == "$first" ]]
    [[ $(kube get pod "$pod" -o jsonpath='{.status.containerStatuses[*].imageID}' | tr ' ' '\n' | sort -u) == "${op_named%:*}@${op_digest}" ]]

    if [[ $probe == configured ]]; then
      # The helper's token reads its own Pod and nothing else. The receiver has no token and cannot write the socket directory.
      kube run "${release}-sibling" --image=localhost:15360/dp1350/tiny:1 --restart=Never --overrides='{"spec":{"containers":[{"name":"sibling","image":"localhost:15360/dp1350/tiny:1","command":["sleep","300"],"resources":{"limits":{"cpu":"100m","memory":"64Mi"}}}]}}' >/dev/null
      cat >"$work/RbacProbe.java" <<'JEOF'
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.security.cert.*;
import javax.net.ssl.*;
public class RbacProbe {
  public static void main(String[] a) throws Exception {
    Path account = Path.of("/var/run/secrets/kubernetes.io/serviceaccount");
    KeyStore keys = KeyStore.getInstance(KeyStore.getDefaultType());
    keys.load(null);
    int i = 0;
    for (Certificate c : CertificateFactory.getInstance("X.509").generateCertificates(
        new ByteArrayInputStream(Files.readAllBytes(account.resolve("ca.crt"))))) keys.setCertificateEntry("c" + i++, c);
    TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trust.init(keys);
    SSLContext tls = SSLContext.getInstance("TLS");
    tls.init(null, trust.getTrustManagers(), null);
    HttpClient client = HttpClient.newBuilder().sslContext(tls).build();
    String token = Files.readString(account.resolve("token")).trim();
    String pods = "https://" + System.getenv("KUBERNETES_SERVICE_HOST") + ":" + System.getenv("KUBERNETES_SERVICE_PORT")
        + "/api/v1/namespaces/" + a[0] + "/pods";
    StringBuilder out = new StringBuilder();
    for (String path : new String[] {"/" + a[1], "/" + a[2], ""}) {
      HttpRequest request = HttpRequest.newBuilder(URI.create(pods + path)).header("Authorization", "Bearer " + token).build();
      out.append(client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).append(' ');
    }
    System.out.println(out.toString().trim());
  }
}
JEOF
      javac -d "$work" "$work/RbacProbe.java"
      kube wait --for=condition=Ready "pod/${release}-sibling" --timeout=60s >/dev/null
      rbac=$(base64 -w0 "$work/RbacProbe.class" | kube exec -i "$pod" -c dp-pages-permit-helper -- bash -c \
        "base64 -d >/tmp/RbacProbe.class; java -cp /tmp RbacProbe '$ns' '$pod' '${release}-sibling' 2>/dev/null")
      echo "RBAC own/sibling/list=$rbac"
      [[ $rbac == "200 403 403" ]]
      ! kube exec "$pod" -c pages-wal-custodian -- test -e /var/run/secrets/kubernetes.io/serviceaccount/token
      ! kube exec "$pod" -c pages-wal-custodian -- touch /run/dp-pages/permit/refused 2>/dev/null

      # A session that the first start left on one primary outlives its container.
      sql content "dp-pages-wal-$first" "SELECT pg_sleep(600)" >/dev/null 2>&1 &
      old_session=$!
      lingering() { [[ $(sql content rehearsal "SELECT count(*) FROM pg_stat_activity WHERE application_name = 'dp-pages-wal-$first' AND query LIKE '%pg_sleep(600)%'") == 1 ]]; }
      await 10 "the lingering session" lingering
    fi

    # The first starts may have come before the helper's socket. Only what follows the first grant is counted.
    started=$(restarts)
    kube exec "$pod" -c pages-wal-custodian -- bash -c 'kill -TERM 1' || true
    refused_twice() { (($(restarts) >= started + 2)); }
    await 90 "two refused starts" refused_twice
    charged=$(receivers "${system[content]}")
    [[ $charged == "$first" ]] || { echo "A successor replaced $first with $charged" >&2; exit 1; }
    [[ $(sql content rehearsal "SELECT active FROM pg_replication_slots WHERE slot_name = '$slot'") == f ]]
    # The kubelet drops a container's log for a moment around each restart, so either instance may show the answer.
    answered() { { kube logs "$pod" -c pages-wal-custodian --previous; kube logs "$pod" -c pages-wal-custodian; } 2>/dev/null | grep -F '{"code":"page.unavailable"}' >/dev/null; }
    await 60 "the refusal of a successor" answered
    echo "SUCCESSOR_BLOCKED probe=$probe charged=$charged restarts=$(restarts)"

    if [[ $probe == configured ]]; then
      kill "$old_session"; wait "$old_session" 2>/dev/null || true; old_session=
      sql content rehearsal "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = 'dp-pages-wal-$first'" >/dev/null
      await 90 "the successor" streaming
      second=$(receivers "${system[content]}")
      [[ $second =~ ^[0-9a-f-]{36}$ && $second != "$first" && $(receivers "${system[meta]}") == "$second" ]]
      senders=$(sql content rehearsal "SELECT string_agg(application_name, ' ') FROM pg_stat_replication r JOIN pg_replication_slots s ON s.active_pid = r.pid WHERE s.slot_name = '$slot'")
      [[ $senders == "dp-pages-wal-$second" ]]
      echo "SUCCESSOR_ADMITTED start=$second"
    fi
    [[ $(pod_uid) == "$uid" && $(helper_id) == "$helper_container" ]] || { echo "The Pod or its helper was replaced" >&2; exit 1; }
    echo "HELM_REHEARSAL_OK probe=$probe pod=$pod uid=$uid restarts=$(restarts) image=$op_digest"
    ;;

  *)
    echo "Unknown custody-fixture operation: $op" >&2
    exit 2
    ;;
esac
