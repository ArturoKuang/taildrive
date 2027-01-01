#!/bin/sh
set -eu

repo=${TAILDRIVE_REPO:-ArturoKuang/taildrive}
tag=${1:-main-latest}
install_dir=${TAILDRIVE_APP_DIR:-"$HOME/Applications"}
arch=$(uname -m)
artifact_key="macos-app-${arch}"

manifest_url="https://github.com/${repo}/releases/download/${tag}/manifest.json"
tmp_dir=$(mktemp -d)
trap 'rm -rf "$tmp_dir"' EXIT

curl -fsSL "$manifest_url" -o "$tmp_dir/manifest.json"

artifact_info=$(/usr/bin/python3 - "$tmp_dir/manifest.json" "$artifact_key" <<'PY'
import json, sys
data = json.load(open(sys.argv[1]))
art = data["artifacts"][sys.argv[2]]
print(art["url"])
print(art["sha256"])
print(data["version"])
PY
)
download_url=$(printf '%s\n' "$artifact_info" | sed -n '1p')
expected_sha=$(printf '%s\n' "$artifact_info" | sed -n '2p')
version=$(printf '%s\n' "$artifact_info" | sed -n '3p')

echo "Downloading TailDrive ${version} (${artifact_key})..."
curl -fsSL "$download_url" -o "$tmp_dir/TailDrive.zip"
actual_sha=$(shasum -a 256 "$tmp_dir/TailDrive.zip" | awk '{print $1}')
if [ "$actual_sha" != "$expected_sha" ]; then
    echo "Checksum mismatch: expected $expected_sha, got $actual_sha" >&2
    exit 1
fi

/usr/bin/ditto -x -k "$tmp_dir/TailDrive.zip" "$tmp_dir/extracted"
xattr -dr com.apple.quarantine "$tmp_dir/extracted/TailDrive.app" 2>/dev/null || true
codesign --verify --deep "$tmp_dir/extracted/TailDrive.app"

mkdir -p "$install_dir"
target_app="$install_dir/TailDrive.app"
backup_app="$install_dir/.TailDrive.app.backup"

osascript -e 'tell application "TailDrive" to quit' 2>/dev/null || true
pkill -x TailDriveApp 2>/dev/null || true
sleep 1

rm -rf "$backup_app"
if [ -e "$target_app" ]; then
    mv "$target_app" "$backup_app"
fi
if ! mv "$tmp_dir/extracted/TailDrive.app" "$target_app" 2>/dev/null; then
    if ! /usr/bin/ditto "$tmp_dir/extracted/TailDrive.app" "$target_app"; then
        rm -rf "$target_app"
        if [ -e "$backup_app" ]; then
            mv "$backup_app" "$target_app"
        fi
        echo "Could not install TailDrive into $install_dir. The previous app was kept." >&2
        exit 1
    fi
fi
rm -rf "$backup_app"
current_uid=$(id -u)
/usr/bin/pkill -u "$current_uid" -x TailDriveThumbnailExtension >/dev/null 2>&1 || true
/usr/bin/pkill -u "$current_uid" -x TailDrivePreviewExtension >/dev/null 2>&1 || true
/usr/bin/pkill -u "$current_uid" -x TailDriveFinderSync >/dev/null 2>&1 || true
/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister -f "$target_app" >/dev/null 2>&1 || true
for ext_spec in \
    "TailDriveThumbnailExtension.appex:com.taildrive.macos.thumbnail" \
    "TailDrivePreviewExtension.appex:com.taildrive.macos.preview" \
    "TailDriveFinderSync.appex:com.taildrive.macos.findersync"
do
    ext_name="${ext_spec%%:*}"
    ext_id="${ext_spec##*:}"
    ext_path="$target_app/Contents/PlugIns/$ext_name"
    if [ -d "$ext_path" ]; then
        /usr/bin/pluginkit -m -v -A -D -i "$ext_id" 2>/dev/null \
            | awk -F'\t' '$NF ~ /^\// {print $NF}' \
            | while IFS= read -r stale_path; do
                if [ -n "$stale_path" ] && [ "$stale_path" != "$ext_path" ]; then
                    /usr/bin/pluginkit -r "$stale_path" >/dev/null 2>&1 || true
                fi
            done
        /usr/bin/pluginkit -a "$ext_path" >/dev/null 2>&1 || true
        /usr/bin/pluginkit -e use -i "$ext_id" >/dev/null 2>&1 || true
    fi
done
/usr/bin/qlmanage -r >/dev/null 2>&1 || true
/usr/bin/qlmanage -r cache >/dev/null 2>&1 || true
/usr/bin/pkill -u "$current_uid" -x TailDriveThumbnailExtension >/dev/null 2>&1 || true
/usr/bin/pkill -u "$current_uid" -x com.apple.quicklook.ThumbnailsAgent >/dev/null 2>&1 || true
/usr/bin/pkill -u "$current_uid" -x iconservicesagent >/dev/null 2>&1 || true

echo "Installed TailDrive ${version} -> ${target_app}"
if [ "${TAILDRIVE_NO_LAUNCH:-0}" != "1" ]; then
    /usr/bin/open -n "$target_app"
fi
