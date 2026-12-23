#!/usr/bin/env bash
set -euo pipefail

dir=${1:-rtc/build/security}
cd "$dir"
jq -e '(.queries | length > 0) and any(.queries[]; .package.name == "io.github.webrtc-sdk:android-prefixed")' inventory.json >/dev/null
curl -fsS --retry 3 --max-time 60 -H 'Content-Type: application/json' --data-binary @inventory.json \
  https://api.osv.dev/v1/querybatch -o osv.json
jq -e --arg ecosystem "Maven" '
  .queries | type == "array" and length > 0 and
  all(.[]; .package.ecosystem == $ecosystem and (.package.name | type == "string" and length > 0)
    and (.version | type == "string" and length > 0))
' inventory.json >/dev/null
jq -er --slurpfile inventory inventory.json '
  $inventory[0].queries as $q |
  if (.results | type != "array" or length != ($q | length)) then error("Incomplete OSV response") else
    .results | to_entries[] | .key as $i |
    if (.value | type != "object" or has("error") or has("next_page_token") or
        (has("vulns") and (.vulns | type != "array" or any(.[]; .id | type != "string" or length == 0))))
    then error("Incomplete OSV result") else
      "\($q[$i].package.name)@\($q[$i].version) \([.value.vulns[]?.id] | join(" "))"
    end
  end' osv.json
if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
  jq -r '"Runtime inventory: \(.results | length) packages, \([.results[].vulns[]?.id] | unique | length) OSV findings"' osv.json >> "$GITHUB_STEP_SUMMARY"
fi
jq -e 'all(.results[]; (.vulns // []) == [])' osv.json >/dev/null || {
  echo "OSV reported affected runtime dependencies. Review osv.json before release." >&2
  exit 1
}
