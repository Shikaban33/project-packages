#!/usr/bin/env bash
# Builds the desktop sidecar torrentengine-server (cmd/torrentengine-server,
# protocol in cmd/torrentengine-server/PROTOCOL.md): one pure-Go binary, no C
# compiler needed.
#
#   bash torrent-engine/go/build-desktop.sh [target ...]
#
# Targets are GOOS/GOARCH pairs; the default is windows/amd64. Output:
#   windows/amd64 → build/desktop/torrentengine.exe
#   other         → build/desktop/torrentengine-<goos>-<goarch>[.exe]
#
# Environment:
#   SKIP_GO_TESTS=1   skip go vet / go test
#   ENGINE_VERSION    version reported in the handshake (default: git describe of
#                     the last torrent-engine-v* tag, else "dev")
#
# Build tags (keep both, see README.md "Licences"): nowebtorrent nosqlite.
set -euo pipefail
cd "$(dirname "$0")"
. ./env.sh
TAGS="nowebtorrent nosqlite"
export CGO_ENABLED=0

if [ -z "${ENGINE_VERSION:-}" ]; then
  ENGINE_VERSION="$(git describe --tags --match 'torrent-engine-v*' 2>/dev/null || true)"
  ENGINE_VERSION="${ENGINE_VERSION#torrent-engine-v}"
  ENGINE_VERSION="${ENGINE_VERSION:-dev}"
fi

if [ "${SKIP_GO_TESTS:-0}" != "1" ]; then
  go vet -tags "$TAGS" ./...
  go test -tags "$TAGS" ./...
fi

TARGETS=("$@")
[ ${#TARGETS[@]} -eq 0 ] && TARGETS=(windows/amd64)
mkdir -p build/desktop
for target in "${TARGETS[@]}"; do
  goos="${target%/*}"
  goarch="${target#*/}"
  if [ "$target" = "windows/amd64" ]; then
    out=build/desktop/torrentengine.exe
  else
    out="build/desktop/torrentengine-$goos-$goarch"
    [ "$goos" = windows ] && out="$out.exe"
  fi
  GOOS="$goos" GOARCH="$goarch" go build -tags "$TAGS" -trimpath \
    -ldflags "-s -w -X main.version=$ENGINE_VERSION" -o "$out" ./cmd/torrentengine-server
  ls -l "$out"
done
