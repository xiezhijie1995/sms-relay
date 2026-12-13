#!/usr/bin/env bash
# 密信中转 App 构建脚本（aapt2 + javac + d8 + apksigner，不依赖 Gradle）
#
# 依赖：JDK 17、Android SDK（build-tools 34.0.0 + platforms/android-34）、python
# 路径全部用环境变量指定，不再写死本机目录：
#   BUILD_HOME       存放 jdk-17.0.21+9/ 和 sdk/ 的父目录（默认 $HOME/android-build）
#   ANDROID_SDK_ROOT 也可单独指定 SDK 目录
#   KS_FILE          签名库路径（默认 ./keystore.jks，不存在则自动生成）
#   KS_PASS          签名库口令（必填；也用于首次自动生成 keystore）
#   KS_ALIAS         签名别名（默认 k2aid）
set -e
cd "$(dirname "$0")"

BUILD_HOME="${BUILD_HOME:-$HOME/android-build}"
JAVA_HOME="${JAVA_HOME:-$BUILD_HOME/jdk-17.0.21+9}"
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"
SDK="${ANDROID_SDK_ROOT:-$BUILD_HOME/sdk}"
BT="$SDK/build-tools/34.0.0"
AJAR="$SDK/platforms/android-34/android.jar"
OUT=build

if [ ! -f "$AJAR" ]; then
  echo "找不到 android.jar：$AJAR"
  echo "请设置 BUILD_HOME 或 ANDROID_SDK_ROOT 指向已安装的 Android SDK（需 platforms;android-34 与 build-tools;34.0.0）"
  exit 1
fi

KS="${KS_FILE:-keystore.jks}"
KS_ALIAS="${KS_ALIAS:-k2aid}"
if [ -z "${KS_PASS:-}" ]; then
  echo "未设置 KS_PASS（签名库口令）。示例："
  echo "    KS_PASS='你的口令' bash build.sh"
  echo "首跑会自动生成 $KS；正式发布请自行备份该文件，丢失后无法覆盖安装更新。"
  exit 1
fi

PY="python"

"$PY" -c "import shutil,os; shutil.rmtree('build', True); [os.makedirs(p, exist_ok=True) for p in ['build/gen','build/classes','build/dex']]"

echo "[1/6] aapt2 compile"
"$BT/aapt2.exe" compile --dir res -o "$OUT/res.zip"

echo "[2/6] aapt2 link"
"$BT/aapt2.exe" link \
  -o "$OUT/base.apk" \
  -I "$AJAR" \
  --manifest AndroidManifest.xml \
  -R "$OUT/res.zip" \
  -A assets \
  --java "$OUT/gen" \
  --min-sdk-version 23 \
  --target-sdk-version 34 \
  --version-code 15 --version-name 1.9.0 \
  --auto-add-overlay

echo "[3/6] javac"
find src "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
if ! "$JAVA_HOME/bin/javac.exe" -encoding UTF-8 -source 8 -target 8 -nowarn \
  -bootclasspath "$AJAR" -classpath "$AJAR" \
  -d "$OUT/classes" @"$OUT/sources.txt" > "$OUT/javac.log" 2>&1; then
  echo "[javac 失败，停止构建]"
  cat "$OUT/javac.log"
  exit 1
fi

echo "[4/6] d8"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$BT/d8.bat" --lib "$AJAR" --min-api 23 --output "$OUT/dex" @"$OUT/classes.txt" >/dev/null

echo "[5/6] 打包 dex"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
"$PY" - "$OUT/unsigned.apk" "$OUT/dex/classes.dex" <<'EOF'
import sys, zipfile
apk, dex = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, "a", zipfile.ZIP_DEFLATED) as z:
    z.write(dex, "classes.dex")
print("classes.dex added")
EOF
"$BT/zipalign.exe" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[6/6] 签名"
if [ ! -f "$KS" ]; then
  "$JAVA_HOME/bin/keytool.exe" -genkeypair -keystore "$KS" -alias "$KS_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=SMS Relay, OU=Home, O=Demo, L=CN, C=CN" >/dev/null 2>&1
  echo "已生成签名库 $KS（请自行保管，勿提交到仓库）"
fi
"$BT/apksigner.bat" sign --ks "$KS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --v1-signing-enabled true --v2-signing-enabled true \
  --out sms-relay.apk "$OUT/aligned.apk"
"$BT/apksigner.bat" verify --print-certs sms-relay.apk | head -3

ls -lh sms-relay.apk
