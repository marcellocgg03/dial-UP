#!/usr/bin/env bash
# Runs the lint CI runs (detekt and ktlint) when the commits being pushed touch Kotlin or Gradle files.
# Called by the pre-push hook: tools/lint-before-push.sh <local-sha> <remote-sha>. Install with tools/install-hooks.sh.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
zero=0000000000000000000000000000000000000000
lsha="${1:-HEAD}"; rsha="${2:-$zero}"
[ "$lsha" = "$zero" ] && exit 0
if [ "$rsha" = "$zero" ]; then range="$lsha --not --remotes"; else range="$rsha..$lsha"; fi
if ! git log --name-only --format= $range | grep -qE '\.(kt|kts)$'; then exit 0; fi
. tools/env.sh
echo "pre-push: detekt and ktlint (what CI lint runs)" >&2
./gradlew detekt ktlintCheck --offline -q >/tmp/lint-before-push.log 2>&1 || {
  sed 's/\x1b\[[0-9;]*m//g' /tmp/lint-before-push.log | grep -E "^e: |ktlint|Execution failed" | head -20 >&2
  echo "pre-push: lint failed, push refused (full output: /tmp/lint-before-push.log; skip once with SKIP_LINT=1)" >&2
  exit 1
}
