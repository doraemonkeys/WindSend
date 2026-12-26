#!/bin/bash

#shellcheck source=/dev/null
source ./env.sh
WINDSEND_RUST_SERVER_BIN_NAME="WindSend-S-Rust"
mkdir -p ./bin
chmod +x ./*.sh

# 检查环境变量是否已经设置
if [ -z "$WINDSEND_PROJECT_VERSION" ] && [ -t 0 ]; then
    read -rp "WINDSEND_PROJECT_VERSION:v" WINDSEND_PROJECT_VERSION
fi

# 若指定了版本号，则修改项目中的版本号
if [ -n "$WINDSEND_PROJECT_VERSION" ]; then
    echo "WINDSEND_PROJECT_VERSION: $WINDSEND_PROJECT_VERSION"
    export WINDSEND_PROJECT_VERSION
    ./version.sh || exit 1
fi

######################################################################################

# Build WindSend Rust for x86_64
WindSendRustBin_X86_64DirName="WindSend-macos-x64-S-Rust-$BUILD_TAG"
rustBinName="wind_send"
rustTarget="x86_64-apple-darwin"

cd "$WINDSEND_PROJECT_PATH" || exit
cd "$WINDSEND_RUST_PROJECT_PATH" || exit

if ! cargo build --target $rustTarget --verbose --release; then
    echo "Build x86_64 Failed!"
    exit 1
fi

mkdir -p ../bin/"$WindSendRustBin_X86_64DirName"
cp -r target/$rustTarget/release/$rustBinName ../bin/"$WindSendRustBin_X86_64DirName"
mv ../bin/"$WindSendRustBin_X86_64DirName"/$rustBinName ../bin/"$WindSendRustBin_X86_64DirName"/$WINDSEND_RUST_SERVER_BIN_NAME

cd "$WINDSEND_PROJECT_PATH" || exit
cp README.md ./bin/"$WindSendRustBin_X86_64DirName"
cp README-EN.md ./bin/"$WindSendRustBin_X86_64DirName"
cp "$WINDSEND_RUST_PROJECT_PATH/$SERVER_PROGRAM_ICON_NAME" ./bin/"$WindSendRustBin_X86_64DirName"
cd ./bin || exit
zip -r "$WindSendRustBin_X86_64DirName".zip.temp "$WindSendRustBin_X86_64DirName"

######################################################################################

# Build WindSend for aarch64
WindSendRustBin_DirName="WindSend-macos-arm64-S-Rust-$BUILD_TAG"
rustBinName="wind_send"
rustTarget="aarch64-apple-darwin"

cd "$WINDSEND_PROJECT_PATH" || exit
cd "$WINDSEND_RUST_PROJECT_PATH" || exit

if ! cargo build --target $rustTarget --verbose --release; then
    echo "Build aarch64 Failed!"
    exit 1
fi

mkdir -p ../bin/"$WindSendRustBin_DirName"
cp -r target/$rustTarget/release/$rustBinName ../bin/"$WindSendRustBin_DirName"
mv ../bin/"$WindSendRustBin_DirName"/$rustBinName ../bin/"$WindSendRustBin_DirName"/$WINDSEND_RUST_SERVER_BIN_NAME

cd "$WINDSEND_PROJECT_PATH" || exit
cp README.md ./bin/"$WindSendRustBin_DirName"
cp README-EN.md ./bin/"$WindSendRustBin_DirName"
cp "$WINDSEND_RUST_PROJECT_PATH/$SERVER_PROGRAM_ICON_NAME" ./bin/"$WindSendRustBin_DirName"
cd ./bin || exit
zip -r "$WindSendRustBin_DirName".zip.temp "$WindSendRustBin_DirName"

######################################################################################

# .dmg 打包逻辑

# The release workflow builds the checked-in version without an override.
# Cargo package IDs end in either #version or #name@version.
backToProjectRoot
rust_package_id=$(cargo pkgid --locked --manifest-path "$WINDSEND_RUST_PROJECT_PATH/Cargo.toml" -p wind_send) || exit 1
RUST_BUNDLE_VERSION="${rust_package_id##*[@#]}"
echo "Packaging macOS bundles for WindSend $RUST_BUNDLE_VERSION"

# macOS Spotlight (mds/mdworker) often grabs a freshly mounted volume, so a
# plain `hdiutil detach` intermittently fails with "Resource busy", leaving the
# image attached and breaking the next `hdiutil create`. Retry with -force.
detach_dmg() {
    local mount_point="$1"
    [ -e "${mount_point}" ] || return 0
    for attempt in 1 2 3 4 5; do
        if hdiutil detach "${mount_point}" -force; then
            return 0
        fi
        echo "detach ${mount_point} busy, retrying (${attempt}/5)..."
        sleep 3
    done
    return 1
}

package_dmg() {

    # Enter the bin directory
    cd "$WINDSEND_PROJECT_PATH" || exit
    cd "./bin" || exit

    ICONS_PATH="${WINDSEND_PROJECT_PATH}/app_icon/macos/AppIcon.icns"
    APP_NAME="WindSend"
    APP_BUNDLE="${APP_NAME}.app"
    rust_project_path="${WINDSEND_RUST_PROJECT_PATH#/./}"
    rust_bin_dir="$1"

    # for executable files
    mkdir -p "${APP_BUNDLE}/Contents/MacOS"
    # for resources like icons
    mkdir -p "${APP_BUNDLE}/Contents/Resources"

    cp "${rust_bin_dir}/${WINDSEND_RUST_SERVER_BIN_NAME}" "${APP_BUNDLE}/Contents/MacOS/"
    cp "$ICONS_PATH" "${APP_BUNDLE}/Contents/Resources/AppIcon.icns"
    cp "../$rust_project_path/$SERVER_PROGRAM_ICON_NAME" "${APP_BUNDLE}/Contents/Resources/icon-192.png"

    chmod +x "${APP_BUNDLE}/Contents/MacOS/${WINDSEND_RUST_SERVER_BIN_NAME}"

    cat <<EOF >"${APP_BUNDLE}/Contents/Info.plist"
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleExecutable</key>
    <string>${WINDSEND_RUST_SERVER_BIN_NAME}</string>
    <key>CFBundleIdentifier</key>
    <string>com.doraemon.windsend.rs</string>
    <key>CFBundleName</key>
    <string>${APP_NAME}</string>
    <key>CFBundleVersion</key>
    <string>${RUST_BUNDLE_VERSION}</string>
    <key>CFBundleShortVersionString</key>
    <string>${RUST_BUNDLE_VERSION}</string>
    <key>CFBundleIconFile</key>
    <string>AppIcon.icns</string>
    <key>LSUIElement</key>
    <true/>
    <key>com.apple.security.network.client</key>
    <true/>
    <key>com.apple.security.files.user-selected.read-write</key>
    <true/>
</dict>
</plist>
EOF

    # Per-arch unique temp image and mount point. Sharing one name across both
    # package_dmg calls let a lagging detach from the first round collide with
    # the second `hdiutil create`, surfacing as "create failed - Resource busy".
    RW_DMG="${rust_bin_dir}_temp.dmg"
    MOUNT_POINT="/Volumes/${rust_bin_dir}"

    # A previous (or first-arch) run can leave the image attached; force-detach
    # any stale mount and drop the temp image before recreating it.
    detach_dmg "${MOUNT_POINT}"
    rm -f "${RW_DMG}"

    hdiutil create -volname "${APP_NAME}" \
        -srcfolder "${APP_BUNDLE}" \
        -ov \
        -format UDRW \
        "${RW_DMG}" || exit 1

    hdiutil attach "${RW_DMG}" -mountpoint "${MOUNT_POINT}" || exit 1

    ln -s /Applications "${MOUNT_POINT}/Applications"

    detach_dmg "${MOUNT_POINT}" || exit 1
    hdiutil convert "${RW_DMG}" -format UDZO -o "${rust_bin_dir}.dmg" || exit 1
    rm -f "${RW_DMG}"
    rm -rf "${APP_BUNDLE}"

}

package_dmg "$WindSendRustBin_X86_64DirName"
package_dmg "$WindSendRustBin_DirName"

######################################################################################
# Press Enter to continue building WindSend Flutter for x86_64
if ! TheVariableIsTrue "$CI_RUNNING"; then
    read -rp "Press Enter to continue..."
fi

flutterX86_64DirName="WindSend-macos-x64-flutter-$BUILD_TAG"

# Build WindSend Flutter for x86_64
cd "$WINDSEND_PROJECT_PATH" || exit
cd "$WINDSEND_FLUTTER_PATH" || exit

if ! flutter build macos --release; then
    echo "Build Failed!"
    exit 0
fi

mkdir -p ../../bin/"$flutterX86_64DirName"
APP_BUNDLE=$(find build/macos/Build/Products/Release/ -maxdepth 1 -name "*.app")
# cp -r build/macos/Build/Products/Release/* ../../bin/"$flutterX86_64DirName"
cp -r "$APP_BUNDLE" ../../bin/"$flutterX86_64DirName"

cd "$WINDSEND_PROJECT_PATH" || exit
cp README.md ./bin/"$flutterX86_64DirName"
cp README-EN.md ./bin/"$flutterX86_64DirName"

cd ./bin || exit
zip -r "$flutterX86_64DirName".zip "$flutterX86_64DirName"
