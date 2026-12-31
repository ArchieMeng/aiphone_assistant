#!/bin/bash
# AI Phone Assistant - standalone APK build (no AOSP/LineageOS tree needed).
#
# Builds a platform-signed AIPhoneAssistant.apk from this repo using only:
#   - JDK 17+ (JDK 25+ and build-tools >= 37 with WITH_LITERTLM=1: LiteRT-LM 0.21.0 ships Java 25 bytecode)
#   - Android SDK build-tools >= 35 (>= 37 for WITH_LITERTLM=1) (aapt2, d8, zipalign, apksigner)
#   - AIDL compiler (`aidl`, e.g. the platform build-tools; resolved from
#     BUILD_TOOLS or PATH) for the IPrivilegedWorker/CaptureResult contract
#   - a pinned framework jar WITH hidden APIs (downloaded, sha256-checked)
#   - the public AOSP *test* platform key (downloaded, sha256-checked)
#   - the pinned Shizuku 13.1.5 API/provider jars (tools/fetch-shizuku.sh,
#     sha256-checked; required by ShizukuBackend / RootBackend / ShizukuProvider)
#   - optionally, the LiteRT-LM on-device LLM runtime + Kotlin/gson jars
#     (WITH_LITERTLM=1; tools/fetch-litertlm.sh, sha256-checked)
#
# Usage:
#   tools/build-apk.sh                    # system variant -> out/AIPhoneAssistant.apk (+ .sha256)
#   BUILD_MODE=standalone tools/build-apk.sh
#                                         # normal-app variant (no sharedUserId)
#                                         #   -> out/AIPhoneAssistant-standalone.apk (+ .sha256)
#   WITH_LITERTLM=1 tools/build-apk.sh    # + on-device LLM backend (~+22 MB)
#
# Environment (all optional):
#   BUILD_TOOLS   dir with aapt2/d8/zipalign/apksigner (default: newest
#                 $ANDROID_HOME/build-tools/*, else tools found on PATH)
#   JAVAC         javac binary (default: javac on PATH)
#   VERSION_CODE  default 35        VERSION_NAME  default 15
#   BUILD_MODE    "system" (default) or "standalone". Standalone strips
#                 android:sharedUserId="android.uid.system" from the manifest so
#                 the APK installs as a normal app (Shizuku/Root transports) and
#                 writes out/AIPhoneAssistant-standalone.apk.
#   STANDALONE_VERSION_SUFFIX  appended to VERSION_NAME in standalone mode
#                 (default "-standalone"; set empty to keep VERSION_NAME as-is)
#   WITH_LITERTLM 1 = include the on-device LLM backend (src-litertlm/ +
#                 LiteRT-LM runtime); default 0 = remote API only
#
# IMPORTANT: the APK is signed with the public AOSP test platform key, so it
# only installs/updates over builds signed with that key (the default for
# self-built LineageOS, NOT for official LineageOS builds). It is also not
# sufficient on its own: the privileged install (priv-app placement,
# privapp-permissions XML, SELinux policy) comes from the WD40 integration.
# The standalone variant keeps the same package name and signing key but is a
# normal app: it must use Shizuku or Root for privileged operations.

set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CACHE="$ROOT/.cache"
OUT="$ROOT/out"
WORK="$OUT/work"

# --- pinned inputs ---------------------------------------------------------
FRAMEWORK_URL="https://raw.githubusercontent.com/Reginer/aosp-android-jar/main/android-35/android.jar"
FRAMEWORK_SHA256="60be6880d7b2b526d654460d4ce6fa81bf23efaa28b02d901d0b63a01ccf4671"
KEY_BASE="https://raw.githubusercontent.com/aosp-mirror/platform_build/android-15.0.0_r1/target/product/security"
PK8_SHA256="1ad8ef556870edb70f69a9d3c112544c07de5162ba440d84d33f8bb0c5962875"
PEM_SHA256="9837de028f460c35cc8d3fa45f14eecce30f6fbfe4b93d399aef1acb80c20d14"

VERSION_CODE="${VERSION_CODE:-35}"
VERSION_NAME="${VERSION_NAME:-15}"
STANDALONE_VERSION_SUFFIX="${STANDALONE_VERSION_SUFFIX--standalone}"
JAVAC_EXPLICIT="${JAVAC+1}"
JAVAC="${JAVAC:-javac}"
WITH_LITERTLM="${WITH_LITERTLM:-0}"
BUILD_MODE="${BUILD_MODE:-system}"

case "$BUILD_MODE" in
    system|standalone) ;;
    *) echo "Invalid BUILD_MODE: $BUILD_MODE (expected system or standalone)" >&2; exit 1 ;;
esac
if [ "$BUILD_MODE" = standalone ]; then
    VERSION_NAME="${VERSION_NAME}${STANDALONE_VERSION_SUFFIX}"
fi

# --- tool discovery --------------------------------------------------------
if [ -z "${BUILD_TOOLS:-}" ] && [ -n "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}" ]; then
    BUILD_TOOLS="$(ls -d "${ANDROID_HOME:-$ANDROID_SDK_ROOT}"/build-tools/* 2>/dev/null | sort -V | tail -1 || true)"
fi
tool() {  # tool <name>: from BUILD_TOOLS, else PATH
    if [ -n "${BUILD_TOOLS:-}" ] && [ -x "$BUILD_TOOLS/$1" ]; then echo "$BUILD_TOOLS/$1"
    elif command -v "$1" >/dev/null; then command -v "$1"
    else echo "Missing tool: $1 (set BUILD_TOOLS or ANDROID_HOME)" >&2; exit 1; fi
}
AAPT2="$(tool aapt2)"; AIDL="$(tool aidl)"; D8="$(tool d8)"; ZIPALIGN="$(tool zipalign)"; APKSIGNER="$(tool apksigner)"
command -v "$JAVAC" >/dev/null || { echo "Missing javac (JDK 17+)" >&2; exit 1; }
command -v zip >/dev/null || { echo "Missing zip" >&2; exit 1; }

fetch() {  # fetch <url> <dest> <sha256>
    if [ ! -f "$2" ] || ! echo "$3  $2" | sha256sum -c --quiet 2>/dev/null; then
        mkdir -p "$(dirname "$2")"
        echo "Downloading $(basename "$2")"
        curl -fsSL -o "$2" "$1"
        echo "$3  $2" | sha256sum -c --quiet || { echo "sha256 mismatch: $2" >&2; exit 1; }
    fi
}
FW="$CACHE/android-35-hidden-api.jar"
fetch "$FRAMEWORK_URL" "$FW" "$FRAMEWORK_SHA256"
fetch "$KEY_BASE/platform.pk8" "$CACHE/platform.pk8" "$PK8_SHA256"
fetch "$KEY_BASE/platform.x509.pem" "$CACHE/platform.x509.pem" "$PEM_SHA256"

# Shizuku API + provider jars (pinned 13.1.5). Fetched on first use; cached in
# libs/shizuku (gitignored), same pattern as the LiteRT-LM runtime below.
SHIZUKU="$ROOT/libs/shizuku"
if [ ! -f "$SHIZUKU/api.jar" ] || [ ! -f "$SHIZUKU/provider.jar" ] \
        || [ ! -f "$SHIZUKU/Android.bp" ]; then
    "$ROOT/tools/fetch-shizuku.sh"
fi
SHIZUKU_JARS=("$SHIZUKU/api.jar" "$SHIZUKU/provider.jar")

# Optional on-device LLM runtime (LiteRT-LM AAR + Kotlin/gson jars).
SRC_DIRS=(src)
LIB_JARS=()
LITERTLM="$ROOT/libs/litertlm"
if [ "$WITH_LITERTLM" = 1 ]; then
    JAVAC_MAJOR="$("$JAVAC" -version 2>&1 | sed -E 's/^javac ([0-9]+).*/\1/')"
    if [ "${JAVAC_MAJOR:-0}" -lt 25 ] 2>/dev/null && [ -z "$JAVAC_EXPLICIT" ]; then
        # Auto-fallback to an installed JDK 25+ when JAVAC was not set
        # explicitly. Hosts differ: some install java-25-openjdk without the
        # -amd64 suffix, others expose it only through JAVA_HOME. Prepending
        # the chosen JDK's bin to PATH also makes the d8/apksigner wrappers
        # (which call bare `java`) run on JDK 25.
        JDK25_CANDIDATES=()
        [ -n "${JAVA_HOME:-}" ] && JDK25_CANDIDATES+=("$JAVA_HOME/bin/javac")
        JDK25_CANDIDATES+=(
            /usr/lib/jvm/java-25-openjdk/bin/javac
            /usr/lib/jvm/java-25-openjdk-amd64/bin/javac
        )
        if [ -d /usr/lib/jvm ]; then
            while IFS= read -r cand; do
                JDK25_CANDIDATES+=("$cand")
            done < <(ls -d /usr/lib/jvm/java-2[5-9]*/bin/javac 2>/dev/null | sort -V || true)
        fi
        for cand in "${JDK25_CANDIDATES[@]}"; do
            [ -x "$cand" ] || continue
            major="$("$cand" -version 2>&1 | sed -E 's/^javac ([0-9]+).*/\1/')"
            if [ "${major:-0}" -ge 25 ] 2>/dev/null; then
                export JAVA_HOME="$(dirname "$(dirname "$cand")")"
                export PATH="$JAVA_HOME/bin:$PATH"
                JAVAC="$cand"
                JAVAC_MAJOR="$major"
                break
            fi
        done
    fi
    if [ "${JAVAC_MAJOR:-0}" -lt 25 ] 2>/dev/null; then
        echo "WITH_LITERTLM=1 needs JDK 25+ (LiteRT-LM 0.21.0 ships Java 25 bytecode, class version 69) and Android SDK build-tools >= 37; found: $("$JAVAC" -version 2>&1)" >&2
        exit 1
    fi
    "$ROOT/tools/fetch-litertlm.sh"
    SRC_DIRS+=(src-litertlm)
    LIB_JARS=(
        "$LITERTLM/litertlm-classes.jar"
        "$LITERTLM/gson.jar"
        "$LITERTLM/kotlin-stdlib.jar"
        "$LITERTLM/kotlin-reflect.jar"
        "$LITERTLM/kotlinx-coroutines-core-jvm.jar"
        "$LITERTLM/kotlinx-coroutines-android.jar"
    )
fi
CLASSPATH="$FW"
for jar in "${SHIZUKU_JARS[@]}"; do CLASSPATH="$CLASSPATH:$jar"; done
for jar in "${LIB_JARS[@]}"; do CLASSPATH="$CLASSPATH:$jar"; done

rm -rf "$WORK"; mkdir -p "$WORK"/{gen,gen-aidl,classes,dex,lib/arm64-v8a}
cd "$ROOT"

# 1. Resources: build the APK from the aapt2 link OUTPUT (see AGENTS.md; reusing
#    an old APK's resources.arsc silently misrenders strings).
#    With LiteRT-LM the JNI lib is mapped straight from the APK, so mark it
#    extractNativeLibs="false" (Soong does the same via use_embedded_native_libs).
#    With BUILD_MODE=standalone strip android:sharedUserId so the APK installs
#    as a normal app on any ROM (Shizuku/Root transports).
MANIFEST=AndroidManifest.xml
if [ "$WITH_LITERTLM" = 1 ] || [ "$BUILD_MODE" = standalone ]; then
    MANIFEST="$WORK/AndroidManifest.xml"
    if [ "$BUILD_MODE" = standalone ]; then
        sed -E 's/[[:space:]]+android:sharedUserId="[^"]*"//g' \
            AndroidManifest.xml > "$MANIFEST"
    else
        cp AndroidManifest.xml "$MANIFEST"
    fi
    if [ "$WITH_LITERTLM" = 1 ]; then
        sed -i 's|<application|<application android:extractNativeLibs="false"|' "$MANIFEST"
    fi
fi
if [ "$BUILD_MODE" = standalone ] && grep -q 'android:sharedUserId=' "$MANIFEST"; then
    echo "BUILD_MODE=standalone: failed to strip sharedUserId from manifest" >&2
    exit 1
fi
"$AAPT2" compile --dir res -o "$WORK/res.zip"
"$AAPT2" link -o "$WORK/full-res.apk" -I "$FW" \
    --manifest "$MANIFEST" \
    --min-sdk-version 35 --target-sdk-version 35 \
    --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
    --java "$WORK/gen" "$WORK/res.zip"

# 2. AIDL -> Java (IPrivilegedWorker / CaptureResult contract).
mapfile -t AIDL_SOURCES < <(find "$ROOT/src" -name '*.aidl' | sort)
if [ "${#AIDL_SOURCES[@]}" -gt 0 ]; then
    "$AIDL" --lang=java -I "$ROOT/src" -o "$WORK/gen-aidl" "${AIDL_SOURCES[@]}"
fi

# 3. Java -> classes (hidden APIs come from the pinned framework jar; AIDL
#    generated sources live under $WORK/gen-aidl).
find "${SRC_DIRS[@]}" "$WORK/gen" "$WORK/gen-aidl" -name '*.java' > "$WORK/sources.txt"
"$JAVAC" -source 17 -target 17 -Xlint:-options -nowarn -encoding UTF-8 \
    -classpath "$CLASSPATH" -d "$WORK/classes" @"$WORK/sources.txt"

# 4. Dex (app classes + any LiteRT-LM/Kotlin jars; d8 emits classes2.dex...
#    as needed - native multidex at min-api 34).
find "$WORK/classes" -name '*.class' > "$WORK/classlist.txt"
D8_INPUTS=("${SHIZUKU_JARS[@]}")
if [ "${#LIB_JARS[@]}" -gt 0 ]; then
    D8_INPUTS+=("${LIB_JARS[@]}")
fi
"$D8" --release --min-api 34 --lib "$FW" --output "$WORK/dex" \
    --map-diagnostics warning none \
    @"$WORK/classlist.txt" "${D8_INPUTS[@]}"

# 5. Assemble, align, sign. The JNI lib (if any) is stored uncompressed and
#    page-aligned (extractNativeLibs="false" in the manifest).
cp "$WORK/full-res.apk" "$WORK/final.apk"
zip -q -j "$WORK/final.apk" "$WORK"/dex/classes*.dex
if [ "$WITH_LITERTLM" = 1 ]; then
    for so in liblitertlm_jni.so libLiteRt.so libLiteRtClGlAccelerator.so; do
        cp "$LITERTLM/arm64-v8a/$so" "$WORK/lib/arm64-v8a/$so"
        (cd "$WORK" && zip -q -0 final.apk "lib/arm64-v8a/$so")
    done
fi
# -P 16: 16 KB page alignment (build-tools >= 35); older zipalign: 4 KB (-p).
if "$ZIPALIGN" 2>&1 | grep -q -- '-P <pagesize'; then ALIGN_SO=(-P 16); else ALIGN_SO=(-p); fi
"$ZIPALIGN" -f "${ALIGN_SO[@]}" 4 "$WORK/final.apk" "$WORK/final-aligned.apk"
OUT_APK="$OUT/AIPhoneAssistant.apk"
if [ "$BUILD_MODE" = standalone ]; then
    OUT_APK="$OUT/AIPhoneAssistant-standalone.apk"
fi
"$APKSIGNER" sign --key "$CACHE/platform.pk8" --cert "$CACHE/platform.x509.pem" \
    --out "$OUT_APK" "$WORK/final-aligned.apk"
"$APKSIGNER" verify --print-certs "$OUT_APK" | head -2
(cd "$OUT" && sha256sum "$(basename "$OUT_APK")" > "$(basename "$OUT_APK").sha256")
echo "Built $OUT_APK (mode: $BUILD_MODE, on-device LLM backend: $([ "$WITH_LITERTLM" = 1 ] && echo included || echo not included))"
