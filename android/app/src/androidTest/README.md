# Android clipboard acceptance

Run from `android/` on an unlocked, disposable Android Studio emulator with no paired devices and host clipboard sharing disabled. These suites change the system clipboard. Shortcut tests also use a loopback TLS peer and leave synthetic history and files on the emulator.

```powershell
$serial = 'emulator-5554'
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
adb -s $serial install -r -g app/build/outputs/apk/debug/app-debug.apk
adb -s $serial install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
$runner = 'com.doraemon.windsend.test/androidx.test.runner.AndroidJUnitRunner'

# On API 33+, test denied notifications in a separate process because revocation can kill instrumentation.
$permission = 'android.permission.POST_NOTIFICATIONS'
adb -s $serial shell pm revoke com.doraemon.windsend $permission
adb -s $serial shell am instrument -w -e shortcutTransfers true -e notificationsEnabled false -e package com.doraemon.windsend.shortcut $runner
adb -s $serial shell pm grant com.doraemon.windsend $permission

# Full suite including history dialogs, notification replacement and native text selection.
adb -s $serial shell am instrument -w -e historyDialogs true -e historySelection true -e draftSelection true -e shortcutTransfers true -e notificationsEnabled true $runner
```

Open and Share stop at the outgoing Android intent. Launcher pinning and third-party viewers are outside this suite.
