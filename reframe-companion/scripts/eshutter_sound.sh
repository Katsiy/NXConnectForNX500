#!/bin/sh
# Enable audible electronic shutter (reuses /mnt/mmc/nx-ks/shutter.{ogg,wav}).
/usr/bin/st cap capdtm setusr ADJUSTSHUTTERTYPE 0x750001 >/dev/null 2>&1
killall -q nx-eshutter-sound 2>/dev/null
mkdir -p /mnt/mmc/nx-ks 2>/dev/null
printf '1\n' > /mnt/mmc/nx-ks/eshutter_sound.on 2>/dev/null
nice -n 5 /opt/usr/nx-ks/nx-eshutter-sound >/dev/null 2>&1 </dev/null &
exit 0
