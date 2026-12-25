#!/usr/bin/env bash
# Build DroidDeck.apk on Linux using a local Android SDK + JDK.
# Usage: ANDROID_SDK_ROOT=/path/to/sdk JAVA_HOME=/path/to/jdk ./build_apk.sh
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root_dir="$(cd "$script_dir/.." && pwd)"

sdk_root="${ANDROID_SDK_ROOT:-$root_dir/.android-sdk/sdk}"
build_tools="${BUILD_TOOLS_VERSION:-35.0.0}"
platform_jar="$sdk_root/platforms/android-34/android.jar"
bt="$sdk_root/build-tools/$build_tools"

if [[ -z "${JAVA_HOME:-}" ]]; then
  for jdk in "$root_dir"/.android-sdk/jdk-*; do
    [[ -d "$jdk" ]] && JAVA_HOME="$jdk" && break
  done
fi
export ANDROID_SDK_ROOT="$sdk_root"
export PATH="$JAVA_HOME/bin:$PATH"

aapt2="$bt/aapt2"
d8="$bt/d8"
zipalign="$bt/zipalign"
apksigner="$bt/apksigner"

for f in "$aapt2" "$d8" "$zipalign" "$apksigner" "$platform_jar"; do
  [[ -x "$f" || -f "$f" ]] || { echo "missing: $f" >&2; exit 1; }
done

build_dir="$script_dir/build"
rm -rf "$build_dir"
mkdir -p "$build_dir/res_compiled" "$build_dir/gen" "$build_dir/classes" "$build_dir/dex"

echo "[1/6] aapt2 compile"
"$aapt2" compile --dir "$script_dir/res" -o "$build_dir/res_compiled/res.zip"

echo "[2/6] aapt2 link"
"$aapt2" link -o "$build_dir/unsigned.apk" -I "$platform_jar" \
  --manifest "$script_dir/AndroidManifest.xml" --java "$build_dir/gen" \
  "$build_dir/res_compiled/res.zip"

echo "[3/6] javac"
mapfile -t java_files < <(find "$script_dir/src" "$build_dir/gen" -name '*.java')
"$JAVA_HOME/bin/javac" -source 11 -target 11 -encoding UTF-8 -classpath "$platform_jar" -d "$build_dir/classes" "${java_files[@]}"

echo "[4/6] d8"
(cd "$build_dir/classes" && "$JAVA_HOME/bin/jar" cf ../classes.jar .)
"$d8" --min-api 26 --lib "$platform_jar" --output "$build_dir/dex" "$build_dir/classes.jar"

echo "[5/6] package + zipalign"
(cd "$build_dir" && "$JAVA_HOME/bin/jar" uf unsigned.apk -C dex classes.dex)
"$zipalign" -f 4 "$build_dir/unsigned.apk" "$build_dir/aligned.apk"

echo "[6/6] sign"
keystore="$script_dir/debug.keystore"
if [[ ! -f "$keystore" ]]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -v -keystore "$keystore" -storepass android \
    -alias lx04deck -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=LX04Deck, O=LX04Deck, C=CN" >/dev/null
fi

mkdir -p "$root_dir/dist"
out_apk="$root_dir/dist/DroidDeck.apk"
"$apksigner" sign --ks "$keystore" --ks-pass pass:android --key-pass pass:android \
  --out "$out_apk" "$build_dir/aligned.apk"

echo "BUILD_APK_SUCCESS: $out_apk ($(du -h "$out_apk" | cut -f1))"
