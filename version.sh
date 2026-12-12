#!/bin/bash
set -euo pipefail

#shellcheck source=/dev/null
source ./env.sh

if [ -z "${WINDSEND_PROJECT_VERSION:-}" ]; then
    read -rp "WINDSEND_PROJECT_VERSION:v" WINDSEND_PROJECT_VERSION
fi

WINDSEND_PROJECT_VERSION="${WINDSEND_PROJECT_VERSION#v}"
if [ -z "$WINDSEND_PROJECT_VERSION" ]; then
    echo "Error: WINDSEND_PROJECT_VERSION must not be empty." >&2
    exit 1
fi

if ! [[ "$WINDSEND_PROJECT_VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?(\+[0-9A-Za-z.-]+)?$ ]]; then
    echo "Error: invalid SemVer '$WINDSEND_PROJECT_VERSION' (expected MAJOR.MINOR.PATCH[-prerelease])." >&2
    exit 1
fi

rewrite_with_awk() {
    local target="$1"
    local awk_program="$2"
    local tmp_file
    tmp_file="$(mktemp "${target}.tmp.XXXXXX")"
    if awk -v ver="$WINDSEND_PROJECT_VERSION" "$awk_program" "$target" >"$tmp_file"; then
        mv "$tmp_file" "$target"
    else
        rm -f "$tmp_file"
        echo "Error: failed to update version in $target" >&2
        exit 1
    fi
}

backToProjectRoot

# Update Cargo.toml package version (supports prerelease suffixes cleanly).
cargo_toml="${WINDSEND_RUST_PROJECT_PATH}/Cargo.toml"
rewrite_with_awk "$cargo_toml" '
    !done && /^version = "[0-9]+\.[0-9]+\.[0-9]+[^"]*"/ {
        print "version = \"" ver "\""
        done = 1
        next
    }
    { print }
    END { if (!done) exit 2 }
'

# Update Flutter pubspec.yaml version.
pubspec_yaml="${WINDSEND_FLUTTER_PATH}/pubspec.yaml"
rewrite_with_awk "$pubspec_yaml" '
    !done && /^version:[[:space:]]+/ {
        print "version: " ver
        done = 1
        next
    }
    { print }
    END { if (!done) exit 2 }
'

# Update native Android single source of truth (versionCode is derived from SemVer in Gradle).
android_version_props="${WINDSEND_ANDROID_NATIVE_PATH}/version.properties"
rewrite_with_awk "$android_version_props" '
    !done && /^versionName=/ {
        print "versionName=" ver
        done = 1
        next
    }
    { print }
    END { if (!done) exit 2 }
'

if grep -Eq '^[[:space:]]*versionCode=' "$android_version_props"; then
    echo "Warning: $android_version_props sets a manual versionCode override; verify it matches $WINDSEND_PROJECT_VERSION." >&2
fi
