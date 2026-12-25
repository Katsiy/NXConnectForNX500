#!/bin/sh
# Stop live histogram overlay (nx-hist).
killall -q nx-hist 2>/dev/null
rm -f /mnt/mmc/nx-ks/hist.on 2>/dev/null
exit 0
