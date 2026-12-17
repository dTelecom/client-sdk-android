#!/usr/bin/env bash
set -euo pipefail

dir=${1:-rtc/build/security}
cd "$dir"
jq -e '(.queries | length > 0) and any(.queries[]; .package.name == "io.github.webrtc-sdk:android-prefixed")' inventory.json >/dev/null
curl -fsS --retry 3 --max-time 60 -H 'Content-Type: application/json' --data-binary @inventory.json \
  https://api.osv.dev/v1/querybatch -o osv.json
jq -er --slurpfile inventory inventory.json '
  $inventory[0].queries as $q |
  if (.results | type != "array" or length != ($q | length)) then error("Incomplete OSV response") else
    .results | to_entries[] | .key as $i |
    if (.value | type != "object" or has("error") or has("next_page_token")) then error("Incomplete OSV result") else
      "\($q[$i].package.name)@\($q[$i].version) \([.value.vulns[]?.id] | join(" "))"
    end
  end' osv.json
jq -e 'all(.results[]; (.vulns // []) == [])' osv.json >/dev/null || {
  echo "OSV reported affected runtime dependencies. Review osv.json before release." >&2
  exit 1
}
