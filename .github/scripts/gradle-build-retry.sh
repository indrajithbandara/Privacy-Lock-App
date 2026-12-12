#!/usr/bin/env bash
set -euo pipefail

# Retry only a recognized remote artifact-resolution / transient network
# failure; any actual code, lint, test or signing failure is returned
# immediately. No check is skipped.
log=$(mktemp)
trap 'rm -f -- "$log"' EXIT
for attempt in 1 2 3; do
  if gradle "$@" 2>&1 | tee "$log"; then exit 0; fi
  if [[ "$attempt" == 3 ]] || ! grep -Eq 'UnknownPluginException|was not found in any of the following sources|could not resolve plugin artifact|Could not (GET|HEAD)|java\.io\.IOException|Connection reset|Read timed out|Connect timed out|502 Bad Gateway|503 Service Unavailable|429 Too Many Requests' "$log"; then
    grep -E '^e:|FAILURE|error:|Could not|failed|Exception' "$log" | head -30 | while IFS= read -r line; do
      echo "::error title=gradle-build::${line//%/%25}"
    done || true
    exit 1
  fi
  printf 'Retrying transient artifact resolution failure (%s/3)\n' "$attempt"
  sleep 10
done
