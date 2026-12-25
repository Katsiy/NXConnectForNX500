#!/bin/sh
# Minimal launcher for nx-remote-controller-daemon v2 (compatible with NxDaemonUpdater).
export APP_PATH="/opt/usr/nx-ks/nx-rc"
export DISPLAY="${DISPLAY:-:0}"

mkdir -p "$APP_PATH/web_root" 2>/dev/null
killall -q nx-remote-controller-daemon 2>/dev/null

if [ -x "$APP_PATH/nx-remote-controller-daemon" ]; then
    /usr/bin/setsid "$APP_PATH/nx-remote-controller-daemon" >/dev/null 2>&1 </dev/null &
fi
exit 0
