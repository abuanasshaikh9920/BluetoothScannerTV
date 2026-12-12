#!/bin/bash
set -e

PROJ_DIR="$(cd "$(dirname "$0")" && pwd)"
JAVA_HOME="/data/user/0/com.agy/files/usr/lib/jvm/java-21-openjdk"
export PATH="$JAVA_HOME/bin:$PATH"
JAVAC="$JAVA_HOME/bin/javac"
KEYTOOL="$JAVA_HOME/bin/keytool"
ANDROID_JAR="/data/user/0/com.agy/files/android-sdk/platforms/android-35/android.jar"

AAPT2="aapt2"
D8="d8"
APKSIGNER="apksigner"

ROOT="$PROJ_DIR/app/src/main"
OUT="$PROJ_DIR/build"
rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/obj" "$OUT/dex"

echo "== aapt2 compile resources"
"$AAPT2" compile --dir "$ROOT/res" -o "$OUT/res.zip"

echo "== aapt2 link"
"$AAPT2" link \
  -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT/AndroidManifest.xml" \
  --java "$OUT/gen" \
  -R "$OUT/res.zip" \
  --min-sdk-version 21 \
  --target-sdk-version 34 \
  --version-code 9 \
  --version-name 1.8 \
  --auto-add-overlay

echo "== javac"
find "$ROOT/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
"$JAVAC" -source 8 -target 8 -nowarn -bootclasspath "$ANDROID_JAR" -classpath "$ANDROID_JAR" -d "$OUT/obj" @"$OUT/sources.txt" 2>&1 | grep -v 'bootstrap class path' || true
if [ ! -f "$OUT/obj/com/abuanas/btv/MainActivity.class" ]; then
  echo "JAVAC FAILED"
  exit 1
fi

echo "== d8"
find "$OUT/obj" -name '*.class' > "$OUT/classes.txt"
"$D8" --lib "$ANDROID_JAR" --min-api 21 --output "$OUT/dex" $(cat "$OUT/classes.txt")

echo "== package"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
( cd "$OUT/dex" && zip -q -j "$OUT/unsigned.apk" classes.dex )

echo "== zipalign (4-byte align uncompressed entries)"
python - "$OUT/unsigned.apk" "$OUT/aligned.apk" <<'PY'
import struct, sys, zipfile

src_path, dst_path = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(src_path, "r") as zin:
    # Rebuild APK preserving compression and 4-byte aligning stored entries (like resources.arsc).
    with zipfile.ZipFile(dst_path, "w") as zout:
        pos = 0
        for info in zin.infolist():
            data = zin.read(info.filename)
            zi = zipfile.ZipInfo(info.filename, date_time=info.date_time)
            zi.compress_type = info.compress_type
            zi.external_attr = info.external_attr
            zi.create_system = info.create_system
            if info.compress_type == zipfile.ZIP_STORED:
                # Local header is 30 + len(filename) + len(extra)
                fname_len = len(info.filename.encode("utf-8"))
                data_offset = pos + 30 + fname_len
                pad = (4 - (data_offset % 4)) % 4
                if pad:
                    zi.extra = b"\x00" * pad
            zout.writestr(zi, data)
            # Track exact current offset for next entry
            pos = zout.fp.tell()
PY

echo "== keystore"
KS="$PROJ_DIR/debug.keystore"
if [ ! -f "$KS" ]; then
  "$KEYTOOL" -genkeypair -v -keystore "$KS" -storepass android -keypass android \
    -alias btscanner -keyalg RSA -keysize 2048 -validity 10950 \
    -dname "CN=Bluetooth Scanner TV, OU=Dev, O=Abuanas, L=Mumbai, S=MH, C=IN" >/dev/null 2>&1
fi

echo "== sign"
"$APKSIGNER" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias btscanner --out "$PROJ_DIR/BluetoothScannerTV.apk" "$OUT/aligned.apk"

echo "== verify"
"$APKSIGNER" verify --print-certs "$PROJ_DIR/BluetoothScannerTV.apk" | head -5
ls -lh "$PROJ_DIR/BluetoothScannerTV.apk"
