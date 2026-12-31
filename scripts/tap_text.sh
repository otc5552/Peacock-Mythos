#!/bin/sh
# Tap the center of the first view on the emulator screen whose text contains $1.
# The gate's buttons move when a sign-in attempt changes the layout, so the test
# finds them by their words instead of by a pixel remembered from another run.
adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
adb shell cat /sdcard/ui.xml > /tmp/ui.xml 2>/dev/null || true
coords=$(tr '>' '\n' < /tmp/ui.xml | grep -F "$1" | head -1 \
  | sed -n 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]".*/\1 \2 \3 \4/p' \
  | awk '{print int(($1+$3)/2), int(($2+$4)/2)}')
echo "tap_text '$1' -> ${coords:-none}"
[ -n "$coords" ] || exit 0
adb shell input tap $coords
