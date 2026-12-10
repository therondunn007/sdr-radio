#!/bin/bash
# Manual Android build (no Gradle — the Gradle daemon cannot talk to its
# client on this memory-starved VM). Uses aapt2 + kotlinc + d8 + apksigner.
set -e
# Persistent JDK under $HOME — the apt JDK is wiped on every VM replacement.
if [ -d "$HOME/jdk-17.0.21.1+2" ]; then
  export JAVA_HOME="$HOME/jdk-17.0.21.1+2"
  export PATH="$JAVA_HOME/bin:$PATH"
fi
APP="$HOME/workspace/sdr-radio"
SDK="$HOME/android-sdk"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
KOTLINC="$HOME/kotlin/kotlinc/bin/kotlinc"
BUILD="$APP/build"

rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

echo "== aapt2 compile resources =="
"$BT/aapt2" compile --dir "$APP/app/src/main/res" -o "$BUILD/compiled.zip"

echo "== aapt2 link =="
"$BT/aapt2" link -o "$BUILD/app-unaligned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$APP/app/src/main/AndroidManifest.xml" \
  --java "$BUILD/gen" \
  --auto-add-overlay \
  "$BUILD/compiled.zip"

echo "== kotlinc =="
"$KOTLINC" -J-Xmx512m -cp "$ANDROID_JAR" -d "$BUILD/classes" \
  "$APP"/app/src/main/java/com/therondunn007/sdr/*.kt \
  "$BUILD"/gen/com/therondunn007/sdr/R.java

echo "== jar classes (d8 rejects raw dirs with .kotlin_module files) =="
(cd "$BUILD/classes" && jar --create --file "$BUILD/classes.jar" .)

echo "== d8 dex =="
java -Xmx512m -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
  --min-api 26 --lib "$ANDROID_JAR" --output "$BUILD/dex" \
  "$BUILD/classes.jar" "$HOME/kotlin/kotlinc/lib/kotlin-stdlib.jar"

echo "== add dex to apk =="
python3 - "$BUILD/app-unaligned.apk" "$BUILD/dex/classes.dex" <<'EOF'
import sys, zipfile
apk, dex = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
print("added classes.dex")
EOF

echo "== zipalign =="
"$BT/zipalign" -f 4 "$BUILD/app-unaligned.apk" "$BUILD/app-aligned.apk"

echo "== keystore =="
# STABLE keystore, kept OUTSIDE build/ (build/ is wiped every run).
# The old script generated a fresh key inside build/ on every build, so
# every version had a different signature and Android refused to update
# over the installed one. This key is used for every version from now on.
KEYSTORE="$APP/sdr-radio.keystore"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" -alias sdrradio \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass android -keypass android \
    -dname "CN=SDR Radio,O=Theron Dunn,C=US" >/dev/null 2>&1
fi

echo "== apksigner =="
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android \
  --ks-key-alias sdrradio --key-pass pass:android --out "$APP/sdr-radio.apk" "$BUILD/app-aligned.apk"

echo "== verify =="
"$BT/apksigner" verify "$APP/sdr-radio.apk" && echo "SIGNATURE OK"
"$BT/aapt2" dump badging "$APP/sdr-radio.apk" | head -8
ls -la "$APP/sdr-radio.apk"
