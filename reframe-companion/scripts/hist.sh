#!/bin/sh
# Start live histogram overlay (nx-hist).
killall -q nx-hist 2>/dev/null
mkdir -p /mnt/mmc/nx-ks 2>/dev/null
printf '1\n' > /mnt/mmc/nx-ks/hist.on 2>/dev/null
DISPLAY=:0 nice -n 5 /opt/usr/nx-ks/nx-hist --pos-file=/mnt/mmc/nx-ks/hist.pos >/dev/null 2>&1 </dev/null &
exit 0
