#!/usr/bin/env bash
# Privacy scan: fail if the tree or commit messages contain secrets,
# private-network addresses, credential-shaped strings, or any extra
# patterns supplied locally.
#
# Extra patterns (one extended-regex per line, '#' comments allowed) are
# read from .privacy-patterns in the repo root if present. That file is
# gitignored on purpose: the list of things that must never be published
# is itself not publishable. Additional patterns may also be passed as
# arguments, or in $PRIVACY_PATTERNS (newline-separated).
#
# Usage: scripts/privacy-scan.sh [extra-regex ...]
# Exit:  0 clean, 1 findings, 2 usage/environment error.
set -u

cd "$(git rev-parse --show-toplevel)" || exit 2

fail=0
note() { printf '%s\n' "$*"; }
hit()  { fail=1; printf 'FINDING: %s\n' "$*"; }

# --- Built-in pattern classes (name<TAB>regex) -------------------------------
# Documentation ranges (192.0.2.0/24, 198.51.100.0/24, 203.0.113.0/24),
# loopback and link-local names are fine and intentionally not matched.
patterns=(
  "private-ip-10	(^|[^0-9.])10\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}([^0-9]|$)"
  "private-ip-172	(^|[^0-9.])172\.(1[6-9]|2[0-9]|3[01])\.[0-9]{1,3}\.[0-9]{1,3}([^0-9]|$)"
  "private-ip-192168	(^|[^0-9.])192\.168\.[0-9]{1,3}\.[0-9]{1,3}([^0-9]|$)"
  "cgnat-ip	(^|[^0-9.])100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.[0-9]{1,3}\.[0-9]{1,3}([^0-9]|$)"
  "private-key	-----BEGIN [A-Z ]*PRIVATE KEY-----"
  "aws-key	AKIA[0-9A-Z]{16}"
  "github-token	(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}"
  "bearer-token	[Bb]earer [A-Za-z0-9._~+/=-]{20,}"
  "auth-token-value	X-Auth-Token:[[:space:]]*[A-Za-z0-9._~+/=-]{12,}"
  "password-assignment	(password|passwd|secret|api[_-]?key|access[_-]?token)[[:space:]]*[:=][[:space:]]*[^[:space:]\"']{6,}"
  "todo-credential	TODO[^[:alnum:]]{0,3}(password|credential|secret|token)"
  "url-with-password	[a-z][a-z0-9+.-]*://[^/[:space:]@:]+:[^/[:space:]@]+@"
  "keystore-file	\.(p12|pfx|jks|keystore|pem|key)([[:space:]\"']|$)"
)

extra=()
if [ -f .privacy-patterns ]; then
  while IFS= read -r line; do
    case "$line" in ''|'#'*) continue ;; esac
    extra+=("$line")
  done < .privacy-patterns
fi
if [ -n "${PRIVACY_PATTERNS:-}" ]; then
  while IFS= read -r line; do [ -n "$line" ] && extra+=("$line"); done <<EOF
$PRIVACY_PATTERNS
EOF
fi
for arg in "$@"; do extra+=("$arg"); done
i=0
for p in "${extra[@]:-}"; do
  [ -n "$p" ] || continue
  i=$((i + 1)); patterns+=("local-pattern-$i	$p")
done

# This script necessarily contains the shapes it searches for.
self="scripts/privacy-scan.sh"
files=$(git ls-files --cached --others --exclude-standard | grep -vx "$self" || true)

scan_text() { # label, text
  local label="$1" text="$2" entry name regex
  for entry in "${patterns[@]}"; do
    name=${entry%%	*}; regex=${entry#*	}
    if printf '%s\n' "$text" | grep -Eq -- "$regex"; then
      hit "$label matches $name"
      printf '%s\n' "$text" | grep -En -- "$regex" | head -5 | sed 's/^/    /'
    fi
  done
}

# --- Working tree -------------------------------------------------------------
if [ -n "$files" ]; then
  while IFS= read -r f; do
    [ -f "$f" ] || continue
    grep -Iq . "$f" 2>/dev/null || continue   # skip binary/empty
    scan_text "$f" "$(cat "$f")"
  done <<EOF
$files
EOF
fi

# Tracked files that should never exist, whatever they contain.
bad_files=$(git ls-files | grep -E '(^|/)(\.env[^/]*|credentials[^/]*|.*\.(p12|pfx|jks|keystore|pem|key))$' || true)
[ -n "$bad_files" ] && hit "forbidden tracked files: $bad_files"

# --- Commit messages and identities (all refs) --------------------------------
if git rev-parse --verify -q HEAD >/dev/null; then
  scan_text "commit-messages" "$(git log --all --format='%H %an <%ae> %cn <%ce>%n%B%n---')"
fi

if [ "$fail" -eq 0 ]; then
  note "privacy-scan: clean ($(printf '%s\n' "$files" | grep -c . || true) files, ${#patterns[@]} pattern classes)"
else
  note "privacy-scan: FINDINGS above — do not publish until resolved"
fi
exit "$fail"
