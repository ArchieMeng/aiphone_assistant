#!/bin/bash
# Fetch the optional Qualcomm NPU runtime for the on-device backend:
#
#   1) libLiteRtDispatch_Qualcomm.so + libLiteRtCompilerPlugin_Qualcomm.so from
#      the official Google Maven artifact:
#        com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.5.0
#      This matches LiteRT 2.5.0 (bundled via litertlm-android 0.21.0) using the
#      versioned C ABI (LiteRtDispatchQueryInterface /
#      LiteRtCompilerPluginQueryInterface).
#   2) QNN/QAIRT runtime libraries + the signed Hexagon HTP skel, pulled from
#      the TARGET DEVICE itself (e.g. /odm/lib64/aiframe on OnePlus/SM8650).
#      These are Qualcomm proprietary files and are NOT redistributed by this
#      repo: they are copied from the owner's own device for their own ROM build.
#
# Note: LiteRT 2.5.0 expects a recent QAIRT/QNN runtime (2.50+ / 2.52+). Older
# device QNN bundles may fail NPU init and automatically fall back to GPU/CPU.
# Qualcomm also publishes official runtime AARs on Maven Central as
# com.qualcomm.qti:qnn-runtime.
#
# Usage:
#   tools/fetch-npu-libs.sh [--adb "adb -s SERIAL"] [--dispatch-only]
# Then:
#   $(call soong_config_set,aiphoneassistant,with_npu,true)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CACHE="$ROOT/.cache/litertlm"
LIBS="$ROOT/libs/litertlm/arm64-v8a"
ADB="${ADB:-adb}"
DISPATCH_ONLY=0

NPU_AAR_URL="https://dl.google.com/android/maven2/com/google/ai/edge/litert/litert-npu-runtime-qualcomm/2.5.0/litert-npu-runtime-qualcomm-2.5.0.aar"
NPU_AAR_SHA="f7901259ad8889111fbeb62dc3ed5157345139eef66221f89afb2607ef7acdc2"
DISPATCH_SO_SHA="fd9bf0a5f08ead80557e8a51f29381abdec750e3db49f18985354a0b5cde126e"
COMPILER_SO_SHA="bf201f63d202f0a162ea4e8526691b18b67f7e1b657cdb33215925bd2d5b5b98"

while [ "$#" -gt 0 ]; do
    case "$1" in
        --adb)
            shift
            ADB="${1:?--adb requires an argument}"
            ;;
        --dispatch-only)
            DISPATCH_ONLY=1
            ;;
        *)
            echo "Unknown option: $1" >&2
            exit 1
            ;;
    esac
    shift
done

command -v unzip >/dev/null || { echo "Missing unzip" >&2; exit 1; }
mkdir -p "$CACHE" "$LIBS"

echo "=== [1/2] Official LiteRT Qualcomm NPU runtime (2.5.0) ==="
AAR="$CACHE/litert-npu-runtime-qualcomm-2.5.0.aar"
if [ ! -f "$AAR" ] || ! echo "$NPU_AAR_SHA  $AAR" | sha256sum -c --quiet 2>/dev/null; then
    echo "Downloading $(basename "$AAR") from Google Maven"
    curl -fsSL -o "$AAR.tmp" "$NPU_AAR_URL"
    echo "$NPU_AAR_SHA  $AAR.tmp" | sha256sum -c --quiet || {
        echo "sha256 mismatch: $(basename "$AAR")" >&2; exit 1; }
    mv "$AAR.tmp" "$AAR"
fi

unzip -p "$AAR" jni/arm64-v8a/libLiteRtDispatch_Qualcomm.so > "$LIBS/libLiteRtDispatch_Qualcomm.so"
echo "$DISPATCH_SO_SHA  $LIBS/libLiteRtDispatch_Qualcomm.so" | sha256sum -c --quiet

unzip -p "$AAR" jni/arm64-v8a/libLiteRtCompilerPlugin_Qualcomm.so > "$LIBS/libLiteRtCompilerPlugin_Qualcomm.so"
echo "$COMPILER_SO_SHA  $LIBS/libLiteRtCompilerPlugin_Qualcomm.so" | sha256sum -c --quiet

echo "Extracted and verified:"
sha256sum "$LIBS/libLiteRtDispatch_Qualcomm.so" "$LIBS/libLiteRtCompilerPlugin_Qualcomm.so"

if [ "$DISPATCH_ONLY" = 1 ]; then
    echo "Dispatch-only mode complete (skipped adb pull of QNN runtime)."
    exit 0
fi

echo "=== [2/2] QNN/QAIRT runtime from the device ($($ADB shell getprop ro.product.device 2>/dev/null | tr -d '\\r')) ==="
# Prefer a matching QAIRT bundle on the device; fail loudly if absent.
QNN_SRC="${QNN_SRC:-/odm/lib64/aiframe}"
SKEL_SRC="${SKEL_SRC:-$QNN_SRC/cdsp/signed}"
for f in libQnnHtp.so libQnnSystem.so libQnnHtpV75Stub.so libQnnHtpPrepare.so; do
    $ADB pull "$QNN_SRC/$f" "$LIBS/$f" >/dev/null
done
$ADB pull "$SKEL_SRC/libQnnHtpV75Skel.so" "$LIBS/libQnnHtpV75Skel.so" >/dev/null

sha256sum "$LIBS"/*.so > "$LIBS/NPU-LIBS-CHECKSUMS.txt"
echo "--- QNN files copied (device QNN version: $($ADB shell strings "$QNN_SRC/libQnnHtp.so" 2>/dev/null | grep -m1 -E '^v[0-9]+\\.' || echo unknown)) ---"
cat "$LIBS/NPU-LIBS-CHECKSUMS.txt"

# Regenerate libs/litertlm/Android.bp with the NPU prebuilt modules.
echo "=== regenerating libs/litertlm/Android.bp ==="
bash "$ROOT/tools/fetch-litertlm.sh"
echo
echo "NPU libraries ready. Enable with:"
echo "  \$(call soong_config_set,aiphoneassistant,with_npu,true)"
echo "NOTE: LiteRT 2.5.0 expects matching QAIRT/QNN (2.50+ / 2.52+);"
echo "      model must be an NPU-compiled (or NPU-JIT) .litertlm, e.g."
echo "      gemma-4-E2B-it_NPU_Uncompiled.litertlm."
