#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
image=prom/prometheus:v3.17.0@sha256:a6f2ddb4d32d78318cb4b13444db5bc15121785be19b74599ae1067a9a20761c

COPYFILE_DISABLE=1 tar -cf - alerts.rules.yaml alerts.test.yaml |
    docker run --rm -i --network none -w /tmp --entrypoint /bin/sh "$image" -ec '
  tar -xf -
  promtool check rules alerts.rules.yaml
  promtool test rules alerts.test.yaml
'
python3 - <<'PY' | docker run --rm -i --network none --entrypoint /bin/sh "$image" -ec '
  while IFS= read -r query; do
    promtool --experimental promql format "$query" >/dev/null
  done
'
import json

with open("dashboard.json") as f:
    panels = json.load(f)["panels"]
assert panels
for panel in panels:
    for target in panel["targets"]:
        print(target["expr"].replace("$app", "orders").replace("$namespace", "team-esyfo"))
PY
