#!/usr/bin/env bash
# Builds the Go half of the torrent-engine module: build/torrentengine.aar
# (gomobile bind, four ABIs). The Gradle module unpacks it (classes.jar and the
# libgojni.so files) and ships them inside its own .aar.
#
#   bash torrent-engine/go/build.sh [output.aar]
#
# Called by Gradle (:torrent-engine:buildGoAar) and by the publish workflow.
# Needs Go, gomobile + gobind (same golang.org/x/mobile version as go.mod) and
# the Android NDK (ANDROID_NDK_HOME, or ANDROID_HOME with an ndk/ folder).
# On the Windows dev machine env.sh points at the user-local toolchain.
#
# Environment:
#   SKIP_GO_TESTS=1   skip go vet / go test (Gradle builds do; the workflow doesn't)
#
# Build tags (keep both, see README.md "Licences"):
#   nowebtorrent  no WebRTC/WebTorrent code at all (safety: no ICE; no pion, no anet linkname hack)
#   nosqlite      no SQLite piece-completion backend (drops C code and an unlicensed adapter module)
set -euo pipefail
cd "$(dirname "$0")"
OUT="${1:-build/torrentengine.aar}"
. ./env.sh
TAGS="nowebtorrent nosqlite"
if [ "${SKIP_GO_TESTS:-0}" != "1" ]; then
  go vet -tags "$TAGS" ./...
  go test -tags "$TAGS" ./...
fi
mkdir -p "$(dirname "$OUT")"
gomobile bind -tags "$TAGS" \
  -target=android/arm64,android/arm,android/amd64,android/386 -androidapi 26 \
  -javapkg io.github.shikaban33.torrentengine.gobind -ldflags "-s -w" -trimpath \
  -o "$OUT" ./torrentengine
unzip -lv "$OUT" | grep libgojni
