#!/usr/bin/env bash
# Dedicated, disposable CI emulator only. No user app data or signing credentials.
set -euo pipefail
adb devices -l
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
pkg=app.qingyi.dev
mkdir -p startup-evidence
trap 'adb logcat -b crash -d > startup-evidence/crash.txt; cat startup-evidence/crash.txt' EXIT
adb install -r app/build/outputs/apk/debug/app-debug.apk
for run in 1 2; do
  adb shell am start -S -W -n "$pkg/app.qingyi.MainActivity"
  sleep 3
  adb shell pidof "$pkg"
  adb shell uiautomator dump /sdcard/startup.xml
  adb pull /sdcard/startup.xml "startup-evidence/home-$run.xml"
  grep -Fq '开启无障碍服务' "startup-evidence/home-$run.xml"
  grep -Fq '选择一个应用' "startup-evidence/home-$run.xml"
  echo "Cold start $run: both home controls visible"
done
