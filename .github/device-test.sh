#!/bin/bash
set -x
# Настоящий Shizuku на эмуляторе: ставим и запускаем с правами shell
gh release download -R RikkaApps/Shizuku -p '*.apk' -D /tmp/shizuku
adb install -g /tmp/shizuku/*.apk
dir=$(adb shell pm path moe.shizuku.privileged.api | head -1 | sed 's/package://; s|/base.apk||' | tr -d '\r')
adb shell "$dir/lib/x86_64/libshizuku.so"
sleep 5
gradle :app:connectedDebugAndroidTest --no-daemon || { adb logcat -d -s ReplayTest SmartClicker TestRunner ShizukuServer ShizukuService AndroidRuntime; exit 1; }
