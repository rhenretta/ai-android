#!/bin/bash
# Restore only the wake models packaged with Joan Android, never a speaker profile.
set -euo pipefail
cd "$(dirname "$0")/.."
manifest="$PWD/scripts/wake_models.sha256"
assets="$PWD/app/src/main/assets/wake"

if [[ -d "$assets" ]] && (cd "$assets" && shasum -a 256 -c "$manifest") >/dev/null 2>&1; then
    echo "Joan wake models already match the manifest."
    exit 0
fi

work=$(mktemp -d "${TMPDIR:-/tmp}/joan-wake.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
awk '{print $2}' "$manifest" > "$work/files"
mkdir "$work/models"
rsync --files-from="$work/files" -r joan-jetson:joan.jetson/models/ "$work/models/"
(cd "$work/models" && shasum -a 256 -c "$manifest")

# Keep the current installation intact if downloading or verification failed.
mkdir -p "$assets"
rsync -rc --files-from="$work/files" "$work/models/" "$assets/"
(cd "$assets" && shasum -a 256 -c "$manifest") >/dev/null
echo "Joan wake models verified."
