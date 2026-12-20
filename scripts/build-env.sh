#!/bin/sh
# Source at the repository root. Share dependency downloads, never another
# worktree's compiled artifacts. CI supplies its own isolated scratch paths.
if [ "${GITHUB_ACTIONS:-}" != true ] || [ "${CI:-}" != true ]; then
    export CARGO_TARGET_DIR="$PWD/target"
    export KANI_TARGET_DIR="$CARGO_TARGET_DIR/kani"
    export CI_SSD_ROOT="$CARGO_TARGET_DIR/local-tools"
fi
