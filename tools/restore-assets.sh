#!/usr/bin/env bash
# Restore build inputs omitted from the small handoff archive. Never fetch translation packs here.
set -euo pipefail
cd "$(dirname "$0")/.."
temp=$(mktemp -d)
trap 'rm -rf -- "$temp"' EXIT
get() {
    local dest="$1" digest="$2" url="$3"
    if [ -f "$dest" ] && echo "$digest  $dest" | sha256sum -c --status; then return; fi
    mkdir -p "$(dirname "$dest")"
    echo "Restoring $dest"
    local -a fetch=(curl --proto '=https' --proto-redir '=https' --fail --location --silent --show-error
        --retry 3 --retry-all-errors --retry-delay 3 --connect-timeout 25 --max-time 240 -o "$temp/payload")
    if ! "${fetch[@]}" "$url"; then
        [[ "$url" == https://repo.maven.apache.org/maven2/* ]] || return 1
        echo "Retrying $dest via Google's Maven Central mirror"
        "${fetch[@]}" "https://maven-central.storage-download.googleapis.com/maven2/${url#https://repo.maven.apache.org/maven2/}"
    fi
    if [[ "$dest" == *.wasm ]]; then
        echo "9011be93222d839d7448ffdf00549d53ce8f541fd782ffc79779d1756397c41f  $temp/payload" | sha256sum -c --status
        tar xzOf "$temp/payload" package/worker/bergamot-translator-worker.wasm > "$temp/wasm"
        mv "$temp/wasm" "$temp/payload"
    fi
    echo "$digest  $temp/payload" | sha256sum -c --status || { echo "Checksum failed for $dest" >&2; exit 1; }
    mv "$temp/payload" "$dest"
}
while read -r dest digest url; do
    get "$dest" "$digest" "$url"
done < tools/assets.lock
echo 'All build assets verified.'
