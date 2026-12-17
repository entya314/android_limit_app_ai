#!/usr/bin/env bash
# エミュレータ専用。実行コードも権限も持たない新規アプリを作ります。
set -eu
cd "$(dirname "$0")/.."
out=app/build/fixture
mkdir -p "$out"
cat > "$out/AndroidManifest.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="io.github.focusdpc.fixture">
    <uses-sdk android:minSdkVersion="29" android:targetSdkVersion="36"/>
    <application android:hasCode="false" android:testOnly="true" android:label="FocusDPC Fixture"/>
</manifest>
XML
tools="$ANDROID_HOME/build-tools/36.0.0"
"$tools/aapt2" link -I "$ANDROID_HOME/platforms/android-36/android.jar" --manifest "$out/AndroidManifest.xml" -o "$out/unsigned.apk"
"$tools/apksigner" sign --v4-signing-enabled false --ks "${ANDROID_USER_HOME:-$HOME/.android}/debug.keystore" --ks-pass pass:android --out "$out/fixture.apk" "$out/unsigned.apk"
