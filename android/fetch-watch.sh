#!/bin/bash
# What CMFX for Android installs without a store: the App Loader and the watch apps of the newest cmf-watch-sdk
# releases (the same ones the iOS build bundles: ios/fetch-loader.sh, ios/fetch-apps.sh), put in the APK's assets as
# app/src/main/assets/watch/{loader.wp2app,loader.json,apps.json,*.wp2app}. Their CMFX_LOADER, CMFX_APPS and
# *_REPO overrides work here too.
set -euo pipefail
cd "$(dirname "$0")"
bash ../ios/fetch-loader.sh
bash ../ios/fetch-apps.sh
out=app/src/main/assets/watch
rm -rf "$out"
mkdir -p "$out"
cp ../ios/App/Loader/loader.wp2app ../ios/App/Loader/loader.json "$out/"
cp ../ios/App/WatchApps/apps.json ../ios/App/WatchApps/*.wp2app "$out/"
ls "$out"
