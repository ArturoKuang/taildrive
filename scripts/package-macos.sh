#!/bin/sh
set -eu

repo_root=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
cd "$repo_root"
# shellcheck source=scripts/build-env.sh
. ./scripts/build-env.sh

channel=${TAILDRIVE_CHANNEL:-dev}
build_number=${TAILDRIVE_BUILD_NUMBER:-$(git rev-list --count HEAD 2>/dev/null || echo 1)}
commit_sha=${TAILDRIVE_COMMIT_SHA:-$(git rev-parse HEAD 2>/dev/null || echo dev)}
short_sha=$(printf '%s' "$commit_sha" | cut -c1-7)
built_at=${TAILDRIVE_BUILT_AT:-$(date -u +"%Y-%m-%dT%H:%M:%SZ")}
base_version=${TAILDRIVE_BASE_VERSION:-0.1.0}
arch=$(uname -m)
out_dir=${TAILDRIVE_DIST_DIR:-"$repo_root/dist"}

export TAILDRIVE_CHANNEL="$channel"
export TAILDRIVE_BUILD_NUMBER="$build_number"
export TAILDRIVE_COMMIT_SHA="$commit_sha"
export TAILDRIVE_BUILT_AT="$built_at"

cargo build --locked --release -p taildrive-ffi
bin_path=$(cd clients/macos && swift build -c release --show-bin-path)
# Force SwiftPM to relink against the freshly built libtaildrive_ffi.a
# (SwiftPM does not track -Xlinker static library mtimes across builds).
rm -f "$bin_path/TailDriveApp"
(cd clients/macos && swift build -c release --product TailDriveApp)
app_bundle="$out_dir/TailDrive.app"
rm -rf "$app_bundle"
mkdir -p "$app_bundle/Contents/MacOS" "$app_bundle/Contents/Resources" "$app_bundle/Contents/PlugIns"
cp "$bin_path/TailDriveApp" "$app_bundle/Contents/MacOS/TailDriveApp"
chmod 755 "$app_bundle/Contents/MacOS/TailDriveApp"
swift "$repo_root/scripts/generate-placeholder-icon.swift" "$app_bundle/Contents/Resources/TailDrivePlaceholder.icns"

# Build and embed the Quick Look Thumbnail Provider extension for 0-byte .taildrive placeholders.
thumb_appex="$app_bundle/Contents/PlugIns/TailDriveThumbnailExtension.appex"
mkdir -p "$thumb_appex/Contents/MacOS"
swiftc -O -parse-as-library \
    -Xlinker -e -Xlinker _NSExtensionMain \
    -framework AppKit -framework CoreGraphics -framework Foundation \
    -framework ImageIO -framework QuickLookThumbnailing -framework UniformTypeIdentifiers \
    "$repo_root/clients/macos/ThumbnailExtension/ThumbnailProvider.swift" \
    -o "$thumb_appex/Contents/MacOS/TailDriveThumbnailExtension"
chmod 755 "$thumb_appex/Contents/MacOS/TailDriveThumbnailExtension"

cat > "$thumb_appex/Contents/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>CFBundleDevelopmentRegion</key>
	<string>en</string>
	<key>CFBundleDisplayName</key>
	<string>TailDrive Thumbnail Extension</string>
	<key>CFBundleExecutable</key>
	<string>TailDriveThumbnailExtension</string>
	<key>CFBundleIdentifier</key>
	<string>com.taildrive.macos.thumbnail</string>
	<key>CFBundleInfoDictionaryVersion</key>
	<string>6.0</string>
	<key>CFBundleName</key>
	<string>TailDriveThumbnailExtension</string>
	<key>CFBundlePackageType</key>
	<string>XPC!</string>
	<key>CFBundleShortVersionString</key>
	<string>${base_version}.${build_number}</string>
	<key>CFBundleSupportedPlatforms</key>
	<array>
		<string>MacOSX</string>
	</array>
	<key>CFBundleVersion</key>
	<string>${build_number}</string>
	<key>LSMinimumSystemVersion</key>
	<string>14.0</string>
	<key>NSExtension</key>
	<dict>
		<key>NSExtensionAttributes</key>
		<dict>
			<key>QLSupportedContentTypes</key>
			<array>
				<string>com.taildrive.placeholder</string>
			</array>
			<key>QLThumbnailMinimumDimension</key>
			<integer>0</integer>
		</dict>
		<key>NSExtensionPointIdentifier</key>
		<string>com.apple.quicklook.thumbnail</string>
		<key>NSExtensionPrincipalClass</key>
		<string>TailDriveThumbnailProvider</string>
	</dict>
</dict>
</plist>
EOF

# Build and embed the Quick Look Preview Provider extension (Spacebar in Finder) for .taildrive placeholders.
preview_appex="$app_bundle/Contents/PlugIns/TailDrivePreviewExtension.appex"
mkdir -p "$preview_appex/Contents/MacOS"
swiftc -O -parse-as-library \
    -Xlinker -e -Xlinker _NSExtensionMain \
    -framework AppKit -framework CoreGraphics -framework Foundation \
    -framework ImageIO -framework QuickLookUI -framework UniformTypeIdentifiers \
    "$repo_root/clients/macos/PreviewExtension/PreviewProvider.swift" \
    -o "$preview_appex/Contents/MacOS/TailDrivePreviewExtension"
chmod 755 "$preview_appex/Contents/MacOS/TailDrivePreviewExtension"

cat > "$preview_appex/Contents/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>CFBundleDevelopmentRegion</key>
	<string>en</string>
	<key>CFBundleDisplayName</key>
	<string>TailDrive Quick Look Preview</string>
	<key>CFBundleExecutable</key>
	<string>TailDrivePreviewExtension</string>
	<key>CFBundleIdentifier</key>
	<string>com.taildrive.macos.preview</string>
	<key>CFBundleInfoDictionaryVersion</key>
	<string>6.0</string>
	<key>CFBundleName</key>
	<string>TailDrivePreviewExtension</string>
	<key>CFBundlePackageType</key>
	<string>XPC!</string>
	<key>CFBundleShortVersionString</key>
	<string>${base_version}.${build_number}</string>
	<key>CFBundleSupportedPlatforms</key>
	<array>
		<string>MacOSX</string>
	</array>
	<key>CFBundleVersion</key>
	<string>${build_number}</string>
	<key>LSMinimumSystemVersion</key>
	<string>14.0</string>
	<key>NSExtension</key>
	<dict>
		<key>NSExtensionAttributes</key>
		<dict>
			<key>QLIsDataBasedPreview</key>
			<true/>
			<key>QLSupportedContentTypes</key>
			<array>
				<string>com.taildrive.placeholder</string>
			</array>
		</dict>
		<key>NSExtensionPointIdentifier</key>
		<string>com.apple.quicklook.preview</string>
		<key>NSExtensionPrincipalClass</key>
		<string>TailDrivePreviewProvider</string>
	</dict>
</dict>
</plist>
EOF

# Build and embed the Finder Sync Extension (Dropbox-style badges + top-level right-click menu).
findersync_appex="$app_bundle/Contents/PlugIns/TailDriveFinderSync.appex"
mkdir -p "$findersync_appex/Contents/MacOS"
swiftc -O -parse-as-library \
    -Xlinker -e -Xlinker _NSExtensionMain \
    -framework AppKit -framework FinderSync -framework Foundation \
    "$repo_root/clients/macos/FinderSyncExtension/FinderSync.swift" \
    "$repo_root/clients/macos/Sources/TailDriveSyncKit/FinderLink.swift" \
    -o "$findersync_appex/Contents/MacOS/TailDriveFinderSync"
chmod 755 "$findersync_appex/Contents/MacOS/TailDriveFinderSync"

cat > "$findersync_appex/Contents/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>CFBundleDevelopmentRegion</key>
	<string>en</string>
	<key>CFBundleDisplayName</key>
	<string>TailDrive Finder Integration</string>
	<key>CFBundleExecutable</key>
	<string>TailDriveFinderSync</string>
	<key>CFBundleIdentifier</key>
	<string>com.taildrive.macos.findersync</string>
	<key>CFBundleInfoDictionaryVersion</key>
	<string>6.0</string>
	<key>CFBundleName</key>
	<string>TailDriveFinderSync</string>
	<key>CFBundlePackageType</key>
	<string>XPC!</string>
	<key>CFBundleShortVersionString</key>
	<string>${base_version}.${build_number}</string>
	<key>CFBundleSupportedPlatforms</key>
	<array>
		<string>MacOSX</string>
	</array>
	<key>CFBundleVersion</key>
	<string>${build_number}</string>
	<key>LSMinimumSystemVersion</key>
	<string>14.0</string>
	<key>NSExtension</key>
	<dict>
		<key>NSExtensionAttributes</key>
		<dict/>
		<key>NSExtensionPointIdentifier</key>
		<string>com.apple.FinderSync</string>
		<key>NSExtensionPrincipalClass</key>
		<string>TailDriveFinderSync</string>
	</dict>
</dict>
</plist>
EOF

thumb_entitlements=$(mktemp)
findersync_entitlements=$(mktemp)
trap 'rm -f "$thumb_entitlements" "$findersync_entitlements"' EXIT
cat > "$thumb_entitlements" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>com.apple.security.app-sandbox</key>
	<true/>
</dict>
</plist>
EOF

# The Finder extension may also read, never write, the one domain the app publishes for it
# (FinderBridge.domain in FinderLink.swift). This works with ad-hoc signing, unlike an app group.
cat > "$findersync_entitlements" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>com.apple.security.app-sandbox</key>
	<true/>
	<key>com.apple.security.temporary-exception.shared-preference.read-only</key>
	<array>
		<string>com.taildrive.macos.finder</string>
	</array>
</dict>
</plist>
EOF

cat > "$app_bundle/Contents/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>CFBundleDevelopmentRegion</key>
	<string>en</string>
	<key>CFBundleExecutable</key>
	<string>TailDriveApp</string>
	<key>CFBundleIdentifier</key>
	<string>com.taildrive.macos</string>
	<key>CFBundleInfoDictionaryVersion</key>
	<string>6.0</string>
	<key>CFBundleName</key>
	<string>TailDrive</string>
	<key>CFBundleDisplayName</key>
	<string>TailDrive</string>
	<key>CFBundlePackageType</key>
	<string>APPL</string>
	<key>CFBundleShortVersionString</key>
	<string>${base_version}</string>
	<key>CFBundleVersion</key>
	<string>${build_number}</string>
	<key>LSMinimumSystemVersion</key>
	<string>14.0</string>
	<key>LSUIElement</key>
	<true/>
	<key>NSHighResolutionCapable</key>
	<true/>
	<key>TailDriveChannel</key>
	<string>${channel}</string>
	<key>TailDriveCommitSHA</key>
	<string>${commit_sha}</string>
	<key>TailDriveBuiltAt</key>
	<string>${built_at}</string>
	<key>CFBundleURLTypes</key>
	<array>
		<dict>
			<key>CFBundleTypeRole</key>
			<string>Viewer</string>
			<key>CFBundleURLName</key>
			<string>com.taildrive.macos.action</string>
			<key>CFBundleURLSchemes</key>
			<array>
				<string>taildrive</string>
			</array>
		</dict>
	</array>
	<key>CFBundleDocumentTypes</key>
	<array>
		<dict>
			<key>CFBundleTypeIconFile</key>
			<string>TailDrivePlaceholder</string>
			<key>CFBundleTypeName</key>
			<string>TailDrive Online-Only File</string>
			<key>CFBundleTypeRole</key>
			<string>Viewer</string>
			<key>LSHandlerRank</key>
			<string>Owner</string>
			<key>LSItemContentTypes</key>
			<array>
				<string>com.taildrive.placeholder</string>
			</array>
		</dict>
	</array>
	<key>NSServices</key>
	<array>
		<dict>
			<key>NSMenuItem</key>
			<dict>
				<key>default</key>
				<string>TailDrive: Make Online-Only</string>
			</dict>
			<key>NSMessage</key>
			<string>makeOnlineOnly</string>
			<key>NSPortName</key>
			<string>TailDrive</string>
			<key>NSSendFileTypes</key>
			<array>
				<string>public.item</string>
			</array>
		</dict>
		<dict>
			<key>NSMenuItem</key>
			<dict>
				<key>default</key>
				<string>TailDrive: Make Available Offline</string>
			</dict>
			<key>NSMessage</key>
			<string>makeAvailableOffline</string>
			<key>NSPortName</key>
			<string>TailDrive</string>
			<key>NSSendFileTypes</key>
			<array>
				<string>public.item</string>
			</array>
		</dict>
	</array>
	<key>UTExportedTypeDeclarations</key>
	<array>
		<dict>
			<key>UTTypeIconFile</key>
			<string>TailDrivePlaceholder</string>
			<key>UTTypeIdentifier</key>
			<string>com.taildrive.placeholder</string>
			<key>UTTypeDescription</key>
			<string>TailDrive Online-Only File</string>
			<key>UTTypeConformsTo</key>
			<array>
				<string>public.data</string>
				<string>public.item</string>
			</array>
			<key>UTTypeTagSpecification</key>
			<dict>
				<key>public.filename-extension</key>
				<array>
					<string>taildrive</string>
				</array>
			</dict>
		</dict>
	</array>
</dict>
</plist>
EOF

codesign --force --sign - --entitlements "$thumb_entitlements" "$thumb_appex"
codesign --force --sign - --entitlements "$thumb_entitlements" "$preview_appex"
codesign --force --sign - --entitlements "$findersync_entitlements" "$findersync_appex"
codesign --force --sign - "$app_bundle"
codesign --verify --deep --strict "$app_bundle"

zip_path="$out_dir/TailDrive-macos-${arch}-${short_sha}.zip"
rm -f "$zip_path"
/usr/bin/ditto -c -k --sequesterRsrc --keepParent "$app_bundle" "$zip_path"
echo "Packaged $app_bundle"
echo "Archive $zip_path"
