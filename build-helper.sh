#!/bin/bash
# Dev helper: FOR DEVELOPMENT AND TESTING ONLY. Normal use does not need it.
# Same code, different package/port, so it can re-enable the main app's
# accessibility after an update on newer Android (which turns it off).
# It exists because development updates the app dozens of times a day.
# In normal use updates are rare, and turning accessibility on again by hand
# takes about 30 seconds. Installing it means a second app with full control
# of the phone stays resident.
set -e
cd "$(dirname "$0")"
rm -rf build-helper-src
mkdir -p build-helper-src
cp -r src res build-helper-src/
# the adaptive icon would win over the helper's own icon
rm -rf build-helper-src/res/mipmap-anydpi-v26 build-helper-src/res/mipmap-xxxhdpi/ic_launcher_*.png
cp res-helper/mipmap-xxxhdpi/ic_launcher.png build-helper-src/res/mipmap-xxxhdpi/ic_launcher.png
sed -e 's/package="com.shinobu.musehands"/package="com.shinobu.musehandshelper"/' \
    -e 's/android:authorities="com.shinobu.musehands.files"/android:authorities="com.shinobu.musehandshelper.files"/' \
    -e 's/android:label="MuseHands"/android:label="MuseHands Helper"/g' \
    -e 's/android:label="MuseHands通知"/android:label="MuseHands Helper通知"/' \
    -e 's/android:name="\./android:name="com.shinobu.musehands./g' \
    AndroidManifest.xml > build-helper-src/AndroidManifest.xml
# file provider authority is built from package name in code; check
sed -i "s/com.shinobu.musehands.files/com.shinobu.musehandshelper.files/" build-helper-src/src/com/shinobu/musehands/FileStore.java
sed -i 's/public static final int PORT = 8767;/public static final int PORT = 8768;/' \
  build-helper-src/src/com/shinobu/musehands/BridgeService.java
# build with same toolchain/keystore as build.sh
[ -f .env.local ] && . ./.env.local
if [ -z "${KEYSTORE_PASS:-}" ]; then echo "KEYSTORE_PASS not set; refusing to build" >&2; exit 1; fi
if [ ! -f keystore.jks ]; then echo "keystore.jks missing; refusing to create a new key" >&2; exit 1; fi
TOOLS=$HOME/workspace/android-tools
export JAVA_HOME=$TOOLS/jdk-17.0.21.1+2
export PATH=$JAVA_HOME/bin:$PATH
BT=$TOOLS/sdk/build-tools/34.0.0
AJAR=$TOOLS/sdk/platforms/android-34/android.jar
rm -rf build-helper && mkdir -p build-helper/classes build-helper/dex
$BT/aapt2 compile --dir build-helper-src/res -o build-helper/res.zip
$BT/aapt2 link -o build-helper/unsigned.apk -I $AJAR \
  --manifest build-helper-src/AndroidManifest.xml \
  --min-sdk-version 26 --target-sdk-version 34 --version-code 1 --version-name 0.1 \
  build-helper/res.zip
find build-helper-src/src -name '*.java' > build-helper/sources.txt
javac -encoding UTF-8 --release 8 -cp $AJAR -d build-helper/classes @build-helper/sources.txt
$BT/d8 --lib $AJAR --output build-helper/dex $(find build-helper/classes -name '*.class')
mkdir -p build-helper/assets
cp DEV_RULES.md GUIDE_EN.md REFERENCE_EN.md RULES_EN.md build-helper/assets/
cd build-helper && zip -q unsigned.apk -j dex/classes.dex && zip -q unsigned.apk assets/DEV_RULES.md assets/GUIDE_EN.md assets/REFERENCE_EN.md assets/RULES_EN.md && cd ..
$BT/zipalign -f 4 build-helper/unsigned.apk build-helper/aligned.apk
$BT/apksigner sign --ks keystore.jks --ks-pass "pass:$KEYSTORE_PASS" --key-pass "pass:$KEYSTORE_PASS" \
  --out musehands-helper.apk build-helper/aligned.apk
$BT/apksigner verify musehands-helper.apk && echo HELPER_BUILD_OK && ls -la musehands-helper.apk
