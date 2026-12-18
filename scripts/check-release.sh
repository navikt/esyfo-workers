#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

version=${1:?Expected release version}
first=${2:?Expected a staged Maven repository}
second=${3:?Expected a second Maven repository}

[[ "$version" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] || exit 1
grep -Fxq "version=$version" gradle.properties || { echo "Wrong release version" >&2; exit 1; }

for module in esyfo-workers esyfo-workers-testkit; do
    path="no/nav/esyfo/workers/$module/$version/$module-$version"
    for suffix in .jar -sources.jar .pom .module; do
        test -s "$first/$path$suffix"
        cmp "$first/$path$suffix" "$second/$path$suffix"
        if [[ "${CHECK_REGISTRY:-}" == "true" ]]; then
            status=$(curl --silent --show-error --max-time 30 --output /dev/null --write-out "%{http_code}" \
                --user "${GITHUB_ACTOR:?}:${GITHUB_TOKEN:?}" \
                "https://maven.pkg.github.com/navikt/esyfo-workers/$path$suffix")
            if [[ "$status" != 404 ]]; then
                echo "Cannot confirm an unused version for $module$suffix ($status)" >&2
                exit 1
            fi
        fi
    done
done
echo "Verified $version for both modules."
