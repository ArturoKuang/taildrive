#!/bin/sh
set -eu
cd "$(dirname "$0")"
# shellcheck source=scripts/build-env.sh
. ./scripts/build-env.sh
exec python3 -B scripts/td.py "$@"
