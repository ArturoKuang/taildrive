#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../web"
stamp=node_modules/.taildrive-dependencies
key=$(shasum -a 256 package.json package-lock.json && node -p 'process.version + process.arch')
if [[ ! -x node_modules/.bin/tsc || ! -x node_modules/.bin/playwright || ! -x node_modules/.bin/vite ||
      ! -f "$stamp" || "$(cat "$stamp")" != "$key" ]]; then
  npm ci --no-audit --no-fund --prefer-offline
  printf '%s\n' "$key" > "$stamp"
fi
