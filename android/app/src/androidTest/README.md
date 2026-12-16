# Clipboard shortcut acceptance

Run from `android/` on an unlocked, disposable Android Studio emulator with no paired devices and host clipboard sharing disabled. The tests use a loopback TLS peer, change the system clipboard and leave synthetic history and files on the emulator. They require explicit opt-in.

```powershell
$serial = 'emulator-5554'
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
adb -s $serial install -r -g app/build/outputs/apk/debug/app-debug.apk
adb -s $serial install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s $serial shell am instrument -w -e shortcutTransfers true -e class com.doraemon.windsend.shortcut.ShortcutTransferTest com.doraemon.windsend.test/androidx.test.runner.AndroidJUnitRunner
```

Five tests exercise the fixed-device shortcut activity, text, PNG and binary file round trips, recovery after a newer copy, and background completion. Open and Share stop at the outgoing Android intent. Launcher pinning and third-party viewers are outside this suite.
