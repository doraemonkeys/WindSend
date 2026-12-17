# Android clipboard acceptance

Run from `android/` on an unlocked, disposable Android Studio emulator with no paired devices and host clipboard sharing disabled. These suites change the system clipboard. Shortcut tests also use a loopback TLS peer and leave synthetic history and files on the emulator.

```powershell
$serial = 'emulator-5554'
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
adb -s $serial install -r -g app/build/outputs/apk/debug/app-debug.apk
adb -s $serial install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
$runner = 'com.doraemon.windsend.test/androidx.test.runner.AndroidJUnitRunner'

# History selections, sync draft copy/cut, external recopy and manual sends
$sync = 'com.doraemon.windsend.sync'
adb -s $serial shell am instrument -w -e historySelection true -e draftSelection true -e class "$sync.HistorySelectionTest,$sync.SyncDraftSelectionTest,$sync.ClipboardCatchUpTest" $runner

# Run home and shortcut tests separately on API 33+ because revocation can kill the test process.
$shortcut = 'com.doraemon.windsend.shortcut'
$classes = "$shortcut.ClipboardFastPathTest,$shortcut.ShortcutTransferTest"
$permission = 'android.permission.POST_NOTIFICATIONS'
adb -s $serial shell pm revoke com.doraemon.windsend $permission
adb -s $serial shell am instrument -w -e shortcutTransfers true -e notificationsEnabled false -e class $classes $runner
adb -s $serial shell pm grant com.doraemon.windsend $permission
adb -s $serial shell am instrument -w -e shortcutTransfers true -e notificationsEnabled true -e class $classes $runner
```

Open and Share stop at the outgoing Android intent. Launcher pinning and third-party viewers are outside this suite.
