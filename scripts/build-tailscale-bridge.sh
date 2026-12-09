#!/usr/bin/env bash
set -euo pipefail

# Reproducible build script for NovaDialer's embedded userspace Tailscale (tsnet) bridge.
# Telemetry (logtail) and unused Tailscale services are stripped at compile time.
#
# Required environment variables:
#   ANDROID_HOME / ANDROID_SDK_ROOT
#   ANDROID_NDK_HOME (e.g. NDK 26.3.11579264)
#   JAVA_HOME (JDK 17)
#   go + gomobile/gobind on PATH

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_AAR="${ROOT_DIR}/app/libs/tailscale-bridge.aar"

mkdir -p "${ROOT_DIR}/app/libs"
cd "${ROOT_DIR}/tailscale-bridge"

go test -v ./...

gomobile bind \
  -target="android/arm64,android/arm" \
  -androidapi 26 \
  -javapkg="org.novadialer" \
  -trimpath \
  -tags="ts_omit_logtail,ts_omit_ssh,ts_omit_taildrop,ts_omit_webclient,ts_omit_serve,ts_omit_drive,ts_omit_capture,ts_omit_bird,ts_omit_kube,ts_omit_aws,ts_omit_completion,ts_omit_tap" \
  -ldflags="-s -w -buildid=" \
  -o "${OUT_AAR}" \
  .

rm -f "${ROOT_DIR}/app/libs/tailscale-bridge-sources.jar"
echo "Built ${OUT_AAR}"
