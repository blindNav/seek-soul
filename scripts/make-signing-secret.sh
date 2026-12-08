#!/usr/bin/env bash
# Packs keystore.properties + keystore/ into one base64 string for the SIGNING_BUNDLE
# GitHub Actions secret used by .github/workflows/release.yml.
#
#   scripts/make-signing-secret.sh            # prints the value to paste into GitHub
#   scripts/make-signing-secret.sh --gh       # stores it with the GitHub CLI (gh secret set)
#
# Anyone with this value can sign APKs as SeekSoul. Keep it only in the repository secret.
set -euo pipefail
cd "$(dirname "$0")/.."

for f in keystore.properties keystore/lineage.bin; do
  [ -f "$f" ] || { echo "Missing $f" >&2; exit 1; }
done

bundle=$(tar cz keystore.properties keystore | base64 -w0)

if [ "${1:-}" = "--gh" ]; then
  printf '%s' "$bundle" | gh secret set SIGNING_BUNDLE
  echo "Stored secret SIGNING_BUNDLE."
else
  printf '%s\n' "$bundle"
fi
