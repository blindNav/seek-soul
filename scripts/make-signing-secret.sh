#!/usr/bin/env bash
# Packs keystore.properties + keystore/ into one base64 string for the SIGNING_BUNDLE
# GitHub Actions secret used by .github/workflows/release.yml.
#
#   scripts/make-signing-secret.sh --file   # writes keystore/signing-bundle.txt (git-ignored) to copy into GitHub
#   scripts/make-signing-secret.sh --gh     # stores it directly with the GitHub CLI (gh secret set)
#   scripts/make-signing-secret.sh          # prints it
#
# Anyone with this value can sign APKs as SeekSoul. Keep it only in the repository secret,
# and delete keystore/signing-bundle.txt once it is saved.
set -euo pipefail
cd "$(dirname "$0")/.."

for f in keystore.properties keystore/lineage.bin; do
  [ -f "$f" ] || { echo "Missing $f" >&2; exit 1; }
done

out=keystore/signing-bundle.txt
bundle=$(tar cz --exclude="$out" keystore.properties keystore | base64 -w0)

case "${1:-}" in
  --gh)
    printf '%s' "$bundle" | gh secret set SIGNING_BUNDLE
    echo "Stored secret SIGNING_BUNDLE."
    ;;
  --file)
    (umask 077; printf '%s' "$bundle" > "$out")
    echo "Wrote $out (${#bundle} characters)."
    echo "Paste its whole content as a new repository secret named SIGNING_BUNDLE:"
    echo "  https://github.com/blindNav/seek-soul/settings/secrets/actions/new"
    echo "Then delete the file: rm $out"
    ;;
  *)
    printf '%s\n' "$bundle"
    ;;
esac
