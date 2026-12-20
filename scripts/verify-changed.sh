#!/usr/bin/env bash
# Compatibility entrypoint. With no flags, inspect only working tree changes.
set -euo pipefail
cd "$(dirname "$0")/.."
exec ./td verify --working "$@"
