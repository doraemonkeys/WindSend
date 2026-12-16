# Android clipboard acceptance

Run from `android/` on an unlocked, disposable Android Studio emulator with no paired devices and host clipboard sharing disabled. These suites change the system clipboard. Shortcut tests also use a loopback TLS peer and leave synthetic history and files on the emulator.

```powershell
$serial = 'emulator-5554'
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
adb -s $serial install -r -g app/build/outputs/apk/debug/app-debug.apk
adb -s $serial install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
$runner = 'com.doraemon.windsend.test/androidx.test.runner.AndroidJUnitRunner'

# History sheet gestures, automatic catch-up, identical external copies and manual sends
adb -s $serial shell am instrument -w -e historySelection true -e class com.doraemon.windsend.sync.HistorySelectionTest,com.doraemon.windsend.sync.ClipboardCatchUpTest $runner

# Fixed-device shortcuts, transfer round trips, copy recovery and background completion
adb -s $serial shell am instrument -w -e shortcutTransfers true -e class com.doraemon.windsend.shortcut.ShortcutTransferTest $runner
```

Open and Share stop at the outgoing Android intent. Launcher pinning and third-party viewers are outside this suite.
