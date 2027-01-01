#!/usr/bin/env bash
set -euo pipefail

# Copy TailDrive's Garage storage to another volume, such as an external SSD, and switch Garage to
# the copy. The old storage is never changed or removed.
# Usage:
#   ./deploy/switch-storage-root.sh --target /Volumes/MySSD/taildrive --quota-gb 500 [--dry-run]

TARGET=""
QUOTA_GB=""
DRY_RUN=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --target) TARGET="$2"; shift 2 ;;
    --quota-gb) QUOTA_GB="$2"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    *) echo "Unknown arg: $1" >&2; exit 1 ;;
  esac
done

if [[ -z "$TARGET" || ! "$QUOTA_GB" =~ ^[1-9][0-9]*$ ]]; then
  echo "Usage: $0 --target /Volumes/<Drive>/taildrive --quota-gb <GB> [--dry-run]" >&2
  exit 1
fi

GARAGE=com.local.garage
SERVER=com.local.taildrive-server
AGENTS="$HOME/Library/LaunchAgents"
DOMAIN="gui/$(id -u)"
GARAGE_CFG="$HOME/.taildrive/garage/config.toml"
ENV_FILE="$HOME/.taildrive/taildrive.env"
QUOTA_BYTES=$(( QUOTA_GB * 1024 * 1024 * 1024 ))
STOP_SECONDS=${STOP_SECONDS:-60}

die() {
  echo "$*" >&2
  exit 1
}

# storage plan CONFIG AGENT TARGET          checks both sides and prints the current folders
# storage mark TARGET META DATA             marks the target as an unfinished copy of them
# storage users META                        prints the processes that have the metadata open
# storage switch CONFIG ENV TARGET QUOTA    configures the copy
storage() {
  python3 - "$@" <<'PY'
import os, pathlib, plistlib, re, subprocess, sys

KEYS = ("metadata_dir", "data_dir")
FOLDERS = ("meta", "data")
MARKER = ".unfinished-migration"


def stop(message):
    sys.exit(f"{message}\nNothing was changed.")


def setting(text, key):
    """Finds a folder in the configuration. Refuses anything but one plain string at the top level."""
    mentions = re.findall(rf"^[ \t]*[\"']?{key}[\"']?[ \t]*=", text, re.M)
    top = re.split(r"^[ \t]*\[", text, maxsplit=1, flags=re.M)[0]
    found = re.search(rf"^[ \t]*{key}[ \t]*=[ \t]*(\"[^\"\\\x00-\x1f]+\"|'[^'\x00-\x1f]+')[ \t]*(#.*)?$", top, re.M)
    if len(mentions) != 1 or not found or '"""' in text or "'''" in text:
        stop(f"Cannot tell which {key} Garage uses now.")
    return found


def overlap(a, b):
    """Whether one folder is the other or lies in it, whatever their paths look like."""
    def within(path, folder):
        while not (os.path.exists(path) and os.path.samefile(path, folder)):
            if path == os.path.dirname(path):
                return False
            path = os.path.dirname(path)
        return True
    a, b = os.path.realpath(a), os.path.realpath(b)
    return os.path.exists(b) and within(a, b) or os.path.exists(a) and within(b, a)


def origin(sources):
    return "".join(f"{source}\n" for source in sources)


def plan(config, agent, target):
    arguments = plistlib.loads(pathlib.Path(agent).read_bytes()).get("ProgramArguments", [])
    configs = [value for name, value in zip(arguments, arguments[1:]) if name in ("-c", "--config")]
    if [os.path.realpath(path) for path in configs] != [os.path.realpath(config)]:
        stop(f"{agent} does not start Garage with {config}.")
    text = pathlib.Path(config).read_text(encoding="utf-8")
    sources = [setting(text, key).group(1)[1:-1] for key in KEYS]
    for source in sources:
        if not os.path.isabs(source) or not os.path.isdir(source) or not os.listdir(source):
            stop(f"Garage's current folder is missing or empty: {source}")
    sources = [os.path.realpath(source) for source in sources]

    if not os.path.isabs(target) or re.search(r'["\\\x00-\x1f]', target):
        stop("The target must be an absolute path without quotes or backslashes.")
    root = os.path.join(target, "garage")
    folders = [os.path.join(root, name) for name in FOLDERS]
    marker = os.path.join(root, MARKER)
    for path in (root, marker, *folders):
        if os.path.islink(path):
            stop(f"The target must not contain links: {path}")
    if any(overlap(source, root) for source in sources):
        stop(f"Garage already keeps its storage in {root}.")
    entries = set(os.listdir(root)) if os.path.exists(root) else set()
    if MARKER in entries:
        own = entries <= {MARKER, *FOLDERS} and pathlib.Path(marker).read_text(encoding="utf-8") == origin(sources)
    else:
        own = entries <= set(FOLDERS) and not any(os.listdir(os.path.join(root, name)) for name in entries)
    if not own:
        stop(f"{root} holds something other than an unfinished copy of the current storage.")
    print(origin(sources), end="")


def mark(target, *sources):
    for name in ("", *FOLDERS):
        os.makedirs(os.path.join(target, "garage", name), exist_ok=True)
        if not name:
            pathlib.Path(target, "garage", MARKER).write_text(origin(sources), encoding="utf-8")


def users(meta):
    # lsof reports success and failure alike. It works if it finds the folder this process holds open.
    os.open(meta, os.O_RDONLY)
    found = subprocess.run(["lsof", "-w", "-t", "+D", meta], stdout=subprocess.PIPE, text=True).stdout.split()
    if str(os.getpid()) not in found:
        sys.exit(f"Cannot tell whether {meta} is in use.")
    print(*(pid for pid in found if pid != str(os.getpid())))


def switch(config, env, target, quota):
    # From here on, the target may become the live storage. No later run may take it for a copy.
    pathlib.Path(target, "garage", MARKER).unlink()
    config, env = pathlib.Path(config), pathlib.Path(env)
    text = config.read_text(encoding="utf-8")
    for key, name in zip(KEYS, FOLDERS):
        start, end = setting(text, key).span(1)
        text = f'{text[:start]}"{target}/garage/{name}"{text[end:]}'
    config.write_text(text, encoding="utf-8")
    line = f"TAILDRIVE_QUOTA_BYTES={quota}"
    text, found = re.subn(r"^TAILDRIVE_QUOTA_BYTES=.*$", line, env.read_text(encoding="utf-8"), flags=re.M)
    env.write_text(text if found else "\n".join([*text.splitlines(), line, ""]), encoding="utf-8")


command, *values = sys.argv[1:]
try:
    {"plan": plan, "mark": mark, "users": users, "switch": switch}[command](*values)
except (OSError, ValueError) as error:
    sys.exit(f"Migration step '{command}' failed: {error}")
PY
}

PLAN=$(storage plan "$GARAGE_CFG" "$AGENTS/$GARAGE.plist" "$TARGET")
{ IFS= read -r META; IFS= read -r DATA; } <<<"$PLAN"

echo "Current storage: $META and $DATA"
echo "Target storage root: $TARGET"
echo "New quota: ${QUOTA_GB} GB (${QUOTA_BYTES} bytes)"

if [[ "$DRY_RUN" -eq 1 ]]; then
  echo "[DRY RUN] Would stop $SERVER & $GARAGE if they are running, and wait until they are gone"
  echo "[DRY RUN] Would rsync $META -> $TARGET/garage/meta"
  echo "[DRY RUN] Would rsync $DATA -> $TARGET/garage/data"
  echo "[DRY RUN] Would update $GARAGE_CFG and TAILDRIVE_QUOTA_BYTES in $ENV_FILE"
  echo "[DRY RUN] Would restart the services that were running and verify /v1/health"
  exit 0
fi

# Every check below stops the migration if its answer is not clear.

# Prints loaded or absent.
state() {
  local answer status=0
  answer=$(launchctl print "$DOMAIN/$1" 2>&1) || status=$?
  if [[ "$status" -eq 0 ]]; then
    echo loaded
  elif [[ "$status" -eq 113 && "$answer" == *"Could not find service"* ]]; then
    echo absent
  else
    die "Cannot tell whether $1 is running: $answer"
  fi
}

# Prints the process of a loaded service and everything it started.
processes() {
  local answer pid
  answer=$(launchctl print "$DOMAIN/$1") || die "Cannot tell which process $1 has."
  pid=$(awk '$1 == "pid" && $2 == "=" { print $3; exit }' <<<"$answer")
  if [[ -z "$pid" ]]; then
    case "$(awk -F ' = ' '$1 ~ /^[ \t]*state$/ { print $2; exit }' <<<"$answer")" in
      "not running" | "spawn scheduled" | waiting) return 0 ;;
      *) die "Cannot tell which process $1 has." ;;
    esac
  fi
  ps -axo pid=,ppid= | awk -v first="$pid" '
    { parent[$1] = $2 }
    END {
      if (!(first in parent)) exit 1
      family[first] = 1
      do {
        grew = 0
        for (p in parent) if (!(p in family) && (parent[p] in family)) { family[p] = 1; grew = 1 }
      } while (grew)
      for (p in family) printf "%s ", p
    }' || die "Cannot tell which processes $1 has. Try again."
}

# Succeeds only if a process list that shows this script shows none of the given processes.
gone() {
  ps -axo pid=,ppid= | awk -v self="$$" -v pids="$1" '
    BEGIN { split(pids, list, " "); for (i in list) wanted[list[i]] = 1 }
    $1 == self { complete = 1 }
    $1 in wanted { found = 1 }
    END { exit !(complete && !found) }'
}

# launchctl can return before the processes are gone, and can fail although they are stopping.
stop_service() {
  local label=$1 pids=$2 answer waited
  answer=$(launchctl bootout "$DOMAIN/$label" 2>&1) || true
  for (( waited = 0; waited < STOP_SECONDS; waited++ )); do
    if [[ "$(state "$label" 2>/dev/null)" == absent ]] && gone "$pids"; then return 0; fi
    sleep 1
  done
  die "$label did not certainly stop within $STOP_SECONDS seconds. Check it by hand. $answer"
}

# Also finds a Garage that was started by hand.
require_unused_storage() {
  local users
  users=$(storage users "$META") || exit 1
  if [[ "$(state "$GARAGE")" != absent || -n "$users" ]]; then
    die "Garage's metadata is still in use, or may be. Processes: ${users:-$GARAGE}"
  fi
}

# Puts a service back unless it never stopped. A second process on the same storage would do harm.
start_again() {
  local label=$1 pids=$2
  case "$(state "$label")" in
    loaded) return 0 ;;
    absent) ;;
    *) return 1 ;;
  esac
  if ! gone "$pids"; then
    echo "$label may still be shutting down." >&2
    return 1
  fi
  launchctl bootstrap "$DOMAIN" "$AGENTS/$label.plist"
}

# The old storage is only copied, so it stays usable until Garage runs on the new one. After that,
# going back could hide files that were written in between.
finish() {
  local status=$?
  trap - EXIT
  trap '' HUP INT TERM
  set +e
  if [[ "$NEW_STORAGE_USED" -eq 1 && "$COMPLETE" -eq 0 ]]; then
    echo "Garage was started on the new storage and may have written to it, so it stays configured." >&2
    echo "Check the services by hand. The previous settings are in $BACKUP. The old storage is unchanged." >&2
    exit "$(( status ? status : 1 ))"
  fi
  if [[ "$COMPLETE" -eq 0 ]]; then
    echo "Migration failed. Going back to the old storage." >&2
    status=$(( status ? status : 1 ))
    if [[ "$SWITCHED" -eq 1 ]]; then
      if ! cat "$BACKUP/config.toml" > "$GARAGE_CFG" || ! cat "$BACKUP/taildrive.env" > "$ENV_FILE"; then
        echo "Could not restore the settings. Copy them from $BACKUP before you start the services." >&2
        exit "$status"
      fi
      storage mark "$TARGET" "$META" "$DATA"
    fi
    if [[ "$GARAGE_WAS" == loaded ]]; then
      start_again "$GARAGE" "$GARAGE_PIDS" || echo "Could not restart $GARAGE. Start it by hand." >&2
      sleep 2
    fi
    if [[ "$SERVER_WAS" == loaded ]]; then
      start_again "$SERVER" "$SERVER_PIDS" || echo "Could not restart $SERVER. Start it by hand." >&2
    fi
  fi
  rm -rf "$BACKUP"
  exit "$status"
}

command -v lsof >/dev/null || die "lsof is needed to check that the storage is not in use."
GARAGE_WAS=$(state "$GARAGE")
SERVER_WAS=$(state "$SERVER")
GARAGE_PIDS=""
SERVER_PIDS=""
if [[ "$GARAGE_WAS" == loaded ]]; then GARAGE_PIDS=$(processes "$GARAGE"); fi
if [[ "$SERVER_WAS" == loaded ]]; then SERVER_PIDS=$(processes "$SERVER"); fi

SWITCHED=0
NEW_STORAGE_USED=0
COMPLETE=0
BACKUP=$(mktemp -d "$HOME/.taildrive/migration-backup.XXXXXX")
trap finish EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM
cp "$GARAGE_CFG" "$BACKUP/config.toml"
cp "$ENV_FILE" "$BACKUP/taildrive.env"
storage mark "$TARGET" "$META" "$DATA"

if [[ "$SERVER_WAS" == loaded ]]; then stop_service "$SERVER" "$SERVER_PIDS"; fi
if [[ "$GARAGE_WAS" == loaded ]]; then stop_service "$GARAGE" "$GARAGE_PIDS"; fi
require_unused_storage

# The target only holds an earlier, unfinished copy, which may be older than the source.
rsync -aH --delete --ignore-times "$META/" "$TARGET/garage/meta/"
rsync -aH --delete "$DATA/" "$TARGET/garage/data/"
# A login during a long copy starts the services again.
require_unused_storage

SWITCHED=1
storage switch "$GARAGE_CFG" "$ENV_FILE" "$TARGET" "$QUOTA_BYTES"

if [[ "$GARAGE_WAS" == loaded ]]; then
  NEW_STORAGE_USED=1
  if ! launchctl bootstrap "$DOMAIN" "$AGENTS/$GARAGE.plist"; then
    # If launchd does not know the service, Garage has certainly not run.
    if [[ "$(state "$GARAGE")" == absent ]]; then NEW_STORAGE_USED=0; fi
    die "Could not start $GARAGE on the new storage."
  fi
  sleep 2
fi
if [[ "$SERVER_WAS" == loaded ]]; then
  launchctl bootstrap "$DOMAIN" "$AGENTS/$SERVER.plist"
fi
if [[ "$GARAGE_WAS" == loaded && "$SERVER_WAS" == loaded ]]; then
  # Startup can wait for the previous server's spool lock or for storage recovery.
  deadline=$((SECONDS + 60))
  for (( attempt = 1; attempt <= 60; attempt++ )); do
    if curl -sf --max-time 3 -H "Tailscale-User-Login: verify@ts.net" http://127.0.0.1:8787/v1/health; then
      break
    fi
    if (( SECONDS >= deadline || attempt == 60 )); then
      die "The server did not pass /v1/health within 60 seconds."
    fi
    sleep 1
  done
  echo ""
else
  echo "Not all services were running before, so the ones that were off are still off and /v1/health was not checked."
fi
COMPLETE=1
echo "Storage root migration complete. The old storage is still in $META and $DATA."
echo "Update Garage node capacity via: garage -c $GARAGE_CFG layout assign -z dc1 -c ${QUOTA_GB}G <NODE_ID> && garage -c $GARAGE_CFG layout apply --version <NEXT>"
