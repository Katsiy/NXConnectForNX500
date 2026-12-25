#!/bin/sh
# Disable audible electronic shutter and restore mechanical shutter.
killall -q nx-eshutter-sound 2>/dev/null
rm -f /mnt/mmc/nx-ks/eshutter_sound.on 2>/dev/null
/usr/bin/st cap capdtm setusr ADJUSTSHUTTERTYPE 0x750000 >/dev/null 2>&1
exit 0
