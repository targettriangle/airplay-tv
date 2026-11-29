#!/usr/bin/env bash
# Runs a command inside the Android build image (JDK 17, SDK 34, NDK r27, CMake).
# Usage: scripts/docker-build.sh ./gradlew assembleDebug
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
IMAGE=airplay-tv-builder
docker image inspect $IMAGE >/dev/null 2>&1 || docker build -t $IMAGE "$ROOT/docker"
mkdir -p "$HOME/.gradle"
exec docker run --rm -u "$(id -u):$(id -g)" -e HOME=/tmp -e GRADLE_USER_HOME=/gradle \
  -v "$HOME/.gradle:/gradle" -v "$ROOT:/src" -w /src $IMAGE "$@"
