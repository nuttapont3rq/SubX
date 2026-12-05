#!/usr/bin/env bash
# package_zip.sh — 把工程打成交付 ZIP，丢到手机 Download
#
# 用法:
#   bash scripts/package_zip.sh              # 源码包（不含大文件）
#   bash scripts/package_zip.sh --with-apk   # 附带已构建的 APK
#   bash scripts/package_zip.sh --with-deps  # 附带 aar + silero_vad（约 53 MB）
#
# 输出:
#   /storage/emulated/0/Download/SubX-SubTool/SubX-SubTitleTool-<ts>[-apk][-deps].zip
#   同名 .zip.md5
set -euo pipefail

WITH_APK=0
WITH_DEPS=0
for a in "$@"; do
  case "$a" in
    --with-apk)  WITH_APK=1 ;;
    --with-deps) WITH_DEPS=1 ;;
    *) echo "unknown option: $a" >&2; exit 2 ;;
  esac
done

cd "$(dirname "$0")/.."
PROJ="$(pwd)"
PROJ_NAME="$(basename "$PROJ")"
STAMP="$(date +%Y%m%d_%H%M%S)"

DST="/storage/emulated/0/Download/SubX-SubTool"
mkdir -p "$DST"

SUFFIX=""
[ "$WITH_APK"  -eq 1 ] && SUFFIX="${SUFFIX}-apk"
[ "$WITH_DEPS" -eq 1 ] && SUFFIX="${SUFFIX}-deps"
ZIP="$DST/${PROJ_NAME}-${STAMP}${SUFFIX}.zip"

STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT
OUT="$STAGE/$PROJ_NAME"
mkdir -p "$OUT/app" "$OUT/libs" "$OUT/gradle"

echo "==> staging -> $OUT"

# ---------- 1. 源码与配置（永远带上） ----------
# 注意：set -e 下 `[ -e x ] && cp ...` 在文件不存在时返回 1 会中断脚本，
# 所以这里统一用 if 结构，绝不依赖 && 链的返回码。
copy_if() {
  if [ -e "$1" ]; then
    cp -a "$1" "$2" 2>/dev/null || true
    return 0
  fi
  return 0
}

# app/src 必须落到 $OUT/app/ 下，否则会多出一份顶层 src/ 重复源码
copy_if "app/src"                "$OUT/app/"
copy_if "app/build.gradle.kts"   "$OUT/app/"
copy_if "app/proguard-rules.pro" "$OUT/app/"
copy_if "HANDOFF.md"             "$OUT/"
copy_if "progress.md"            "$OUT/"
copy_if "scripts"                "$OUT/"
copy_if "gradlew"                "$OUT/"
copy_if "gradlew.bat"            "$OUT/"
copy_if "gradle/wrapper"         "$OUT/gradle/"

cp -f build.gradle.kts    "$OUT/" 2>/dev/null || true
cp -f settings.gradle.kts "$OUT/" 2>/dev/null || true
cp -f gradle.properties   "$OUT/" 2>/dev/null || true
cp -f .gitignore          "$OUT/" 2>/dev/null || true

# 清掉打包时不该进 ZIP 的东西
find "$OUT" -type d -name build -prune -exec rm -rf {} + 2>/dev/null || true
find "$OUT" -type d -name .gradle -prune -exec rm -rf {} + 2>/dev/null || true
find "$OUT" -type d -name .idea -prune -exec rm -rf {} + 2>/dev/null || true
rm -f "$OUT/local.properties" 2>/dev/null || true

# ---------- 2. 可选：APK ----------
if [ "$WITH_APK" -eq 1 ]; then
  APK="app/build/outputs/apk/debug/app-debug.apk"
  if [ -f "$APK" ]; then
    mkdir -p "$OUT/apk"
    cp -f "$APK" "$OUT/apk/SubX-SubTitleTool-1.0.0-arm64-debug.apk"
    echo "    + apk ($(du -h "$APK" | cut -f1))"
  else
    echo "    ! APK 不存在，先跑 gradle :app:assembleDebug" >&2
  fi
fi

# ---------- 3. 可选：二进制依赖 ----------
if [ "$WITH_DEPS" -eq 1 ]; then
  mkdir -p "$OUT/libs" "$OUT/app/src/main/assets/models"
  if [ -f "libs/sherpa-onnx-2.0.3.aar" ]; then
    cp -f "libs/sherpa-onnx-2.0.3.aar" "$OUT/libs/" && echo "    + aar"
  fi
  if [ -f "app/src/main/assets/models/silero_vad.onnx" ]; then
    cp -f "app/src/main/assets/models/silero_vad.onnx" "$OUT/app/src/main/assets/models/" \
      && echo "    + silero_vad.onnx"
  fi
fi

# ---------- 4. 附一份 README ----------
cat > "$OUT/README_ZIP.md" <<EOF
# ${PROJ_NAME} — 交付包

打包时间：$STAMP
包含：源码 / gradle 配置 / 脚本 / HANDOFF.md
$( [ "$WITH_APK"  -eq 1 ] && echo "- 已附带 APK：\`apk/SubX-SubTitleTool-1.0.0-arm64-debug.apk\`" )
$( [ "$WITH_DEPS" -eq 1 ] && echo "- 已附带二进制依赖：\`libs/*.aar\` + \`assets/models/silero_vad.onnx\`" )

## 解压后怎么编

\`\`\`bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-arm64
export PATH=\\\$JAVA_HOME/bin:/opt/gradle/gradle-8.7/bin:\\\$PATH
bash scripts/fetch_deps.sh          # 若未附带依赖，用它拉 aar + silero_vad
gradle --no-daemon :app:assembleDebug
\`\`\`

## 注意（aarch64 宿主）
AGP 默认 aapt2 是 x86_64，ARM 机器上会 \`ENOEXEC\`。
已经在 \`gradle.properties\` 里配好：

\`\`\`
android.aapt2FromMavenOverride=/workspace/subx/deps/sdk-tools-aarch64/build-tools/aapt2
\`\`\`

换机器时记得改成该机器上 aarch64 aapt2 的实际路径。

详见 \`HANDOFF.md\`。
EOF

# ---------- 5. 压缩 ----------
echo "==> zipping -> $ZIP"
rm -f "$ZIP"
( cd "$STAGE" && zip -qr "$ZIP" "$PROJ_NAME" -x '*.DS_Store' )

# ---------- 6. 校验 ----------
md5sum "$ZIP" | awk '{print $1"  '"$(basename "$ZIP")"'"}' > "$ZIP.md5"

SIZE=$(du -h "$ZIP" | cut -f1)
COUNT=$(python3 - "$ZIP" <<'PY'
import sys, zipfile
print(len(zipfile.ZipFile(sys.argv[1]).namelist()))
PY
)

echo
echo "OK  $ZIP"
echo "    size=$SIZE  entries=$COUNT"
echo "    md5=$(cut -d' ' -f1 "$ZIP.md5")"
