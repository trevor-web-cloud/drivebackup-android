#!/bin/bash
# Framework-only manual build (same route as tvtimer build_apk.sh):
# aapt2 -> javac -> d8 (standalone R8) -> zipalign -> apksigner (debug key).
set -e
TC=~/workspace/toolchain
SDK=$TC/android-sdk
BT=$SDK/build-tools/34.0.0
AJAR=$SDK/platforms/android-34/android.jar
export JAVA_HOME=$(echo $TC/jdk-21*)
export PATH=$JAVA_HOME/bin:$PATH
SRC=$HOME/workspace/drive-backup/app/src/main
VC=20
VN=1.11-r13-fix8
OUTAPK=$HOME/workspace/your_files/DriveBackup-v1-r13-fix8-r3.apk
OUT=$TC/out/drivebackup-work
rm -rf "$OUT"; mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex" "$(dirname "$OUTAPK")"
cp -r "$SRC" "$OUT/src"
sed -i 's|<manifest xmlns:android="http://schemas.android.com/apk/res/android">|<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.drivebackup.app">|' "$OUT/src/AndroidManifest.xml"
SRC="$OUT/src"
echo "[1/6] aapt2 compile"
"$BT/aapt2" compile --dir "$SRC/res" -o "$OUT/res.zip"
echo "[2/6] aapt2 link"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$AJAR" \
  --manifest "$SRC/AndroidManifest.xml" \
  --version-code "$VC" --version-name "$VN" \
  --min-sdk-version 30 --target-sdk-version 34 \
  --java "$OUT/gen" "$OUT/res.zip"
echo "[3/6] javac"
find "$SRC/java" "$OUT/gen" -name "*.java" > "$OUT/sources.txt"
if ! javac -source 8 -target 8 -encoding UTF-8 -bootclasspath "$AJAR" -cp "$AJAR" \
  -d "$OUT/classes" @"$OUT/sources.txt" > "$OUT/javac.log" 2>&1; then
  cat "$OUT/javac.log" | head -30; exit 1
fi
echo "[4/6] d8"
(cd "$OUT/classes" && "$JAVA_HOME/bin/jar" --create --file "$OUT/classes.jar" .)
"$JAVA_HOME/bin/java" -cp "$TC/r8.jar" com.android.tools.r8.D8 \
  --release --min-api 30 --lib "$AJAR" --output "$OUT/dex" "$OUT/classes.jar"
echo "[5/6] pack + zipalign"
cp "$OUT/unsigned.apk" "$OUT/app.apk"
python3 - "$OUT/app.apk" "$OUT/dex/classes.dex" <<'PY'
import sys, zipfile
apk, dex = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, "a", zipfile.ZIP_DEFLATED) as z:
    z.write(dex, "classes.dex")
print("classes.dex added")
PY
"$BT/zipalign" -f -p 4 "$OUT/app.apk" "$OUT/aligned.apk"
echo "[6/6] sign"
"$BT/apksigner" sign --ks "$TC/debug.keystore" --ks-pass pass:android \
  --key-pass pass:android --out "$OUTAPK" "$OUT/aligned.apk"
ls -la "$OUTAPK"
