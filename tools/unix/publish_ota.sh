#!/bin/bash
# Publishes the current commit as an over-the-air update of this fork:
# builds the APKs, uploads them as a GitHub release and points the manifest read by the app to them.
# See android/app/src/main/java/app/organicmaps/ota/OtaUpdate.kt for the manifest.
#
# Usage: tools/unix/publish_ota.sh "What changed, in one line"
#
# Requires: gh (authenticated), the Android SDK, and the debug keystore the installed app was signed with.
set -euo pipefail

RELEASES_REPO="ricocorreia1/organicmaps-releases"
APPLICATION_ID="app.organicmaps.profileable"
ABIS=(arm64-v8a x86_64)

NOTES="${1:?Usage: $0 \"release notes\"}"

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$REPO_ROOT"

# The version comes from the last commit, so the APK has to be built from exactly that commit.
if ! git diff --quiet HEAD -- . ':!*.apk'; then
  echo "There are uncommitted changes: commit them first." >&2
  exit 1
fi

VERSION_CODE="$(tools/unix/version.sh android_code)"
VERSION_NAME="$(tools/unix/version.sh android_name)"
TAG="v$VERSION_CODE"

if gh release view "$TAG" --repo "$RELEASES_REPO" >/dev/null 2>&1; then
  echo "The release $TAG is already published: make a new commit to get a new version." >&2
  exit 1
fi

ANDROID_HOME="${ANDROID_HOME:-$LOCALAPPDATA/Android/Sdk}"
export ANDROID_HOME
export PATH="$ANDROID_HOME/cmake/3.22.1/bin:$PATH"

echo "Building $VERSION_NAME ($VERSION_CODE)..."
(cd android && ./gradlew assembleFdroidProfileable -Parm64 -Px64 -PsplitApk)

OUT_DIR="android/app/build/outputs/apk/fdroid/profileable"
STAGE_DIR="$(mktemp -d)"
trap 'rm -rf "$STAGE_DIR"' EXIT

APKS_JSON=""
ASSETS=()
for abi in "${ABIS[@]}"; do
  apk="$(ls "$OUT_DIR"/*"$VERSION_CODE"*"$abi"*.apk | head -1)"
  asset="OrganicMaps-$VERSION_CODE-$abi.apk"
  cp "$apk" "$STAGE_DIR/$asset"
  sha256="$(sha256sum "$STAGE_DIR/$asset" | cut -d' ' -f1)"
  url="https://github.com/$RELEASES_REPO/releases/download/$TAG/$asset"
  APKS_JSON+="${APKS_JSON:+,}
    \"$abi\": { \"url\": \"$url\", \"sha256\": \"$sha256\" }"
  ASSETS+=("$STAGE_DIR/$asset")
done

# The assets go first: the manifest must never point to a file that is not there yet.
gh release create "$TAG" "${ASSETS[@]}" --repo "$RELEASES_REPO" --title "$VERSION_NAME" --notes "$NOTES"

# Escaped to ASCII: the console encoding must not leak into the manifest.
NOTES_JSON="$(python -c 'import json, sys; print(json.dumps(sys.argv[1]))' "$NOTES")"
cat > "$STAGE_DIR/manifest.json" <<EOF
{
  "applicationId": "$APPLICATION_ID",
  "versionCode": $VERSION_CODE,
  "versionName": "$VERSION_NAME",
  "notes": $NOTES_JSON,
  "apks": {$APKS_JSON
  }
}
EOF

MANIFEST_SHA="$(gh api "repos/$RELEASES_REPO/contents/manifest.json" --jq .sha 2>/dev/null || true)"
gh api -X PUT "repos/$RELEASES_REPO/contents/manifest.json" \
  -f message="$VERSION_NAME: $NOTES" \
  -f content="$(base64 -w0 "$STAGE_DIR/manifest.json")" \
  ${MANIFEST_SHA:+-f sha="$MANIFEST_SHA"} >/dev/null

echo "Published $VERSION_NAME ($VERSION_CODE). Installed apps will offer it within 15 minutes."
