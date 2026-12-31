#!/usr/bin/env bash
# Point CI caches at the external SSD, without letting a dead drive hang the job.
#
# A syscall on an unresponsive disk can block in the kernel, where even SIGKILL
# has no effect. So every access to the SSD happens in a background probe that
# this script polls, and never waits on. The probe's output goes to local files,
# so an abandoned probe cannot hold the Actions step's output pipes open.
#
# Healthy SSD: use it. Not mounted or not writable: use local disk.
# No answer in time: fail the job.
set -euo pipefail

SSD_ROOT="${CI_SSD_CANDIDATE:-/Volumes/T9/ci}"
LIMIT_S="${CI_SSD_PROBE_TIMEOUT_S:-60}"
: "${GITHUB_PATH:?}" "${GITHUB_ENV:?}" "${RUNNER_TEMP:?}" "${RUNNER_NAME:?}"

result_file="$(mktemp "$RUNNER_TEMP/ssd-probe.XXXXXX")"
error_file="$result_file.err"

probe() {
  if [[ ! -d "$SSD_ROOT" || ! -w "$SSD_ROOT" ]]; then
    echo unavailable
    return
  fi
  local canary="$SSD_ROOT/tmp/.probe-$RUNNER_NAME"
  if mkdir -p "$SSD_ROOT"/{tlc,cargo-target/taildrive,cargo-target/taildrive-kani,kani-home,npm-cache,tmp} &&
    echo ok >"$canary" && rm -f "$canary"; then
    echo ready
  else
    echo failed
  fi
}

probe </dev/null >"$result_file" 2>"$error_file" &
probe_pid=$!

deadline=$((SECONDS + LIMIT_S))
while [[ ! -s "$result_file" ]] && ((SECONDS < deadline)); do
  sleep 0.2
done
result="$(cat "$result_file")"

case "$result" in
  ready | unavailable) ;;
  failed)
    cat "$error_file" >&2
    echo "::error title=CI SSD error::$SSD_ROOT is mounted but a directory or file write on it failed. Check the drive on the runner host."
    exit 1
    ;;
  *)
    # Best effort only: a probe stuck in the kernel will ignore this.
    kill -9 "$probe_pid" 2>/dev/null || true
    echo "::error title=CI SSD not responding::$SSD_ROOT did not answer within ${LIMIT_S}s. Check the drive on the runner host; a stuck probe process may remain until the drive recovers or the host reboots."
    exit 1
    ;;
esac

# The runner prepends each entry, so later lines take precedence.
if [[ "$result" == ready ]]; then
  echo "$SSD_ROOT/tools/bin" >>"$GITHUB_PATH"
fi
{
  echo "/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home/bin"
  echo "/opt/homebrew/bin"
  echo "$HOME/.cargo/bin"
} >>"$GITHUB_PATH"

if [[ "$result" == ready ]]; then
  {
    echo "CI_SSD_ROOT=$SSD_ROOT"
    echo "TLC_META_ROOT=$SSD_ROOT/tlc"
    echo "CARGO_TARGET_DIR=$SSD_ROOT/cargo-target/taildrive/$RUNNER_NAME"
    echo "KANI_TARGET_DIR=$SSD_ROOT/cargo-target/taildrive-kani/$RUNNER_NAME"
    echo "KANI_HOME=$SSD_ROOT/kani-home"
    echo "CARGO_AUDIT_DB=$SSD_ROOT/tmp/advisory-db"
    echo "npm_config_cache=$SSD_ROOT/npm-cache"
  } >>"$GITHUB_ENV"
else
  echo "::warning title=CI SSD unavailable::$SSD_ROOT is missing or not writable; using local disk."
  # CI_SSD_ROOT must be set, or formal-verify.sh goes back to the SSD path.
  {
    echo "CI_SSD_ROOT=$RUNNER_TEMP/no-ssd"
    echo "TLC_META_ROOT=$RUNNER_TEMP"
    echo "CARGO_AUDIT_DB=$RUNNER_TEMP/advisory-db"
  } >>"$GITHUB_ENV"
fi
