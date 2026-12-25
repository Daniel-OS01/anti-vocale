#!/usr/bin/env bash
# Check that the sherpa version sync points are consistent (issue #38).
# Run from anywhere; exits 1 with a message if out of sync.
#
# The sync points that MUST carry the same sherpa-onnx version:
#   1. .sherpa-version (repo root marker file: tag + srclib commit)
#   2. scripts/fetch-sherpa-aar.sh (SHERPA_ONNX_VERSION variable)
#   3. app/build.gradle.kts (SRCLIB PIN comment)
#   4. .github/workflows/*.yml: any inline sherpa release URL (one drifted
#      to a stale pin once because nothing checked it), and at least one
#      workflow must take the AAR from sync point 2 or from such a URL. All
#      files are scanned, not one by name: this fork replaced
#      android-release.yml with ci.yml and publish-apk.yml, which carry no
#      inline URL and run fetch-sherpa-aar.sh.
#   5. eval/requirements.txt (the eval venv must match the shipped AAR)
set -euo pipefail

REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
failures=0

# Extract version from each sync point
marker_ver=$(grep -oE 'v[0-9.]+' "$REPO_DIR/.sherpa-version" 2>/dev/null | head -1 || echo "")
script_ver="v$(grep -oE 'SHERPA_ONNX_VERSION="[0-9.]+"' "$REPO_DIR/scripts/fetch-sherpa-aar.sh" 2>/dev/null | grep -oE '[0-9.]+' || echo "")"
gradle_ver=$(grep -oE 'sherpa-onnx v[0-9.]+' "$REPO_DIR/app/build.gradle.kts" 2>/dev/null | grep -oE 'v[0-9.]+' | head -1 || echo "")
eval_ver="v$(grep -oE 'sherpa-onnx==[0-9.]+' "$REPO_DIR/eval/requirements.txt" 2>/dev/null | grep -oE '[0-9.]+' || echo "")"

if [ -z "$marker_ver" ]; then
    echo "FAIL: .sherpa-version not found or has no version tag"
    failures=$((failures+1))
fi
if [ -z "$script_ver" ] || [ "$script_ver" = "v" ]; then
    echo "FAIL: scripts/fetch-sherpa-aar.sh has no SHERPA_ONNX_VERSION"
    failures=$((failures+1))
fi
if [ -z "$gradle_ver" ]; then
    echo "FAIL: app/build.gradle.kts has no SRCLIB PIN comment with version"
    failures=$((failures+1))
fi
# EVERY inline sherpa URL in EVERY workflow must carry the pin; a second URL
# drifting silently past a head -1 is the failure this loop exists to catch.
workflow_sources=0
for workflow in "$REPO_DIR"/.github/workflows/*.yml "$REPO_DIR"/.github/workflows/*.yaml; do
    [ -f "$workflow" ] || continue
    # Comments neither fetch nor drift. The script counts only where a command
    # starts (after run:, a new line, or a separator), so echoing its name does not.
    active=$(sed -E 's/(^|[[:space:]])#.*$//' "$workflow")
    if grep -qE "(^[[:space:]]*(-[[:space:]]+)?(run:[[:space:]]*)?|(&&|\|\||;)[[:space:]]*)[\"']?(bash[[:space:]]+)?\./scripts/fetch-sherpa-aar\.sh" <<<"$active"; then
        workflow_sources=$((workflow_sources+1))
    fi
    workflow_urls=$(grep -oE 'sherpa-onnx/releases/download/v[0-9.]+' <<<"$active" | grep -oE 'v[0-9.]+' || true)
    for v in $workflow_urls; do
        workflow_sources=$((workflow_sources+1))
        if [ "$v" != "$marker_ver" ]; then
            echo "FAIL: $(basename "$workflow") carries a stale sherpa URL: $v (want $marker_ver)"
            failures=$((failures+1))
        fi
    done
done
# No source at all means this leg checks nothing: fail, do not pass silently.
if [ "$workflow_sources" -eq 0 ]; then
    echo "FAIL: no workflow runs ./scripts/fetch-sherpa-aar.sh or carries a sherpa release URL"
    failures=$((failures+1))
fi
if [ -z "$eval_ver" ] || [ "$eval_ver" = "v" ]; then
    echo "FAIL: eval/requirements.txt has no sherpa-onnx pin"
    failures=$((failures+1))
fi

if [ "$failures" -gt 0 ]; then
    echo "SHERPA SYNC CHECK: $failures problem(s) with version info"
    exit 1
fi

if [ "$marker_ver" != "$script_ver" ] || [ "$marker_ver" != "$gradle_ver" ] \
   || [ "$marker_ver" != "$eval_ver" ]; then
    echo "FAIL: sherpa version out of sync:"
    echo "  .sherpa-version:            $marker_ver"
    echo "  fetch-sherpa-aar.sh:        $script_ver"
    echo "  build.gradle.kts (PIN):     $gradle_ver"
    echo "  eval/requirements.txt:      $eval_ver"
    echo "  (the per-URL loop above reports any stale workflow URL)"
    echo "Update ALL FIVE when bumping sherpa (see CLAUDE.md and docs/BUILD.md)."
    exit 1
fi

# 6th sync point (GH #175, #38): the F-Droid recipe's LATEST srclib pin
# must match the srclib-commit in .sherpa-version. The recipe has one
# srclibs line per historical version; only the FIRST (newest) is checked.
marker_srclib=$(grep '^srclib-commit ' .sherpa-version | awk '{print $2}')
# The recent-era recipe blocks (the newest 9 versionCodes) all track the
# CURRENT marker; older blocks are frozen at their ANCIENT pins. A bump
# that repoints only the first entry leaves the previous era's commit in
# the recent run and fails here (the GH#175 drift class at smaller scale).
# Update ANCIENT_SRCLIBS only when an era rolls off (the previous marker
# joins nothing: recent blocks MOVE, they do not freeze - f6e08261).
ANCIENT_SRCLIBS="3dc7c569f31ca2cd4a20ed6f7db780327e6714c5 11afbd009a7f8c08f4bcf2fc1b265d0df4670fbf"
stale=$(grep -o 'sherpa_onnx@[0-9a-f]*' metadata/com.antivocale.app.yml \
    | sed 's/sherpa_onnx@//' | sort -u | grep -v -F "$marker_srclib" \
    | grep -v -f <(printf '%s\n' $ANCIENT_SRCLIBS) || true)
if [ -n "$stale" ] || ! grep -q "sherpa_onnx@$marker_srclib" metadata/com.antivocale.app.yml; then
    echo "FAIL: F-Droid recipe srclib pins out of sync:"
    echo "  .sherpa-version:            $marker_srclib"
    echo "  recipe pins not marker/ancient:"
    echo "$stale"
    echo "Repoint every recent-era block to sherpa_onnx@$marker_srclib"
    exit 1
fi

# 7th and 8th legs (LIVE STATE, dev host only; the 2026-11-20 venv lesson:
# a check that verifies FILES cannot see an environment that drifted past
# its pin). Both SKIP cleanly where the artifact does not exist (CI: no
# venv, no fetched AAR - CI refetches from the URL pin, which leg 4/5
# already verify) and FAIL where it exists but disagrees with the marker.
marker_ver_num="${marker_ver#v}"
VENV_PY="$REPO_DIR/eval/.venv/bin/python"
if [ -x "$VENV_PY" ]; then
    venv_ver=$("$VENV_PY" -c "import sherpa_onnx; print(sherpa_onnx.__version__)" 2>/dev/null || echo "")
    if [ -z "$venv_ver" ]; then
        echo "FAIL: eval/.venv exists but sherpa_onnx does not import (recreate: pip install -r eval/requirements.txt)"
        exit 1
    fi
    if [ "$venv_ver" != "$marker_ver_num" ]; then
        echo "FAIL: eval/.venv sherpa-onnx $venv_ver != marker $marker_ver_num"
        echo "  pip install -U sherpa-onnx==$marker_ver_num in eval/.venv"
        exit 1
    fi
else
    echo "skip: eval/.venv absent (not a dev host)"
fi

AAR_STAMP="$REPO_DIR/app/libs/sherpa-onnx.aar.version"
if [ -f "$AAR_STAMP" ]; then
    stamp_ver=$(tr -d '[:space:]' < "$AAR_STAMP")
    if [ "$stamp_ver" != "$marker_ver_num" ]; then
        echo "FAIL: fetched AAR stamp $stamp_ver != marker $marker_ver_num"
        echo "  the marker moved without a re-fetch: run ./scripts/fetch-sherpa-aar.sh"
        exit 1
    fi
else
    echo "skip: no AAR fetch stamp (fresh clone pre-fetch, or CI)"
fi

echo "OK: sherpa $marker_ver in sync across marker, script, build file, workflows, eval pin, and F-Droid recipe"
