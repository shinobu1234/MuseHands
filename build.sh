#!/bin/bash
set -e
cd "$(dirname "$0")"
[ -f .env.local ] && . ./.env.local
if [ -z "${KEYSTORE_PASS:-}" ]; then
  echo "KEYSTORE_PASS is not set; refusing to build with a default key password" >&2
  exit 1
fi
TOOLS=$HOME/workspace/android-tools
export JAVA_HOME=$TOOLS/jdk-17.0.21.1+2
export PATH=$JAVA_HOME/bin:$PATH
BT=$TOOLS/sdk/build-tools/34.0.0
AJAR=$TOOLS/sdk/platforms/android-34/android.jar
rm -rf build && mkdir -p build/classes build/dex
$BT/aapt2 compile --dir res -o build/res.zip
$BT/aapt2 link -o build/unsigned.apk -I $AJAR --manifest AndroidManifest.xml \
  --min-sdk-version 26 --target-sdk-version 34 --version-code 68 --version-name 0.68 build/res.zip
find src -name '*.java' > build/sources.txt
javac -encoding UTF-8 --release 8 -cp $AJAR -d build/classes @build/sources.txt
$BT/d8 --lib $AJAR --output build/dex $(find build/classes -name '*.class')
mkdir -p build/assets
cp DEV_RULES.md GUIDE_EN.md REFERENCE_EN.md RULES_EN.md build/assets/
cd build && zip -q unsigned.apk -j dex/classes.dex && zip -q unsigned.apk assets/DEV_RULES.md assets/GUIDE_EN.md assets/REFERENCE_EN.md assets/RULES_EN.md && cd ..
$BT/zipalign -f 4 build/unsigned.apk build/aligned.apk
if [ ! -f keystore.jks ]; then
  echo "keystore.jks not found; refusing to create a new signing key" >&2
  echo "Restore your backed-up keystore.jks, or create one deliberately with keytool." >&2
  exit 1
fi
$BT/apksigner sign --ks keystore.jks --ks-pass "pass:$KEYSTORE_PASS" --key-pass "pass:$KEYSTORE_PASS" \
  --out musehands.apk build/aligned.apk
$BT/apksigner verify --verbose musehands.apk && echo BUILD_OK && ls -la musehands.apk
