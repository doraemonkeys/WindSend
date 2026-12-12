#!/bin/bash

WINDSEND_PROJECT_PATH=$(pwd)
export WINDSEND_PROJECT_PATH
function backToProjectRoot() {
    cd "$WINDSEND_PROJECT_PATH" || exit
}

TheVariableIsTrue() {
    local var="$1"
    local lowercase_var
    lowercase_var=$(echo "$var" | tr '[:upper:]' '[:lower:]')
    if [ "$lowercase_var" = "true" ]; then
        return 0
    else
        return 1
    fi
}

export WINDSEND_FLUTTER_PATH="./flutter/wind_send"
export WINDSEND_ANDROID_NATIVE_PATH="./android"
export WINDSEND_GO_PROJECT_PATH="./go"
export WINDSEND_RUST_PROJECT_PATH="./windSend-rs"
export SERVER_PROGRAM_ICON_NAME="icon-192.png"
# Drain all tag output in awk so `set -o pipefail` callers never hit SIGPIPE from `head -n 1`.
BUILD_TAG=$(git tag --sort=-creatordate 2>/dev/null | awk 'NR==1{first=$0} END{print (first != "" ? first : "unknown")}')
export BUILD_TAG
# export CI_RUNNING="true"
