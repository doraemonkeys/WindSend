#!/bin/bash
set -euo pipefail

#shellcheck source=/dev/null
source ./env.sh
mkdir -p ./bin
chmod +x ./*.sh

BUILD_TARGET="${ANDROID_BUILD_TARGET:-all}"
ALLOW_UNSIGNED_NATIVE=false
SIGN_NATIVE_WITH_DEBUG=false
SKIP_VERSION_PROMPT=false

usage() {
    cat <<'EOF'
Usage: ./build_android.sh [options]

Options:
  --all                 Build both Flutter and native Kotlin Android APKs (default)
  --native              Build only the native Kotlin Android Release APK
  --flutter             Build only the Flutter split-per-abi Release APKs
  --sign-with-debug     Sign native Release APK with the debug keystore (local testing only)
  --allow-unsigned      Allow unsigned native Release APK (local verification only)
  --no-version-prompt   Skip interactive version prompt and keep repository versions
  -h, --help            Show this help message
EOF
}

while [ $# -gt 0 ]; do
    case "$1" in
        --all) BUILD_TARGET="all" ;;
        --native) BUILD_TARGET="native" ;;
        --flutter) BUILD_TARGET="flutter" ;;
        --sign-with-debug) SIGN_NATIVE_WITH_DEBUG=true ;;
        --allow-unsigned) ALLOW_UNSIGNED_NATIVE=true ;;
        --no-version-prompt) SKIP_VERSION_PROMPT=true ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "Error: unknown argument '$1'" >&2
            usage >&2
            exit 1
            ;;
    esac
    shift
done

case "$BUILD_TARGET" in
    all|native|flutter) ;;
    *)
        echo "Error: invalid ANDROID_BUILD_TARGET '$BUILD_TARGET' (expected all, native, or flutter)." >&2
        exit 1
        ;;
esac

if [ "$ALLOW_UNSIGNED_NATIVE" = true ] && [ "$SIGN_NATIVE_WITH_DEBUG" = true ]; then
    echo "Error: --allow-unsigned and --sign-with-debug are mutually exclusive." >&2
    exit 1
fi

# Only prompt for version bump interactively; CI uses the committed version files.
if [ -z "${WINDSEND_PROJECT_VERSION:-}" ] && ! TheVariableIsTrue "${CI_RUNNING:-}" && [ "$SKIP_VERSION_PROMPT" = false ] && [ -t 0 ]; then
    read -rp "WINDSEND_PROJECT_VERSION:v" WINDSEND_PROJECT_VERSION
fi

if [ -n "${WINDSEND_PROJECT_VERSION:-}" ]; then
    echo "WINDSEND_PROJECT_VERSION: $WINDSEND_PROJECT_VERSION"
    export WINDSEND_PROJECT_VERSION
    ./version.sh
fi

normalize_keystore_env_path() {
    local var_name="$1"
    local raw="${!var_name:-}"
    if [ -z "$raw" ]; then
        return 0
    fi
    # Repo-root-relative keystore paths need normalization before Gradle runs inside android/app/.
    if [ -f "$WINDSEND_PROJECT_PATH/$raw" ] && [[ "$raw" != /* ]] && [[ ! "$raw" =~ ^[A-Za-z]:[/\\] ]]; then
        local resolved="$WINDSEND_PROJECT_PATH/$raw"
        if command -v cygpath >/dev/null 2>&1; then
            resolved="$(cygpath -m "$resolved")"
        fi
        printf -v "$var_name" '%s' "$resolved"
        export "${var_name?}"
    elif [ -f "$raw" ] && command -v cygpath >/dev/null 2>&1 && [[ "$raw" == /* ]]; then
        # Git Bash / MSYS2 POSIX paths (/e/...) are unreadable by native Windows JVM processes.
        local resolved
        resolved="$(cygpath -m "$raw")"
        printf -v "$var_name" '%s' "$resolved"
        export "${var_name?}"
    fi
}

build_flutter_apk() {
    echo "Building Flutter Android APKs..."

    if ! TheVariableIsTrue "${CI_RUNNING:-}" && [ -t 0 ]; then
        read -rp "Press Enter to build WindSend Flutter for Android..."
    fi

    local flutterAndroidName="WindSend-flutter"

    backToProjectRoot
    cd "$WINDSEND_FLUTTER_PATH"

    if ! flutter build apk --split-per-abi --release; then
        echo "Build Flutter APK Failed!" >&2
        exit 1
    fi

    echo "Build Flutter APK Success!"
    mv build/app/outputs/flutter-apk/app-arm64-v8a-release.apk ../../bin/"$flutterAndroidName"-arm64-v8a-release.apk
    mv build/app/outputs/flutter-apk/app-armeabi-v7a-release.apk ../../bin/"$flutterAndroidName"-armeabi-v7a-release.apk
    mv build/app/outputs/flutter-apk/app-x86_64-release.apk ../../bin/"$flutterAndroidName"-x86_64-release.apk
}

build_native_apk() {
    echo "Building Native Kotlin Android Release APK..."

    normalize_keystore_env_path WINDSEND_ANDROID_STORE_FILE
    normalize_keystore_env_path KEY_PATH

    local -a gradle_args=(":app:assembleRelease" "--stacktrace")
    if [ "$ALLOW_UNSIGNED_NATIVE" = true ]; then
        :
    elif [ "$SIGN_NATIVE_WITH_DEBUG" = true ]; then
        gradle_args+=("-Pwindsend.signReleaseWithDebug=true")
    else
        # Default release packaging must never silently emit an unsigned or debug-signed APK.
        gradle_args+=("-Pwindsend.requireReleaseSigning=true")
    fi

    backToProjectRoot
    cd "$WINDSEND_ANDROID_NATIVE_PATH"
    chmod +x ./gradlew

    # Clear prior release APKs so stale signed/unsigned artifacts cannot be picked up across modes.
    rm -f app/build/outputs/apk/release/app-release.apk app/build/outputs/apk/release/app-release-unsigned.apk

    if ! ./gradlew "${gradle_args[@]}"; then
        echo "Build Native Android APK Failed!" >&2
        exit 1
    fi

    local signed_apk="app/build/outputs/apk/release/app-release.apk"
    local unsigned_apk="app/build/outputs/apk/release/app-release-unsigned.apk"
    local mapping_file="app/build/outputs/mapping/release/mapping.txt"
    local native_name="WindSend-android-native"

    if [ -f "$signed_apk" ]; then
        cp "$signed_apk" "$WINDSEND_PROJECT_PATH/bin/${native_name}-release.apk"
        echo "Build Native Android APK Success: bin/${native_name}-release.apk"
    elif [ "$ALLOW_UNSIGNED_NATIVE" = true ] && [ -f "$unsigned_apk" ]; then
        cp "$unsigned_apk" "$WINDSEND_PROJECT_PATH/bin/${native_name}-release-unsigned.apk"
        echo "Build Native Android Unsigned APK Success: bin/${native_name}-release-unsigned.apk"
    else
        echo "Error: expected signed release APK at $signed_apk" >&2
        exit 1
    fi

    if [ -f "$mapping_file" ]; then
        cp "$mapping_file" "$WINDSEND_PROJECT_PATH/bin/${native_name}-release-mapping.txt"
    fi
}

case "$BUILD_TARGET" in
    flutter)
        build_flutter_apk
        ;;
    native)
        build_native_apk
        ;;
    all)
        build_flutter_apk
        build_native_apk
        ;;
esac
