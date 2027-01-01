#!/usr/bin/env bash
# docs-audit.sh — mechanical consistency guard for the spec set.
#
# Checks (all must pass; exit 1 on any failure):
#   A. Cross-reference anchors: every](file.md#anchor) link resolves to a real
#      heading in the target file (GitHub slug rules).
#   B. Config-key authority: every `datapipelines.*` dotted key used anywhere
#      is defined in docs/configuration.md (metric names defined in
#      docs/observability.md are also allowed).
#   C. Error-code catalog: every error code used anywhere exists in
#      docs/pipeline-contract.md (§12/§13, the single catalog). Audit-event
#      names from enums.md §15 are exempt (events, not error codes), and so are
#      STRUCTURED LOG event names defined in observability.md §3.4A — a log line's
#      `event=` is neither an error code nor an audit row, and observability.md is
#      its authority the same way it is for metric names in check B.
#      Permissions (#307): every BACKTICKED dotted name whose first segment is one
#      of the auth.md §7.6 catalog's OWN families (derived from the parsed catalog,
#      never a hand list) must be defined there — 307 added the 12 families the
#      code alternation cannot see (api_key, execution, parameter_set, user, ...).
#      The name is accepted when ANY catalog defines it (permission, §12/§13 code,
#      or event) and refused when none does — a misspelt `parameter_set.raed` is
#      in neither. Filenames (.md/.js/.css) and fenced code (JSON paths) are not
#      citations.
#   D. Forbidden legacy spellings (renamed/removed in the 2026-08 campaign, and the
#      pre-075/pre-081 deployment names) outside Change Log sections. Check D alone
#      also scans the non-`docs/` files a deployer actually copies from — README.md,
#      deploy/**, app.sh, scripts/*.sh — because a stale `deploy/.env` in a compose
#      header misleads exactly as much as one in a spec, and 081's whole job was
#      deleting files whose names are still typed from memory.
#   E. Cited test files (#527): every `<Name>Test.kt` token a document cites —
#      docs/*.md, README.md, DEVELOPMENT.md, examples/**/README.md — must be the
#      basename of a tracked Kotlin file: a test renamed (or never written)
#      survives in prose exactly the way a deleted deploy file does in check D
#      (the README that named a proxy E2E class nobody ever wrote). A token
#      preceded by `*` is a naming PATTERN (`*IntegrationTest.kt` in
#      module-structure.md), not a citation; Change Log sections and
#      removed/renamed lines are exempt with check D's mechanism (a row that
#      RECORDS the old name is history, not a live pointer).
#
# docs/SPEC-REVIEW-2026-08.md is exempt from B–E: it is the historical record
# of the old spellings. Change Log sections are exempt from D and E for the same
# reason. DB_CLOSE_DELAY is only flagged inside a JDBC URL — prose explaining
# why the flag is absent is deliberate and allowed.
#
# A doc whose Status line reads `design (not yet normative` is exempt from C
# ONLY: a design doc PROPOSES error codes, and the code lands in §13 with the
# implementation, not with the proposal (MISTAKES.md — a catalogued code split
# from its constant leaves main red between the two). The exemption is keyed on
# the doc's own Status line, so it evaporates the moment the doc goes normative
# and the audit then demands the catalog rows. Exempted docs are printed on
# every run so the debt stays visible rather than silent.
#
# 242a: the SERVED manual is an input too — `:modules:mcp-server:docsExport` renders
# the document set the deployment serves into build/skill-docs/, and checks A–C run
# over those files the same as the spec set (the manual is agent-facing prose; it
# drifts like any doc). A missing or empty directory is a failure, not a skip: run
# the export first.
#
# Born 2026-08-07 (SPEC-REVIEW-2026-08 Phase 3). Baseline: exit 0 on the
# v1.1–v1.3 spec set; self-test: scripts/docs-audit.sh --self-test doctors a
# temp copy and must exit 1.

set -euo pipefail
cd "$(dirname "$0")/.."

if [[ "${1:-}" == "--self-test" ]]; then
  tmp=$(mktemp -d)
  trap 'rm -rf "$tmp"' EXIT
  cp -R docs DEVELOPMENT.md scripts README.md app.sh "$tmp/"
  mkdir -p "$tmp/deploy/env" "$tmp/deploy/sample-data"
  cp deploy/*.yml deploy/secrets.env.example "$tmp/deploy/"
  cp deploy/env/*.env "$tmp/deploy/env/"
  cp deploy/sample-data/*.sh "$tmp/deploy/sample-data/"
  # The rendered-manual input: the self-test copy has no build, so seed the same
  # shape docsExport produces (one stub document + the index) — a defect planted in
  # build/skill-docs must fail exactly like one in docs/.
  mkdir -p "$tmp/build/skill-docs"
  printf -- '---\narea: core\nlayer: core\npurpose: stub.\n---\n\n# Stub export\n\nCites `pipeline.validation.nonexistent_code` when doctored.\n' \
    > "$tmp/build/skill-docs/stub.md"
  printf -- '# index\n' > "$tmp/build/skill-docs/index.md"
  # Check E's resolution set: the tmp copy is not a git repo, so seed the manifest
  # E falls back to from the REAL tree — the same stand-in shape as the skill-docs
  # stubs above (without it every real citation in docs/ would be flagged).
  git ls-files '*.kt' | sed 's|.*/||' | sort -u > "$tmp/build/known-tests.txt"
  # Introduce one defect per check class. The heading first CLOSES staging.md's Change
  # Log section (the doc's last section): checks C and D exempt Change Log lines, so
  # defects appended bare at EOF were placebo — the self-test passed on A and B alone
  # while a dead C or D check would have gone unnoticed (found 2026-09-02, 051 T28:
  # the newly-added workspace defect didn't fail until this heading existed).
  {
    echo '## Self-test probe section (never shipped)'
    echo '[bad link](pipeline-contract.md#no-such-section)'
    echo 'Uses `datapipelines.no.such-key` here.'
    echo 'Raises `pipeline.validation.nonexistent_code` here.'
    echo 'Raises `workspace.nonexistent_code` here.'
    echo 'Raises `schedule.nonexistent_code` here.'
    echo 'Records `schedule.nonexistent_event` here.'
    echo 'Logs `scheduler.nonexistent_event` here.'
    echo 'Raises `parameter.evaluate.nonexistent_code` here.'
    echo 'Cites `user.raed` here.'
    echo 'Cites `page.invalid_design` and `page.read` here.'
    echo 'Raises `page.nonexistent_code` here.'
    echo 'Raises `shape.nonexistent_code` here.'
    echo 'Raises `content.nonexistent_code` here.'
    echo 'Reads `docs.css` here.'
    echo 'Reads `auth.css` here.'
    echo 'Runs /app/datapipelines.jar here.'
    echo 'Raises `auth.nonexistent_code` here.'
    echo '```'
    echo 'a fenced JSON path cites `user.name`'
    echo '```'
    echo 'Legacy `terminal_node_id` mention.'
    echo 'Cites NoSuchThingTest.kt here.'
    echo
    echo '## Change Log (self-test probe)'
    echo '- v0.0 — mentions NoSuchThingTest.kt in a Change Log row: history, not a citation.'
  } >> "$tmp/docs/staging.md"
  # Prose in the defining document must never declare a code by mentioning it.
  echo '## Citation probe' >> "$tmp/docs/pipeline-contract.md"
  echo 'See page.nonexistent_code here.' >> "$tmp/docs/pipeline-contract.md"
  # D over the NON-docs scan set, which checks A-C never reach: a header that still
  # sends a deployer to a file 081 deleted must fail exactly like a stale spec line.
  echo '# see deploy/env/posture/development.env' >> "$tmp/deploy/compose.yml"
  # The doctoring must fail EXACTLY as planted (#307's non-vacuity: the probe count,
  # the permission and auth probes CAUGHT, and the negatives — the docs.css/auth.css
  # filenames and the fenced JSON path — never named). 18 = A:1 B:1 C:13 (12 codes/events + the
  # permission probe) D:2 E:1 (the invented test-file citation; its Change-Log twin
  # is exempt, so exactly ONE 'cited test file not in tree' line may appear).
  out=$( (cd "$tmp" && bash scripts/docs-audit.sh 2>&1) || true)
  if echo "$out" | grep -q "permission not in auth.md" && \
     [ "$(printf '%s\n' "$out" | grep -c 'error code not in pipeline-contract catalog: page\.nonexistent_code')" -eq 2 ] && \
     echo "$out" | grep -q 'error code not in pipeline-contract catalog: shape\.nonexistent_code' && \
     echo "$out" | grep -q 'error code not in pipeline-contract catalog: content\.nonexistent_code' && \
     echo "$out" | grep -q "user\.raed" && \
     echo "$out" | grep -q "cited test file not in tree: NoSuchThingTest\.kt" && \
     [ "$(printf '%s\n' "$out" | grep -c 'cited test file not in tree')" -eq 1 ] && \
     ! echo "$out" | grep -E "docs\.css|auth\.css|user\.name|datapipelines\.jar" | grep -q "^  " && \
     [ "$(printf '%s\n' "$out" | grep -c '^  [A-E] ')" -eq 18 ]; then
    echo "self-test OK: doctored docs fail with all 18 planted defects — the permission, auth and invented test-file probes caught; the filename, fence, jar-path and Change-Log-row negatives clean"
    exit 0
  else
    echo "SELF-TEST FAILED: doctored docs did not fail exactly as planted (expected 18 failures, the user.raed permission, auth.nonexistent_code and invented test-file citation caught, no docs.css/auth.css/user.name/datapipelines.jar line, the Change-Log row not flagged)" >&2
    printf '%s\n' "$out" | tail -25 >&2
    exit 1
  fi
fi

python3 - <<'PY'
import re, sys, glob, os, subprocess

DOCS = sorted(glob.glob("docs/*.md")) + ["DEVELOPMENT.md"]
# 242a — the rendered manual (docsExport's output) joins the A–C scan set. A missing
# or empty export is a failure with the fix in the message, never a silent skip.
RENDERED_DIR = "build/skill-docs"
RENDERED = sorted(glob.glob(RENDERED_DIR + "/*.md"))
if not RENDERED:
    print("docs-audit: " + RENDERED_DIR + "/ is missing or empty — run ./gradlew :modules:mcp-server:docsExport first")
    sys.exit(1)
DOCS += RENDERED
# This script IS the catalogue of forbidden spellings, so it names every one of them;
# and the spec review is the historical record of the old ones.
EXEMPT_HISTORY = {"docs/SPEC-REVIEW-2026-08.md", "scripts/docs-audit.sh"}
failures = []

def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()

texts = {p: read(p) for p in DOCS}

# Docs that declare themselves not-yet-normative may propose error codes the
# catalog does not carry yet (check C only — B and D still apply in full).
NOT_YET_NORMATIVE = re.compile(r"^\*\*Status:\*\*\s*design \(not yet normative", re.M)
EXEMPT_PROPOSED = {p for p, t in texts.items() if NOT_YET_NORMATIVE.search(t)}

def gh_slug(heading):
    h = heading.strip().lower()
    h = re.sub(r"`", "", h)
    out = []
    for ch in h:
        if ch.isalnum() or ch in "_- ":
            out.append(ch)
        # other chars (., :, (, ), ?, ↔, —, /, |, ⊂ …) are dropped
    return "".join(out).replace(" ", "-")

# Heading slugs per file (with GitHub duplicate suffixing)
slugs = {}
for p, t in texts.items():
    seen, s = {}, set()
    for m in re.finditer(r"^#{1,6}\s+(.+?)\s*$", t, re.M):
        base = gh_slug(m.group(1))
        n = seen.get(base, 0)
        s.add(base if n == 0 else f"{base}-{n}")
        seen[base] = n + 1
    slugs[p] = s

# ---- A. cross-reference anchors -------------------------------------------
for p, t in texts.items():
    for m in re.finditer(r"\]\(([A-Za-z0-9._\-]+\.md)(#[^)\s]+)?\)", t):
        target, anchor = m.group(1), m.group(2)
        tpath = os.path.join(os.path.dirname(p) or ".", target)
        tpath = os.path.normpath(tpath)
        if tpath == "README.md" and p == "DEVELOPMENT.md":
            tpath = "docs/README.md"
        if tpath not in texts and not os.path.exists(tpath):
            failures.append(f"A {p}: link target missing: {target}")
            continue
        if anchor:
            tkey = tpath if tpath in texts else None
            tslugs = slugs.get(tkey, set())
            if tkey and anchor[1:] not in tslugs:
                failures.append(f"A {p}: dead anchor {target}{anchor}")

# ---- helpers for B/C -------------------------------------------------------
def strip_fences(t):
    """Remove fenced code blocks (Kotlin/SQL/YAML snippets are not doc claims)."""
    return re.sub(r"^```.*?^```", "", t, flags=re.M | re.S)

def body_lines(t):
    """Lines outside Change Log sections and outside code fences."""
    in_changelog = in_fence = False
    for i, line in enumerate(t.splitlines(), 1):
        if line.startswith("```"):
            in_fence = not in_fence
            continue
        if re.match(r"^#{1,6}\s", line):
            in_changelog = bool(re.search(r"change\s*log", line, re.I))
        if not in_changelog and not in_fence:
            yield i, line

# ---- B. config-key authority ----------------------------------------------
# (?<![.\w]) rejects package names like co.datapipelines.datasources.crypto
# A `/`-preceded name is a filesystem path, not a config key (#743): the image's
# jar path is `/app/datapipelines.jar`, which the lookbehind below must not read
# as a `datapipelines.jar` key — the §3.1 entrypoint bullet quotes it verbatim.
KEY_RE = r"(?<![.\w/])datapipelines(?:\.[a-z0-9][a-z0-9-]*)+"
defined = set()
for src in ("docs/configuration.md", "docs/observability.md"):
    if src in texts:
        defined |= set(re.findall(KEY_RE, texts[src]))

def key_ok(k):
    if k in defined:
        return True
    return any(d.startswith(k + ".") for d in defined) or any(k.startswith(d + ".") for d in defined)

for p, t in texts.items():
    if p in EXEMPT_HISTORY or p in ("docs/configuration.md", "docs/observability.md"):
        continue
    for k in sorted(set(re.findall(KEY_RE, strip_fences(t)))):
        if not key_ok(k):
            failures.append(f"B {p}: config key not defined in configuration.md: {k}")

# ---- C. error-code catalog -------------------------------------------------
# Lookbehind rejects sub-paths of longer dotted names (spring.datasource.url,
# datapipelines.auth.*); lookahead rejects hyphen-continuations (result.ttl-min).
# `endpoint` joined in 074 on BOTH sides: the alternation below (so endpoint.* error
# codes are checked against §13.14) and the §15 event extraction (so the endpoint.*
# AUDIT events are recognised as events rather than demanded as catalog codes).
# `mcp` joined the alternation in 052 so the mcp.tool.* audit events are checked
# against Enums §15 exactly like auth.*/datasource.* events — before that the
# prefix was invisible to check C and a doc could name an unregistered mcp.*
# event freely. `workspace` joined in 051 (T28) for the same reason: the §13.12
# CRUD codes (workspace.in_use, workspace.creation_forbidden, ...) are a real
# catalog domain, and without the prefix a misspelt workspace.* code in any doc
# passed the mechanical audit — only the drift tests would have caught it.
# `mail` joined the alternation in 137 so the mail.* AUDIT events (enums §15) and the mail.*
# STRUCTURED LOG events (observability §3.4B) are checked like every other namespace — before
# that a doc could cite `mail.sent` freely with nothing defining it.
# `lake` joins for the LAKE instance lifecycle events defined in observability §3.4C.
# `schedule` joins in 253 so the schedule.* error codes (pipeline-contract §13.19) and the
# schedule.* AUDIT events (enums §15, the schedule REST routes' rows) are checked like every
# other namespace — #9 added three namespaces check C could not see; a misspelt schedule.*
# code passed the audit (only the drift tests would have caught it). `scheduler` joins beside
# it for the scheduler.* STRUCTURED LOG events (observability §3.4E); the §3.4 extraction is
# their definition set. `scheduler.md` — a FILENAME the docs cite — is skipped below like a .js.
# `parameter` joins in #284 for the parameter-set codes (pipeline-contract §13.20, the family
# #194 added): until then a misspelt or retired `parameter.*` code in any doc passed. The
# retired `parameter.validation.selector_probe_unavailable` needs no new exemption — every
# mention in the scan set sits in a Change Log row, which body_lines() already skips.
# `visualization|dashboard` join in #10 L1a for the two artifact families' codes (pipeline-contract
# §13.22/§13.23, the implementation spec §15): a misspelt `dashboard.*` code in any doc now fails here.
CODE_RE = (r"(?<![.\w-])(?:pipeline|template|datasource|auth|workspace|result|rate_limit|"
           r"idempotency|type_mapping|mcp|endpoint|mail|lake|schedule|scheduler|parameter|visualization|dashboard)"
           r"\.[a-z0-9_]+(?:\.[a-z0-9_*]+)*(?![\w-])")
catalog = set(re.findall(CODE_RE, texts["docs/pipeline-contract.md"]))
# datasource.validation.* is delegated: pipeline-contract §13.8 names Datasources §9
# as the defining list, so codes defined there join the catalog.
catalog |= {c for c in re.findall(CODE_RE, texts.get("docs/datasources.md", ""))
            if c.startswith("datasource.validation.")}
# `execution` codes join in #1043 (pipeline-contract §13.27, `execution.capture.*`) — but NOT the CODE_RE
# alternation: prose names `execution.*` permissions and log events everywhere, so only a §13 catalog ROW (a
# table line whose first cell is the backticked code) defines one. Every backticked `execution.*` citation is
# still checked: `execution` is a permission family, so the permission scan below demands it be defined.
catalog |= set(re.findall(r"^\| `(execution\.[a-z0-9_]+(?:\.[a-z0-9_]+)*)` \|", texts["docs/pipeline-contract.md"], re.M))
# `configuration` codes join in #1365 (pipeline-contract §13.28, `configuration.*`) — like `execution` above, and for the
# same reason NOT the CODE_RE alternation: `configuration.manage` makes `configuration` a permission family, so the permission
# scan below demands every backticked `configuration.*` citation be defined. One is defined ONLY by a catalog row of §13.28
# itself, never by a look-alike row anywhere else in the contract (an illustrative table in §14, say): the section is found by
# its number and searched alone, and a missing section yields no code, so a renamed heading turns every configuration citation
# red instead of widening the search (the `sec15` fallback below widens; this one must not).
sec1328 = re.search(r"^### 13\.28 .*?(?=^#{2,3} )", texts["docs/pipeline-contract.md"], re.M | re.S)
catalog |= set(re.findall(r"^\| `(configuration\.[a-z0-9_]+(?:\.[a-z0-9_]+)*)` \|", sec1328.group(0) if sec1328 else "", re.M))
# audit events (enums §15) are events, not error codes — extract only from §15.
# `pipeline` and `template` joined the event extraction in 101: the version-lifecycle
# audit events (`pipeline.version.discarded`, `template.purged`, …) live in §15's
# version-lifecycle sub-table exactly like the auth.*/datasource.*/mcp.* events — the
# endpoint/074 and mcp/052 precedent. They remain distinguishable from error codes
# because extraction is §15-only: a `pipeline.version.*` NAME still has to be defined
# in §15 before any doc may cite it, and §13 catalog codes are unaffected.
# `visualization`/`dashboard` join at #10 L1c: the transfer's four audit events
# (`visualization.exported` / `.imported` and the dashboard twins) live in §15's
# lifecycle table the same way.
# `parameter_set` joins at 332 (#332): the family's five human-verb events and its released twin
# live in §15's version-lifecycle table the same way, the template twins' notation.
enums_txt = texts.get("docs/enums.md", "")
sec15 = re.search(r"^## 15\..*?(?=^## 16\.)", enums_txt, re.M | re.S)
# `workspace` joined the audit namespaces in RBAC round 1 (member_added, member_removed,
# member_flags_changed, deactivated, reactivated) — enums.md §15 remains the authority that
# has to DEFINE one before any doc may cite it. `lake` joins with delivery events (#799);
# its definition events previously happened to share names with structured logs.
# `execution` joins in #1043 for the runtime capture audit events (`execution.capture.started` / `.stopped` /
# `.inspected`), defined in §15 like every other family.
events = set(re.findall(r"(?:auth|datasource|mcp|endpoint|pipeline|template|workspace|mail|schedule|visualization|dashboard|parameter_set|lake|execution)\.[a-z_]+(?:\.[a-z_]+)*",
                        sec15.group(0) if sec15 else enums_txt))
# auth.* events are also cited outside §15 (auth.md §10.1 etc.)
events |= set(re.findall(r"auth\.[a-z_]+(?:\.[a-z_]+)*", enums_txt))
# STRUCTURED LOG events (094). enums.md §15 catalogues AUDIT events — rows written to the
# audit log — and a structured log line's `event=` name is a different thing that would be a
# lie in that table. observability.md is their authority, the way it already is for metric
# names in check B, and §3.4A / §3.4B / §3.4C / §3.4D name them (mail, LAKE lifecycle and the
# promoter-lens events extend the original pool events). Extracted from those sections only, so a
# typo elsewhere fails: the name has to be DEFINED before it is cited. A name may carry more than
# one dot (178: `pipeline.promotion.lens_unavailable` sits beside the client's existing
# `pipeline.promotion.pushing` / `.target_refused` family) — the family is the second segment.
# `execution` joined at the 316 merge (§3.4I): the executor's scheduled jobs log
# `execution.events_purged` / `execution.sweep_failed` / `execution.event_retention_failed`, and
# `execution` is ALSO a permission family (§7.6 `execution.read`, …), so the #307 citation scan
# below refused the first doc that cited one of them until a §3.4 table could define it.
# `dashboard` joined at #10 L2 (§3.4J), for the same reason: `dashboard.refresh_finished` and its siblings are
# structured log events, and `dashboard` is a code namespace (L1a) and a permission family (`dashboard.execute`).
# `parameter` joined at #418 (§3.4M), for the same reason: `parameter.evaluation_record_failed` and its siblings are
# structured log events, and `parameter` is ALSO the error-code family of Pipeline Contract §13.20 (`parameter.evaluate.timeout`),
# so a bare citation of an uncatalogued event fails check C. The §3.4 tables' test against the code is
# ObservabilityEventCatalogParityTest (#439), which enforces the complete namespaces name-for-name; this regex only catalogs citations.
# `result` joined at #1289 (§3.4AC), for the same reason: `result.fill_continued` and its siblings are structured log
# events, and `result` is ALSO the error-code family of Pipeline Contract §13.10.
obs_txt = texts.get("docs/observability.md", "")
sec34 = re.search(r"^#### 3\.4A\b.*?(?=^### )", obs_txt, re.M | re.S)
if sec34:
    events |= set(re.findall(r"`((?:auth|datasource|mcp|endpoint|pipeline|mail|lake|scheduler|execution|dashboard|parameter|result)\.[a-z0-9_]+(?:\.[a-z0-9_]+)*)`", sec34.group(0)))
# PERMISSIONS (#215). The auth.md §7.6 catalog's FIRST column defines every
# `<functionality>.<permission>` name (`pipeline.read`, `workspace.members.manage`). They share
# the error codes' domain words but are neither codes nor events, and the catalog is their one
# authority — so, like an event, a permission has to be DEFINED there before any doc may cite it,
# and a misspelt one still fails here. Extracted from that table's first cells only.
permissions = set()
auth_txt = texts.get("docs/auth.md", "")
cat_at = auth_txt.find("**The catalog — permissions and roles:**")
if cat_at >= 0:
    seen_row = False
    for cat_line in auth_txt[cat_at:].splitlines()[1:]:
        cat_s = cat_line.strip()
        if cat_s.startswith("|"):
            seen_row = True
            permissions |= set(re.findall(r"`([a-z_]+(?:\.[a-z_]+)+)`", cat_s.strip("|").split("|")[0]))
        elif seen_row and cat_s:
            break
# Private designs share a prefix with permissions. Only §13 first cells define
# diagnostics. Search all three families even before their permissions ship.
design_name = r"(?:page|shape|content)\.[a-z0-9_]+(?:\.[a-z0-9_]+)*"
section13 = re.search(r"^## 13\..*?(?=^## 14\.)", strip_fences(texts["docs/pipeline-contract.md"]), re.M | re.S)
if section13 is None:
    sys.exit("pipeline-contract.md §13 missing")
catalog.update(re.findall(r"^\| `(" + design_name + r")` \|", section13.group(), re.M))
design_citation = re.compile(r"(?<![.\w-])" + design_name + r"(?![\w-])")
events |= permissions
# PERMISSION CITATIONS (#307). The extraction above DEFINES the names; this makes
# the audit SEE them. Check C's CODE_RE scan matches only its own 16 namespace
# words, and the catalog's families outnumber them: 12 of the 18 (`api_key`,
# `calculator`, `docs`, `execution`, `lake_table`, `mcp_key`, `parameter_set`,
# `profile`, `promotion`, `semantic`, `server_key`, `user`) were invisible — a
# misspelt `parameter_set.raed` or `execution.cancle` in any doc passed. The
# families are DERIVED from the parsed catalog (`{p.split('.')[0]}`), never a hand
# list, so a family §7.6 gains joins this scan without a script edit; the words
# CODE_RE already scans are subtracted, so no name is checked twice. The pattern
# demands BACKTICKS (a prose citation, not prose-with-a-period): JSON paths and
# filenames in code fences body_lines() already skips, and the .md/.js/.css
# filename suffixes skip below. A name is accepted when any catalog defines it —
# permission, code or event (`code_ok`) — and refused when none does.
perm_scan_re = None
if permissions:
    code_words = set(re.search(r"\(\?:([^)]+)\)", CODE_RE).group(1).split("|"))
    code_words.update(("page", "shape", "content"))
    perm_families = sorted({p.split(".")[0] for p in permissions} - code_words)
    if perm_families:
        perm_scan_re = re.compile(
            r"`((?:" + "|".join(perm_families) + r")\.[a-z0-9_]+(?:\.[a-z0-9_]+)*)`"
        )
# lines stating a removal/rename may cite old spellings
NEGATION = re.compile(r"removed|renamed|deleted|replaced|superseded|folded|"
                      r"does not exist|no longer|instead of|there is no|no `|"
                      r"the old|used to|before 0\d\d|pre-0\d\d", re.I)

def code_ok(c):
    c = c.rstrip("*").rstrip(".")
    if c in catalog or c in events:
        return True
    return any(k.startswith(c + ".") for k in catalog | events)

# Non-error-code dotted names sharing a domain word: config namespaces,
# JSON field paths, and filenames.
CONFIG_PREFIXES = ("auth.oidc", "auth.jwt", "auth.allowlist", "auth.api-keys",
                   "auth.rate-limit", "result.ttl", "result.max", "result.page",
                   "idempotency.ttl", "template.cache", "pipeline.settings")
for p, t in texts.items():
    if p in EXEMPT_HISTORY or p in EXEMPT_PROPOSED:
        continue
    for i, line in body_lines(t):
        if NEGATION.search(line):
            continue
        for c in set(design_citation.findall(line)):
            if c not in catalog and c not in permissions and not c.endswith((".js", ".md", ".html", ".css")):
                failures.append(f"C {p}:{i}: error code not in pipeline-contract catalog: {c}")
        for c in set(re.findall(CODE_RE, line)):
            # A FILENAME is not a code: `dashboard.html` (a Thymeleaf template ui-screens cites) joined the
            # .js/.md skip when #10 L1a added `dashboard` to CODE_RE.
            # #624: auth.css is a filename too, even under an error-code namespace.
            if c.startswith(CONFIG_PREFIXES) or c.endswith((".js", ".md", ".html", ".css")):
                continue
            if (c + "(") in line:   # Kotlin method call, e.g. pipeline.copy(...)
                continue
            if not code_ok(c):
                failures.append(f"C {p}:{i}: error code not in pipeline-contract catalog: {c}")
        if perm_scan_re is not None:
            for c in set(perm_scan_re.findall(line)):
                if c.endswith(".js") or c.endswith(".md") or c.endswith(".css"):
                    continue
                if (c + "(") in line:
                    continue
                if not code_ok(c):
                    failures.append(
                        f"C {p}:{i}: permission not in auth.md \u00a77.6 catalog "
                        f"(nor any code/event catalog): {c}"
                    )

# ---- D. forbidden legacy spellings -----------------------------------------
FORBIDDEN = [
    (r"DATAPIPLEINES", "typo'd env prefix"),
    (r"X-API-Key", "renamed to DP-API-Key (D10)"),
    (r"X-Correlation-Id", "renamed to DP-Correlation-Id (D10)"),
    (r"X-CSRF-Token", "renamed to DP-CSRF-Token (D10)"),
    (r"terminal_node_id", "field removed (D1)"),
    (r"dql_sink_missing_caller_target", "rule deleted (D1)"),
    (r"multiple_caller_targets", "renamed multiple_caller_nodes (D1)"),
    (r"h2_creation_failed", "renamed creation_failed (D5)"),
    (r"template\.import\.cycle_detected", "renamed template.validation.import_cycle (D5)"),
    (r"auth\.rate_limit\.exceeded", "removed in favor of rate_limit.exceeded (D5)"),
    (r"auth\.api_key_(missing|invalid|expired)", "renamed to auth.api_key.* (D5)"),
    (r"auth\.scope_insufficient", "renamed auth.scope.insufficient (D5)"),
    (r"idempotency_key\.", "renamed idempotency.* (D5)"),
    (r"result\.claim_check_expired", "renamed result.expired (D9)"),
    (r"delivery_mode", "field removed (D9)"),
    (r"LARGE_RESULT_THRESHOLD", "key removed (D9)"),
    (r"\"params_schema\"|params_schema\s+(JSONB|TEXT)", "removed (D3)"),
    (r"jdbc:h2:mem[^\s`\"']*DB_CLOSE_DELAY", "flag removed from staging URL (D6)"),
    # --- the deployment layout, 075 then 081 -------------------------------------
    # 075 renamed the compose files and replaced the dotenv scaffolds; 081 collapsed
    # the five tracked env files into deploy/env/defaults.env. Every one of these is
    # a path someone types from memory, and a doc that names one sends a deployer to
    # a file that is not there. `deploy/env/defaults.env` and
    # `deploy/secrets.env.example` are the only two spellings that exist.
    (r"docker-compose[.-]", "renamed compose.yml / compose.local-build.yml / compose.laptop-infra.yml (075)"),
    (r"deploy/\.env", "replaced by deploy/env/defaults.env + deploy/secrets.env (075/081)"),
    (r"\.env\.demo", "demo is a flag; the pins are in deploy/env/defaults.env (075/081)"),
    (r"\.env\.local", "replaced by deploy/env/defaults.env (075)"),
    (r"(?<!secrets)\.env\.example", "the template is deploy/secrets.env.example (081)"),
    (r"deploy/env/(laptop|demo|example)\.env", "collapsed into deploy/env/defaults.env (081)"),
    (r"deploy/env/posture/", "the posture's defaults live only in the profile ymls (081)"),
    (r"deploy/env/secrets\.env\.example", "moved to deploy/secrets.env.example (081)"),
    # --- secrets under compose-only names, 075 ------------------------------------
    # deploy/secrets.env carries the app's OWN variable names so one file feeds every
    # loader; a compose-only rename is what made it un-sourceable by a bare jar.
    (r"METADATA_DB_PASSWORD", "renamed SPRING_DATASOURCE_PASSWORD (075)"),
    (r"(?<![A-Z_])REDIS_PASSWORD=", "renamed DATAPIPELINES_REDIS_PASSWORD (075)"),
    (r"(?<![A-Z_])JWT_SECRET=", "renamed DATAPIPELINES_JWT_SECRET (075)"),
    (r"(?<![A-Z_])ENCRYPTION_KEY=", "renamed DATAPIPELINES_DB_ENCRYPTION_KEY (075)"),
    # --- retired build tasks, 780 --------------------------------------------------
    # 242a retired the mirror directory and its tasks on 2026-09-25; a doc that names
    # the task sends a reader to a build step that is not there. The current checks are
    # the regenerated golden + docsExport + this audit (permissions record, slice (b)).
    (r"skillArtifacts", "gradle task retired by 242a (2026-09-25): golden regenerate + docsExport + docs-audit.sh"),
]

# Check D alone also covers the files a deployer copies from. They are not docs, so
# checks A-C (anchors, config keys, error codes) do not apply to them.
LEGACY_SCAN_EXTRA = sorted(
    set(glob.glob("deploy/*.yml")) | set(glob.glob("deploy/*.example"))
    | set(glob.glob("deploy/env/*.env")) | set(glob.glob("deploy/sample-data/*.sh"))
    | set(glob.glob("scripts/*.sh")) | set(glob.glob("scripts/*/*.sh"))
    | set(glob.glob("scripts/*/README.md"))
    | {"README.md", "app.sh"}
)
for extra in LEGACY_SCAN_EXTRA:
    if os.path.isfile(extra) and extra not in texts:
        texts[extra] = read(extra)
for p, t in texts.items():
    if p in EXEMPT_HISTORY:
        continue
    in_changelog = False
    for i, line in enumerate(t.splitlines(), 1):
        if re.match(r"^#{1,6}\s", line):
            in_changelog = bool(re.search(r"change\s*log", line, re.I))
        if in_changelog or NEGATION.search(line):
            continue
        for pat, why in FORBIDDEN:
            if re.search(pat, line):
                failures.append(f"D {p}:{i}: forbidden '{pat}' — {why}")

# ---- E. cited test files (#527) ---------------------------------------------
# Every `<Name>Test.kt` a document cites must resolve to a tracked Kotlin file's
# basename — the failure mode check D polices for deploy files, with test names
# typed from memory (the dashboard-proxy README sent hosts to a proxy E2E class
# nobody ever wrote; the real test is the one docs/dashboards.md §6.5 names).
# Scanned IN PLACE, not through the self-test copy set: the copy feeds checks
# A-D's shared `texts`, and adding examples/ to it would widen A-D's universe
# beyond this change's fence — E's file set is its own. `docs/*.md` is
# deliberately the same NON-RECURSIVE glob checks A-C scan (docs/research/ and
# docs/superpowers/ are outside every check's universe today). A token preceded
# by `*` is a naming pattern (`*IntegrationTest.kt` in module-structure.md), not
# a citation; the lookbehind implements the skip. Change Log sections and
# removed/renamed lines are exempt with check D's line-loop mechanism, fences
# included the way D includes them (no fence skip). Resolution source:
# `git ls-files` when the tree is a repo — always authoritative in a real run;
# the --self-test copy is not a repo, so the seeded build/known-tests.txt
# manifest stands in for it. Neither present is a FAILURE, never a silent skip.
TEST_FILE_RE = re.compile(r"(?<!\*)\b[A-Z][A-Za-z0-9]+Test\.kt\b")
tracked_kt = set()
git_res = subprocess.run(["git", "ls-files", "*.kt"], capture_output=True, text=True)
if git_res.returncode == 0 and git_res.stdout.strip():
    tracked_kt = {os.path.basename(l) for l in git_res.stdout.splitlines() if l.strip()}
else:
    manifest = "build/known-tests.txt"
    if os.path.isfile(manifest):
        with open(manifest, encoding="utf-8") as f:
            tracked_kt = {l.strip() for l in f if l.strip()}
if not tracked_kt:
    failures.append("E could not enumerate the tree's Kotlin sources "
                    "(git ls-files unavailable and build/known-tests.txt absent)")
e_files = sorted(set(glob.glob("docs/*.md")) | {"README.md", "DEVELOPMENT.md"}
                 | set(glob.glob("examples/**/README.md", recursive=True)))
e_tokens = e_unresolved = 0
for p in e_files:
    if not os.path.isfile(p) or p in EXEMPT_HISTORY:
        continue
    in_changelog = False
    for i, line in enumerate(read(p).splitlines(), 1):
        if re.match(r"^#{1,6}\s", line):
            in_changelog = bool(re.search(r"change\s*log", line, re.I))
        if in_changelog or NEGATION.search(line):
            continue
        for tok in sorted(set(re.findall(TEST_FILE_RE, line))):
            e_tokens += 1
            if tok not in tracked_kt:
                e_unresolved += 1
                failures.append(f"E {p}:{i}: cited test file not in tree: {tok}")
E_REPORT = f"E. cited test files: {e_tokens} tokens, {e_unresolved} unresolved"

# ---- report -----------------------------------------------------------------
for d in sorted(EXEMPT_PROPOSED):
    print(f"docs-audit: NOTICE {d} is not-yet-normative — exempt from check C "
          f"(proposed error codes must join docs/pipeline-contract.md \u00a713 when it lands)")
print(E_REPORT)
if failures:
    print(f"docs-audit: {len(failures)} failure(s)")
    for f in failures:
        print("  " + f)
    sys.exit(1)
print(f"docs-audit: OK ({len(DOCS)} files, {sum(len(s) for s in slugs.values())} headings indexed)")
PY
