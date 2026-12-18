#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ -z "${DOCKER_HOST:-}" && ! -S /var/run/docker.sock && -S "$HOME/.rd/docker.sock" ]]; then
    export DOCKER_HOST="unix://$HOME/.rd/docker.sock"
    export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
fi
./gradlew "$@" clean build stage
./gradlew -p example "$@" clean check run
./ops/check.sh
version=$(sed -n 's/^version=//p' gradle.properties)
./gradlew -p .github/release-maven "$@" publish "-PreleaseVersion=$version" \
    "-Pstaging=$PWD/build/repository" "-Pdestination=file:$PWD/build/release-check"
./scripts/check-release.sh "$version" build/repository build/release-check
