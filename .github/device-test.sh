#!/bin/bash
set -x
# Только для теста: разрешаем sendevent изображать палец на сенсоре эмулятора
adb root && adb wait-for-device
adb shell 'setenforce 0; chmod 666 /dev/input/event*'
adb unroot && adb wait-for-device
sleep 3
# Настоящий Shizuku на эмуляторе: ставим и запускаем с правами shell
# Сначала панель без Shizuku (обычная запись), затем всё вместе с ним
gradle :app:connectedDebugAndroidTest --no-daemon -Pandroid.testInstrumentationRunnerArguments.class=com.smartclicker.app.PanelTest \
  || { adb logcat -d -s ReplayTest SmartClicker TestRunner AndroidRuntime; exit 1; }
gh release download -R RikkaApps/Shizuku -p '*.apk' -D /tmp/shizuku
adb install -g /tmp/shizuku/*.apk
dir=$(adb shell pm path moe.shizuku.privileged.api | head -1 | sed 's/package://; s|/base.apk||' | tr -d '\r')
adb shell "$dir/lib/x86_64/libshizuku.so"
sleep 5
gradle :app:connectedDebugAndroidTest --no-daemon || { adb logcat -d -s ReplayTest SmartClicker TestRunner ShizukuServer ShizukuService AndroidRuntime; exit 1; }
