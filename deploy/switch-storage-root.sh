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
AGENTS="$HOME/Library/LaunchAgents"
GARAGE_CFG="$HOME/.taildrive/garage/config.toml"
ENV_FILE="$HOME/.taildrive/taildrive.env"
QUOTA_BYTES=$(( QUOTA_GB * 1024 * 1024 * 1024 ))

die() {
  echo "$*" >&2
  exit 1
}

# storage plan CONFIG AGENT TARGET          checks both sides and prints the current folders
# storage mark TARGET META DATA             marks the target as an unfinished copy of them
# storage switch CONFIG ENV TARGET QUOTA    configures the copy
storage() {
  python3 - "$@" <<'PY'
import os, pathlib, plistlib, re, sys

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
    {"plan": plan, "mark": mark, "switch": switch}[command](*values)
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
  echo "[DRY RUN] Would stop com.local.taildrive-server & com.local.garage"
  echo "[DRY RUN] Would rsync $META -> $TARGET/garage/meta"
  echo "[DRY RUN] Would rsync $DATA -> $TARGET/garage/data"
  echo "[DRY RUN] Would update $GARAGE_CFG and TAILDRIVE_QUOTA_BYTES in $ENV_FILE"
  echo "[DRY RUN] Would restart LaunchAgents and verify /v1/health"
  exit 0
fi

BACKUP=$(mktemp -d)
cp "$GARAGE_CFG" "$BACKUP/config.toml"
cp "$ENV_FILE" "$BACKUP/taildrive.env"
SWITCHED=0
start_services() {
  launchctl bootstrap "gui/$(id -u)" "$HOME/Library/LaunchAgents/com.local.garage.plist"
  sleep 2
  launchctl bootstrap "gui/$(id -u)" "$HOME/Library/LaunchAgents/com.local.taildrive-server.plist"
}
# The old storage is only copied, so it stays usable until a service runs on the new one. After
# that, going back could hide files that were written in between.
finish() {
  status=$?
  trap - EXIT
  if [[ "$status" -ne 0 && "$SWITCHED" -eq 0 ]]; then
    echo "Migration failed. Restarting the services on the old storage." >&2
    cat "$BACKUP/config.toml" > "$GARAGE_CFG"
    cat "$BACKUP/taildrive.env" > "$ENV_FILE"
    storage mark "$TARGET" "$META" "$DATA"
    start_services || echo "Could not restart the services. Start them by hand." >&2
  elif [[ "$status" -ne 0 ]]; then
    echo "The new storage is configured, but the services are not healthy. Check them by hand." >&2
  fi
  rm -rf "$BACKUP"
  exit "$status"
}
trap finish EXIT
storage mark "$TARGET" "$META" "$DATA"

launchctl bootout "gui/$(id -u)" "$HOME/Library/LaunchAgents/com.local.taildrive-server.plist"
launchctl bootout "gui/$(id -u)" "$HOME/Library/LaunchAgents/com.local.garage.plist"

# The target only holds an earlier, unfinished copy, which may be older than the source.
rsync -aH --delete --ignore-times "$META/" "$TARGET/garage/meta/"
rsync -aH --delete "$DATA/" "$TARGET/garage/data/"

storage switch "$GARAGE_CFG" "$ENV_FILE" "$TARGET" "$QUOTA_BYTES"

SWITCHED=1
start_services
sleep 2

curl -sf -H "Tailscale-User-Login: verify@ts.net" http://127.0.0.1:8787/v1/health
echo ""
echo "Storage root migration complete. The old storage is still in $META and $DATA."
echo "Update Garage node capacity via: garage -c $GARAGE_CFG layout assign -z dc1 -c ${QUOTA_GB}G <NODE_ID> && garage -c $GARAGE_CFG layout apply --version <NEXT>"
