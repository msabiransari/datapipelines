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

  helm-template-refusal)
    # args: <helm-bin> -- <helm template args...>
    helm_bin=$1; shift
    [[ "${1:-}" == "--" ]] && shift
    "$helm_bin" template dp-refusal "$CHART_DIR" "$@"
    ;;

  helm-rehearsal)
    # Live Kind/Helm rehearsal against the dp1350 fixture:
    # 1. Renders and installs pages-wal-custodian StatefulSet + own-Pod GET Role/RoleBinding/SA.
    # 2. Verifies helper projected token: GET own Pod -> 200, GET sibling Pod -> 403, LIST Pods -> 403.
    # 3. Verifies receiver container has no SA token and mounts /run/dp-pages/permit read-only.
    # 4. Provisions 14/3 reservation in dp1350-s3, acquires receiver grant, kills receiver in-place,
    #    verifies successor grant after termination + drain probe with peak receiver charge == 1.
    # 5. Cleans up every object created in dp1350 namespace.
    # args: <fixture-dir> <operator-image> <release-name>
    F=$1; op_image=$2; release=$3
    export PATH="$F/bin:$PATH"
    export KUBECONFIG="$F/kubeconfig"
    ns="dp1350"
    kubectl config use-context kind-dp1350-fx >/dev/null

    # Extract S3 control writer keys from fixture secrets.
    s3_access=$(awk -F= '/^AWS_ACCESS_KEY_ID=/{print $2}' "$F/secrets/s3-control-writer.env")
    s3_secret=$(awk -F= '/^AWS_SECRET_ACCESS_KEY=/{print $2}' "$F/secrets/s3-control-writer.env")
    arch_access=$(awk -F= '/^AWS_ACCESS_KEY_ID=/{print $2}' "$F/secrets/s3-archive-writer.env")
    arch_secret=$(awk -F= '/^AWS_SECRET_ACCESS_KEY=/{print $2}' "$F/secrets/s3-archive-writer.env")
    repl_pass=$(cat "$F/secrets/dp1350_content_repl.password")

    op_repo="${op_image%:*}"
    op_tag="${op_image##*:}"
    if [[ "$op_image" == *@sha256:* ]]; then
      op_repo="${op_image%@*}"
      op_tag="${op_image##*@}"
    fi

    manifest=$(mktemp)
    probe_dir=$(mktemp -d)
    cleanup() {
      kubectl delete -n "$ns" -f "$manifest" --ignore-not-found --wait=true --timeout=60s >/dev/null 2>&1 || true
      kubectl delete secret -n "$ns" \
        "${release}-app-secret" "${release}-profile" "${release}-repl" \
        "${release}-archive" "${release}-permit" --ignore-not-found >/dev/null 2>&1 || true
      kubectl delete configmap -n "$ns" "${release}-s3-trust" --ignore-not-found >/dev/null 2>&1 || true
      kubectl delete pod -n "$ns" "${release}-sibling" --ignore-not-found --wait=true --timeout=60s >/dev/null 2>&1 || true
      rm -rf "$manifest" "$probe_dir"
    }
    trap cleanup EXIT

    # Pre-compile tiny Java 21 probe classes on the host (the operator image is a JRE without javac).
    cat > "$probe_dir/RbacProbe.java" <<'JEOF'
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.security.*;
import java.security.cert.*;
import javax.net.ssl.*;
public class RbacProbe {
  public static void main(String[] a) throws Exception {
    String tok = Files.readString(Path.of("/var/run/secrets/kubernetes.io/serviceaccount/token")).trim();
    byte[] ca = Files.readAllBytes(Path.of("/var/run/secrets/kubernetes.io/serviceaccount/ca.crt"));
    CertificateFactory cf = CertificateFactory.getInstance("X.509");
    KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
    ks.load(null);
    int i = 0;
    for (java.security.cert.Certificate c : cf.generateCertificates(new ByteArrayInputStream(ca))) ks.setCertificateEntry("c" + (i++), c);
    TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    tmf.init(ks);
    SSLContext ssl = SSLContext.getInstance("TLS");
    ssl.init(null, tmf.getTrustManagers(), null);
    HttpClient hc = HttpClient.newBuilder().sslContext(ssl).build();
    String base = "https://" + System.getenv("KUBERNETES_SERVICE_HOST") + ":" + System.getenv("KUBERNETES_SERVICE_PORT");
    int own = hc.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/namespaces/" + a[0] + "/pods/" + a[1])).header("Authorization", "Bearer " + tok).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    int sib = hc.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/namespaces/" + a[0] + "/pods/" + a[2])).header("Authorization", "Bearer " + tok).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    int lst = hc.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/namespaces/" + a[0] + "/pods")).header("Authorization", "Bearer " + tok).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    System.out.println("own=" + own + ",sibling=" + sib + ",list=" + lst);
  }
}
JEOF
    cat > "$probe_dir/GrantReq.java" <<'JEOF'
import java.net.*;
import java.nio.*;
import java.nio.channels.*;
import java.nio.file.*;
public class GrantReq {
  public static void main(String[] a) throws Exception {
    byte[] body = ("{\"start_uuid\":\"" + a[0] + "\",\"system_identifier\":\"7724069463729000482\"}").getBytes("UTF-8");
    try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX)) {
      ch.connect(UnixDomainSocketAddress.of(Path.of("/run/dp-pages/permit/helper.sock")));
      ByteBuffer hdr = ByteBuffer.allocate(4).putInt(body.length).flip();
      while (hdr.hasRemaining()) ch.write(hdr);
      ByteBuffer pl = ByteBuffer.wrap(body);
      while (pl.hasRemaining()) ch.write(pl);
      ch.shutdownOutput();
      ByteBuffer rh = ByteBuffer.allocate(4);
      while (rh.hasRemaining()) if (ch.read(rh) < 0) throw new RuntimeException("eof");
      int len = rh.flip().getInt();
      ByteBuffer rb = ByteBuffer.allocate(len);
      while (rb.hasRemaining()) if (ch.read(rb) < 0) throw new RuntimeException("eof2");
      System.out.println(new String(rb.array(), "UTF-8"));
    }
  }
}
JEOF
    javac -d "$probe_dir" "$probe_dir/RbacProbe.java" "$probe_dir/GrantReq.java"
    rbac_b64=$(base64 -w0 "$probe_dir/RbacProbe.class")
    grant_b64=$(base64 -w0 "$probe_dir/GrantReq.class")

    mon_pass=$(cat "$F/secrets/dp1350_content_mon.password")
    # Create disposable test Secrets and S3 truststore ConfigMap for the enrolled rehearsal.
    kubectl create secret generic -n "$ns" "${release}-app-secret" \
      --from-literal=SPRING_DATASOURCE_PASSWORD=placeholder \
      --from-literal=DATAPIPELINES_SECURITY_JWT_SECRET=0123456789abcdef0123456789abcdef \
      --from-literal=DATAPIPELINES_CREDENTIALS_ENCRYPTION_KEY=0123456789abcdef0123456789abcdef >/dev/null
    kubectl create secret generic -n "$ns" "${release}-profile" \
      --from-literal=profile.json='{"installation_id":"11111111-1111-4111-8111-111111111111"}' >/dev/null
    kubectl create secret generic -n "$ns" "${release}-repl" \
      --from-literal=content="{\"username\":\"dp1350_content_repl\",\"password\":\"${repl_pass}\"}" >/dev/null
    kubectl create secret generic -n "$ns" "${release}-archive" \
      --from-literal=s3="{\"access_key\":\"${arch_access}\",\"secret_key\":\"${arch_secret}\"}" >/dev/null
    kubectl create secret generic -n "$ns" "${release}-permit" \
      --from-literal=access_key="$s3_access" \
      --from-literal=secret_key="$s3_secret" \
      --from-literal=mon_password="$mon_pass" >/dev/null
    kubectl create configmap -n "$ns" "${release}-s3-trust" \
      --from-file=s3-truststore.p12="$F/tls/s3-truststore.p12" >/dev/null

    # Render ONLY the pages-wal-custodian template (ServiceAccount, Role, RoleBinding, Service, StatefulSet).
    helm template "$release" "$CHART_DIR" -n "$ns" \
      --set "existingSecret=${release}-app-secret" \
      --set pages.admissionMode=enrolled \
      --set pagesWalCustodian.uploadCycleSeconds=60 \
      --set-string "pagesWalCustodian.image.repository=${op_repo}" \
      --set-string "pagesWalCustodian.image.tag=${op_tag}" \
      --set-string "pagesWalCustodian.profileSecret=${release}-profile" \
      --set-string "pagesWalCustodian.replicationSecret=${release}-repl" \
      --set-string "pagesWalCustodian.archiveSecret=${release}-archive" \
      --set-string "pagesWalCustodian.permitControlSecret=${release}-permit" \
      --set-string "pagesWalCustodian.permitS3Endpoint=https://dp1350-s3:9000" \
      --set-string "pagesWalCustodian.permitS3Bucket=dp1350-custody" \
      --set-string "pagesWalCustodian.permitS3Prefix=control/helm-rehearsal/${release}" \
      -s templates/pages-wal-custodian.yaml > "$manifest"

    # Verify rendered manifest has the exact required RBAC and security fields before applying.
    grep -Fq 'verbs: ["get"]' "$manifest"
    grep -Fq 'automountServiceAccountToken: false' "$manifest"
    grep -Fq 'DP_PAGES_STORE_UPLOAD_CYCLE_SECONDS' "$manifest"
    ! grep -Fq 'DP_PAGES_STORE_JVM_TMPDIR' "$manifest"

    sts_name=$(awk '/^kind: StatefulSet/{f=1} f && /^  name:/{print $2; exit}' "$manifest")
    pod_name="${sts_name}-0"

    # Patch only rehearsal harness details: digest-pinned image reference, fixture S3 truststore mount,
    # live PG drain-probe env (dp1350_content_mon), Pod resource limits, and deterministic SIGTERM trap on receiver.
    python3 - "$manifest" "$op_image" "$release" <<'PY'
import sys, yaml
docs = [d for d in yaml.safe_load_all(open(sys.argv[1])) if d]
op_img, release = sys.argv[2], sys.argv[3]
for d in docs:
    if d.get("kind") == "StatefulSet":
        spec = d["spec"]["template"]["spec"]
        spec["volumes"].append({"name": "s3-trust", "configMap": {"name": f"{release}-s3-trust"}})
        for c in spec["containers"]:
            c["image"] = op_img
            c["resources"] = {"limits": {"cpu": "500m", "memory": "512Mi"}, "requests": {"cpu": "100m", "memory": "128Mi"}}
            if c["name"] == "dp-pages-permit-helper":
                c["volumeMounts"].append({"name": "s3-trust", "mountPath": "/run/dp-pages/s3-trust", "readOnly": True})
                c["env"].extend([
                    {"name": "JDK_JAVA_OPTIONS", "value": "-Djavax.net.ssl.trustStore=/run/dp-pages/s3-trust/s3-truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit"},
                    {"name": "DP_PAGES_DRAIN_PROBE_HOST", "value": "dp1350-pg-content"},
                    {"name": "DP_PAGES_DRAIN_PROBE_PORT", "value": "5432"},
                    {"name": "DP_PAGES_DRAIN_PROBE_DB", "value": "dp1350_content"},
                    {"name": "DP_PAGES_DRAIN_PROBE_USER", "value": "dp1350_content_mon"},
                    {"name": "DP_PAGES_DRAIN_PROBE_PASSWORD", "valueFrom": {"secretKeyRef": {"name": f"{release}-permit", "key": "mon_password"}}},
                ])
                c["command"] = ["bash", "-c",
                    "/opt/dp-pages-store/bin/dp-pages-permit-helper provision-reservation "
                    "--system-identifier 7724069463729000482 --generation 1 "
                    "--usable-connections 14 --usable-wal-senders 3 --runtime-allowance 8 --cli-allowance 2 && "
                    "exec /opt/dp-pages-store/bin/dp-pages-permit-helper serve-receiver "
                    "--socket /run/dp-pages/permit/helper.sock --allowed-user datapipelines"]
            elif c["name"] == "pages-wal-custodian":
                c["command"] = ["bash", "-c", "trap 'exit 143' TERM; sleep 300 & wait"]
with open(sys.argv[1], "w") as fh:
    yaml.safe_dump_all(docs, fh)
PY

    kubectl apply -n "$ns" -f "$manifest" >/dev/null
    kubectl wait -n "$ns" --for=condition=Ready "pod/${pod_name}" --timeout=120s >/dev/null

    # Create a sibling Pod in the same namespace to verify helper SA gets HTTP 403 on sibling GET and HTTP 403 on LIST.
    kubectl run -n "$ns" "${release}-sibling" --image=localhost:15360/dp1350/tiny:1 --restart=Never \
      --overrides='{"spec":{"containers":[{"name":"sibling","image":"localhost:15360/dp1350/tiny:1","command":["sleep","120"],"resources":{"limits":{"cpu":"100m","memory":"64Mi"}}}]}}' >/dev/null
    kubectl wait -n "$ns" --for=condition=Ready "pod/${release}-sibling" --timeout=60s >/dev/null

    # 1. Live HTTPS RBAC proof from inside dp-pages-permit-helper using its projected SA token & kube-root-ca.crt:
    # GET own Pod -> 200, GET sibling Pod -> 403, LIST Pods -> 403!
    rbac_http=$(kubectl exec -n "$ns" "$pod_name" -c dp-pages-permit-helper -- bash -c "
      printf '%s' '$rbac_b64' | base64 -d > /tmp/RbacProbe.class
      java -cp /tmp RbacProbe '$ns' '$pod_name' '${release}-sibling'
    ")
    echo "RBAC_HTTP=$rbac_http"
    [[ "$rbac_http" == "own=200,sibling=403,list=403" ]] || { echo "Unexpected live RBAC HTTP codes: $rbac_http" >&2; exit 1; }

    # 2. Verify pages-wal-custodian has NO service account token and /run/dp-pages/permit is read-only!
    if kubectl exec -n "$ns" "$pod_name" -c pages-wal-custodian -- test -e /var/run/secrets/kubernetes.io/serviceaccount/token; then
      echo "Receiver container unexpectedly has SA token" >&2
      exit 1
    fi
    if kubectl exec -n "$ns" "$pod_name" -c pages-wal-custodian -- touch /run/dp-pages/permit/should-fail 2>/dev/null; then
      echo "Receiver container could write /run/dp-pages/permit" >&2
      exit 1
    fi

    # 3. Verify receiverRestartsInPlace over real UDS + real S3 (dp1350-s3) + real PG drain probe (dp1350-pg-content):
    start1="11111111-2222-4333-8444-555555555501"
    start2="11111111-2222-4333-8444-555555555502"
    request_grant() {
      local suuid=$1
      kubectl exec -n "$ns" "$pod_name" -c pages-wal-custodian -- bash -c "
        printf '%s' '$grant_b64' | base64 -d > /tmp/GrantReq.class
        java -cp /tmp GrantReq '$suuid'
      "
    }

    for _ in $(seq 1 30); do
      if kubectl exec -n "$ns" "$pod_name" -c pages-wal-custodian -- test -S /run/dp-pages/permit/helper.sock 2>/dev/null; then
        break
      fi
      sleep 1
    done

    g1=$(request_grant "$start1")
    echo "GRANT1=$g1"
    echo "$g1" | grep -Fq '"status":"ok"'

    # Kill pages-wal-custodian container IN PLACE (same Pod UID & node!) and wait for restartCount == 1 & Ready!
    uid_before=$(kubectl get pod -n "$ns" "$pod_name" -o jsonpath='{.metadata.uid}')
    node_before=$(kubectl get pod -n "$ns" "$pod_name" -o jsonpath='{.spec.nodeName}')
    kubectl exec -n "$ns" "$pod_name" -c pages-wal-custodian -- kill -TERM 1 || true
    for _ in $(seq 1 60); do
      rc=$(kubectl get pod -n "$ns" "$pod_name" -o jsonpath='{.status.containerStatuses[?(@.name=="pages-wal-custodian")].restartCount}' 2>/dev/null || echo 0)
      ready=$(kubectl get pod -n "$ns" "$pod_name" -o jsonpath='{.status.containerStatuses[?(@.name=="pages-wal-custodian")].ready}' 2>/dev/null || echo false)
      if [[ "$rc" -ge 1 && "$ready" == "true" ]]; then
        break
      fi
      sleep 1
    done
    uid_after=$(kubectl get pod -n "$ns" "$pod_name" -o jsonpath='{.metadata.uid}')
    node_after=$(kubectl get pod -n "$ns" "$pod_name" -o jsonpath='{.spec.nodeName}')
    rc_after=$(kubectl get pod -n "$ns" "$pod_name" -o jsonpath='{.status.containerStatuses[?(@.name=="pages-wal-custodian")].restartCount}')
    [[ "$uid_before" == "$uid_after" ]] || { echo "Pod UID changed during in-place restart" >&2; exit 1; }
    [[ "$node_before" == "$node_after" ]] || { echo "Pod node changed during in-place restart" >&2; exit 1; }
    [[ "$rc_after" -ge 1 ]] || { echo "Expected restartCount >= 1, got $rc_after" >&2; exit 1; }

    # Request start #2 grant after in-place restart -> helper verifies lastState.terminated + running containerID
    # via live own-Pod GET 200 AND verifies zero active WAL sender on dp1350-pg-content, replacing prior grant (peak charge == 1)!
    g2=$(request_grant "$start2")
    echo "GRANT2=$g2"
    echo "$g2" | grep -Fq '"status":"ok"'

    state=$(kubectl exec -n "$ns" "$pod_name" -c dp-pages-permit-helper -- \
      /opt/dp-pages-store/bin/dp-pages-permit-helper read-reservation --system-identifier 7724069463729000482)
    echo "PERMIT_STATE=$state"
    echo "$state" | grep -Fq "$start2"
    ! echo "$state" | grep -Fq "$start1"
    echo "HELM_REHEARSAL_OK pod=$pod_name node=$node_after uid=$uid_after restarts=$rc_after rbac=$rbac_http"
    ;;

  *)
    echo "Unknown custody-fixture operation: $op" >&2
    exit 2
    ;;
esac
