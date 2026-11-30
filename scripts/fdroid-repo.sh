#!/usr/bin/env bash
# Adds a signed release APK to our F-Droid repository and re-signs its index.
#
#   scripts/fdroid-repo.sh <release.apk> <site-dir>
#
# <site-dir> is a checkout of the gh-pages branch; the repository lives in <site-dir>/fdroid/repo
# and is served at https://targettriangle.github.io/airplay-tv/fdroid/repo.
# Env: FDROID_KEYSTORE (path), FDROID_KEYSTORE_PASSWORD, ANDROID_HOME,
#      FDROID (command that runs fdroidserver, default "fdroid").
set -euo pipefail
APK=$(realpath "$1"); SITE=$(realpath "$2")
ROOT=$(cd "$(dirname "$0")/.." && pwd)
APP=com.targettriangle.airplaytv
KEEP=3   # newest APKs kept in the repository
: "${FDROID_KEYSTORE:?}" "${FDROID_KEYSTORE_PASSWORD:?}" "${ANDROID_HOME:?}"
FDROID=${FDROID:-fdroid}

W=$SITE/fdroid
mkdir -p "$W/repo" "$W/metadata"
cp "$APK" "$W/repo/"
# Keep only the newest $KEEP APKs (names sort by version: mirror-receiver-YYYY.MM.N.apk).
ls "$W/repo"/*.apk | sort -V | head -n -"$KEEP" | xargs -r rm -f

cp "$ROOT/fdroid/$APP.yml" "$W/metadata/$APP.yml"
rm -rf "$W/metadata/$APP" && mkdir -p "$W/metadata/$APP"
cp -r "$ROOT/fastlane/metadata/android/en-US" "$W/metadata/$APP/en-US"
# fdroidserver reads repo_icon relative to the working directory and copies it to repo/icons/.
cp "$ROOT/fastlane/metadata/android/en-US/images/icon.png" "$W/icon.png"

cat > "$W/config.yml" <<CFG
repo_url: https://targettriangle.github.io/airplay-tv/fdroid/repo
repo_name: Mirror Receiver
repo_description: >-
  Releases of Mirror Receiver, an AirPlay receiver for Android TV and car head units,
  built from https://github.com/targettriangle/airplay-tv and signed by its developers.
repo_icon: icon.png
archive_older: 0
sdk_path: $ANDROID_HOME
repo_keyalias: fdroid
keystore: $FDROID_KEYSTORE
keystorepass: {env: FDROID_KEYSTORE_PASSWORD}
keypass: {env: FDROID_KEYSTORE_PASSWORD}
keydname: CN=Mirror Receiver F-Droid repository
CFG
chmod 600 "$W/config.yml"
trap 'rm -f "$W/config.yml"' EXIT

(cd "$W" && $FDROID update --use-date-from-apk)
rm -rf "$W/tmp" "$W/repo/status" "$W/srclibs" "$W/icon.png"
# Site root: no Jekyll processing, and a landing page pointing at the repository page.
touch "$SITE/.nojekyll"
cat > "$SITE/index.html" <<'HTML'
<!doctype html><meta charset="utf-8"><title>Mirror Receiver</title>
<meta http-equiv="refresh" content="0; url=fdroid/repo/index.html">
<a href="fdroid/repo/index.html">Mirror Receiver F-Droid repository</a>
HTML
echo "repository updated: $(ls "$W/repo"/*.apk | xargs -n1 basename | tr '\n' ' ')"
