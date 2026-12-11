#!/usr/bin/env bash
# Adds the lint step to this clone's pre-push hook and keeps what the hook already does. Run once per clone.
set -euo pipefail
hook="$(git rev-parse --git-path hooks/pre-push)"
if [ -f "$hook" ] && grep -q "lint-before-push" "$hook"; then echo "already installed"; exit 0; fi
[ -f "$hook" ] || printf '#!/usr/bin/env bash\n' > "$hook"
tmp="$(mktemp)"
{
  head -n 1 "$hook"
  # keep the pushed refs: the lines below read them, and so does the lint step at the end
  printf '%s\n' '# lint-before-push' 'pushed="$(cat)"' 'exec < <(printf "%s\n" "$pushed")'
  tail -n +2 "$hook"
  cat <<'H'

# lint-before-push: SKIP_LINT=1 git push skips it once
if [ -z "${SKIP_LINT:-}" ]; then
  while read -r _ lsha _ rsha; do
    lint="$(git rev-parse --show-toplevel)/tools/lint-before-push.sh"
    [ -x "$lint" ] || continue # a branch cut before the script existed
    "$lint" "$lsha" "$rsha" || exit 1
  done < <(printf "%s\n" "$pushed")
fi
H
} > "$tmp"
cat "$tmp" > "$hook"; rm "$tmp"; chmod +x "$hook"
echo "installed in $hook"
