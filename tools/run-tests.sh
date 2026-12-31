#!/bin/bash
# Pure-JVM unit tests for AIPhoneAssistant (no JUnit, no Android runtime/emulator).
#
# Usage:
#   tools/run-tests.sh
#
# What it does:
#   1. Ensures the pinned jars are cached in .cache/ (download + sha256 check on
#      the first run; cached runs are offline). If a first fetch needs a proxy,
#      export https_proxy/http_proxy before running.
#        - .cache/android-35-hidden-api.jar (same pin/sha256 as tools/build-apk.sh)
#        - .cache/json-20240303.jar (Maven org.json:json:20240303, sha256 pinned)
#        - libs/shizuku/{api,provider}.jar (Shizuku 13.1.5, same pin as
#          tools/build-apk.sh; fetched via tools/fetch-shizuku.sh if missing)
#   2. Generates the app's R.java. With aapt2 (Android build-tools >= 35) the
#      real R is generated from res/ + AndroidManifest.xml; when aapt2 is not
#      available a compile-only R.java is derived from the R.* references in
#      src/ so the harness stays runnable with only a JDK. Tests never execute
#      resource code, so both paths are behavior-neutral for the tested logic.
#   2b. Compiles src/**/*.aidl with aidl (same contract as the APK build) so the
#      generated IPrivilegedWorker/CaptureResult classes are available to the
#      production compile. aidl is resolved from BUILD_TOOLS/ANDROID_HOME, an
#      enclosing AOSP tree's out/host/linux-x86/bin, or PATH.
#   3. Compiles every production source with javac (source/target 17) against
#      the hidden-API jar + org.json, then compiles tests/com against the
#      produced classes and a tiny test-only android.util.Log shim
#      (tests/support/).
#   4. Runs com.android.aiphoneassistant.TestHarness on a plain JVM: the
#      compile-only Android stub jar is NOT on the runtime classpath, so only
#      pure-JVM code (plus the no-op Log shim) executes. Each test prints
#      PASS/FAIL; the script exits non-zero on any failure.
#
# Environment overrides:
#   JAVAC        javac binary (default: $JAVA_HOME/bin/javac, else javac on PATH,
#                else auto-detected JDK 21/25/17 under /usr/lib/jvm)
#   JAVA         java binary (default: sibling of $JAVAC)
#   BUILD_TOOLS  dir containing aapt2/aidl (optional, same variable as build-apk.sh)
#   ANDROID_HOME / ANDROID_SDK_ROOT  used to locate aapt2 (optional)
#
# Outputs: out/tests/ (ignored by git)

set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CACHE="$ROOT/.cache"
OUT="$ROOT/out"
WORK="$OUT/tests"

# --- pinned inputs ---------------------------------------------------------
FRAMEWORK_URL="https://raw.githubusercontent.com/Reginer/aosp-android-jar/main/android-35/android.jar"
FRAMEWORK_SHA256="60be6880d7b2b526d654460d4ce6fa81bf23efaa28b02d901d0b63a01ccf4671"
ORG_JSON_URL="https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar"
ORG_JSON_SHA256="3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed"

FW="$CACHE/android-35-hidden-api.jar"
JSON_JAR="$CACHE/json-20240303.jar"

fetch() {  # fetch <url> <dest> <sha256>
    if [ ! -f "$2" ] || ! echo "$3  $2" | sha256sum -c --quiet 2>/dev/null; then
        command -v curl >/dev/null 2>&1 || {
            echo "Missing curl; cannot download $(basename "$2")" >&2
            exit 1
        }
        mkdir -p "$(dirname "$2")"
        echo "Downloading $(basename "$2")"
        curl -fsSL -o "$2" "$1"
        echo "$3  $2" | sha256sum -c --quiet || { echo "sha256 mismatch: $2" >&2; exit 1; }
    fi
}

# --- JDK selection ---------------------------------------------------------
javac_major() {  # javac_major <javac>: prints major version, or 0
    local v
    v="$("$1" -version 2>&1 || true)"
    v="$(echo "$v" | sed -E 's/^javac ([0-9]+).*/\1/')"
    case "$v" in
        ''|*[!0-9]*) echo 0 ;;
        *) echo "$v" ;;
    esac
}

if [ -n "${JAVAC:-}" ]; then
    JAVAC="$(command -v "$JAVAC" 2>/dev/null || echo "$JAVAC")"
    [ -x "$JAVAC" ] || { echo "JAVAC is not executable: $JAVAC" >&2; exit 1; }
    JAVAC_MAJOR="$(javac_major "$JAVAC")"
    [ "$JAVAC_MAJOR" -ge 17 ] || {
        echo "JAVAC must be JDK 17+ for -source/-target 17 (found: $("$JAVAC" -version 2>&1))" >&2
        exit 1
    }
else
    # Path javac is often JDK 8 on this machine; prefer JAVA_HOME, then PATH,
    # then explicit /usr/lib/jvm JDKs in 21 -> 25 -> 17 order, and finally any
    # other installed JDK, picking the first candidate that is >= 17.
    CANDIDATES=()
    [ -n "${JAVA_HOME:-}" ] && CANDIDATES+=("$JAVA_HOME/bin/javac")
    command -v javac >/dev/null 2>&1 && CANDIDATES+=("$(command -v javac)")
    for cand in \
        /usr/lib/jvm/java-21-openjdk/bin/javac \
        /usr/lib/jvm/java-21-openjdk-amd64/bin/javac \
        /usr/lib/jvm/java-25-openjdk/bin/javac \
        /usr/lib/jvm/java-25-openjdk-amd64/bin/javac \
        /usr/lib/jvm/java-17-openjdk/bin/javac \
        /usr/lib/jvm/java-17-openjdk-amd64/bin/javac; do
        CANDIDATES+=("$cand")
    done
    if [ -d /usr/lib/jvm ]; then
        while IFS= read -r cand; do
            CANDIDATES+=("$cand")
        done < <(ls -d /usr/lib/jvm/*/bin/javac 2>/dev/null | sort -Vr)
    fi
    JAVAC=""
    JAVAC_VERSION=""
    for cand in "${CANDIDATES[@]}"; do
        [ -x "$cand" ] || continue
        major="$(javac_major "$cand")"
        if [ "$major" -ge 17 ]; then
            JAVAC="$cand"
            JAVAC_MAJOR="$major"
            JAVAC_VERSION="$("$cand" -version 2>&1 || true)"
            break
        fi
    done
    [ -n "$JAVAC" ] || {
        echo "Missing javac 17+ (need JDK 21/25; set JAVAC or JAVA_HOME)" >&2
        exit 1
    }
fi

if [ -n "${JAVA:-}" ]; then
    JAVA="$(command -v "$JAVA" 2>/dev/null || echo "$JAVA")"
else
    sibling="$(dirname "$JAVAC")/java"
    if [ -x "$sibling" ]; then
        JAVA="$sibling"
    else
        JAVA="$(command -v java 2>/dev/null || true)"
    fi
fi
[ -n "${JAVA:-}" ] && [ -x "$JAVA" ] || {
    echo "Missing java runtime matching $JAVAC" >&2
    exit 1
}

# --- aapt2 discovery (optional) --------------------------------------------
AAPT2_CANDIDATES=()
add_sdk() {
    local sdk="$1" v
    [ -d "$sdk/build-tools" ] || return 0
    while IFS= read -r v; do
        [ -n "$v" ] && AAPT2_CANDIDATES+=("$sdk/build-tools/$v/aapt2")
    done < <(ls "$sdk/build-tools" 2>/dev/null | sort -Vr)
}
[ -n "${BUILD_TOOLS:-}" ] && AAPT2_CANDIDATES+=("$BUILD_TOOLS/aapt2")
[ -n "${ANDROID_HOME:-}" ] && add_sdk "$ANDROID_HOME"
[ -n "${ANDROID_SDK_ROOT:-}" ] && add_sdk "$ANDROID_SDK_ROOT"
[ -d "$HOME/Android/Sdk" ] && add_sdk "$HOME/Android/Sdk"
# This repo may live under a Lineage/AOSP tree's .dsh-logs/; its host tools
# already contain a modern aapt2 (build-tools >= 35).
d="$ROOT"
for _ in 1 2 3 4 5 6; do
    d="$(dirname "$d")"
    [ -x "$d/out/host/linux-x86/bin/aapt2" ] && AAPT2_CANDIDATES+=("$d/out/host/linux-x86/bin/aapt2")
done
if command -v aapt2 >/dev/null 2>&1; then
    AAPT2_CANDIDATES+=("$(command -v aapt2)")
fi

# --- aidl discovery (required: production sources include AIDL-generated classes) ---
AIDL_CANDIDATES=()
add_aidl_sdk() {
    local sdk="$1" v
    [ -d "$sdk/build-tools" ] || return 0
    while IFS= read -r v; do
        [ -n "$v" ] && AIDL_CANDIDATES+=("$sdk/build-tools/$v/aidl")
    done < <(ls "$sdk/build-tools" 2>/dev/null | sort -Vr)
}
[ -n "${BUILD_TOOLS:-}" ] && AIDL_CANDIDATES+=("$BUILD_TOOLS/aidl")
[ -n "${ANDROID_HOME:-}" ] && add_aidl_sdk "$ANDROID_HOME"
[ -n "${ANDROID_SDK_ROOT:-}" ] && add_aidl_sdk "$ANDROID_SDK_ROOT"
[ -d "$HOME/Android/Sdk" ] && add_aidl_sdk "$HOME/Android/Sdk"
d="$ROOT"
for _ in 1 2 3 4 5 6; do
    d="$(dirname "$d")"
    [ -x "$d/out/host/linux-x86/bin/aidl" ] && AIDL_CANDIDATES+=("$d/out/host/linux-x86/bin/aidl")
done
if command -v aidl >/dev/null 2>&1; then
    AIDL_CANDIDATES+=("$(command -v aidl)")
fi
AIDL=""
for cand in ${AIDL_CANDIDATES[@]+"${AIDL_CANDIDATES[@]}"}; do
    if [ -x "$cand" ]; then
        AIDL="$cand"
        break
    fi
done
[ -n "$AIDL" ] || {
    echo "Missing aidl compiler (set BUILD_TOOLS to platform build-tools or add aidl to PATH)" >&2
    exit 1
}

gen_r_aapt2() {
    local aapt2
    for aapt2 in ${AAPT2_CANDIDATES[@]+"${AAPT2_CANDIDATES[@]}"}; do
        [ -x "$aapt2" ] || continue
        rm -rf "$GEN"
        mkdir -p "$GEN"
        if "$aapt2" compile --dir "$ROOT/res" -o "$WORK/res.zip" >/dev/null 2>&1 \
            && "$aapt2" link -o "$WORK/res.apk" -I "$FW" \
                --manifest "$ROOT/AndroidManifest.xml" \
                --min-sdk-version 35 --target-sdk-version 35 \
                --version-code 35 --version-name 15 \
                --java "$GEN" "$WORK/res.zip" >/dev/null 2>&1; then
            echo "R.java: generated with $aapt2"
            return 0
        fi
    done
    return 1
}

gen_r_fallback() {
    command -v python3 >/dev/null 2>&1 || {
        echo "Need aapt2 (Android build-tools >= 35) or python3 to generate R.java" >&2
        return 1
    }
    rm -rf "$GEN"
    mkdir -p "$GEN/com/android/aiphoneassistant"
    python3 - "$GEN/com/android/aiphoneassistant/R.java" <<'PY'
import collections
import glob
import re
import sys

refs = collections.defaultdict(set)
for path in sorted(glob.glob("src/**/*.java", recursive=True)):
    with open(path, encoding="utf-8") as f:
        for m in re.finditer(r"\bR\.([A-Za-z_][A-Za-z0-9_]*)\.([A-Za-z_][A-Za-z0-9_]*)\b", f.read()):
            refs[m.group(1)].add(m.group(2))
if not refs:
    sys.exit("no R.* references found under src/")

with open(sys.argv[1], "w", encoding="utf-8") as out:
    out.write("// Auto-generated compile-only R for tools/run-tests.sh; never executed.\n")
    out.write("package com.android.aiphoneassistant;\n")
    out.write("public final class R {\n")
    n = 0x7f000000
    for typ in sorted(refs):
        out.write("  public static final class %s {\n" % typ)
        for name in sorted(refs[typ]):
            out.write("    public static final int %s = 0x%x;\n" % (name, n))
            n += 1
        out.write("  }\n")
    out.write("}\n")
PY
    echo "R.java: aapt2 unavailable; generated compile-only R from src/ references"
}

# --- build and run ---------------------------------------------------------
cd "$ROOT"

fetch "$FRAMEWORK_URL" "$FW" "$FRAMEWORK_SHA256"
fetch "$ORG_JSON_URL" "$JSON_JAR" "$ORG_JSON_SHA256"

# Shizuku API/provider jars are required to compile the Shizuku/Root backend
# classes in src/ (production sources reference rikka.shizuku.* and
# moe.shizuku.api.BinderContainer). Pure-JVM tests never load them.
SHIZUKU="$ROOT/libs/shizuku"
if [ ! -f "$SHIZUKU/api.jar" ] || [ ! -f "$SHIZUKU/provider.jar" ] \
        || [ ! -f "$SHIZUKU/Android.bp" ]; then
    "$ROOT/tools/fetch-shizuku.sh"
fi
SHIZUKU_CP="$SHIZUKU/api.jar:$SHIZUKU/provider.jar"

rm -rf "$WORK"
mkdir -p "$WORK/gen" "$WORK/gen-aidl" "$WORK/prod-classes" "$WORK/test-classes" "$WORK/shim-classes"
GEN="$WORK/gen"

if ! gen_r_aapt2; then
    gen_r_fallback
fi

echo "Compiling AIDL sources..."
find "$ROOT/src" -name '*.aidl' | sort > "$WORK/aidl-sources.txt"
mapfile -t AIDL_SOURCES < "$WORK/aidl-sources.txt"
if [ "${#AIDL_SOURCES[@]}" -gt 0 ]; then
    "$AIDL" --lang=java -I "$ROOT/src" -o "$WORK/gen-aidl" "${AIDL_SOURCES[@]}"
fi

echo "Compiling production sources..."
find "$ROOT/src" "$GEN" "$WORK/gen-aidl" -name '*.java' | sort > "$WORK/prod-sources.txt"
"$JAVAC" -source 17 -target 17 -Xlint:-options -nowarn -encoding UTF-8 \
    -classpath "$FW:$JSON_JAR:$SHIZUKU_CP" \
    -d "$WORK/prod-classes" @"$WORK/prod-sources.txt"

echo "Compiling tests..."
find "$ROOT/tests/com" -name '*.java' | sort > "$WORK/test-sources.txt"
"$JAVAC" -source 17 -target 17 -Xlint:-options -nowarn -encoding UTF-8 \
    -classpath "$WORK/prod-classes:$FW:$JSON_JAR:$SHIZUKU_CP" \
    -d "$WORK/test-classes" @"$WORK/test-sources.txt"

# Test-only Android runtime shim (android.util.Log); compiled standalone without
# the compile-only Android jar, and placed only on the JVM runtime classpath.
"$JAVAC" -source 17 -target 17 -Xlint:-options -nowarn -encoding UTF-8 \
    -d "$WORK/shim-classes" "$ROOT/tests/support/android/util/Log.java"

echo
echo "Running pure-JVM unit tests..."
"$JAVA" -cp "$WORK/test-classes:$WORK/prod-classes:$WORK/shim-classes:$JSON_JAR" \
    com.android.aiphoneassistant.TestHarness "$WORK/test-classes"
