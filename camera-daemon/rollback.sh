#!/bin/sh
# Roll back nx-remote-controller-daemon to the original backed-up v1 binary.
# Usage: ./rollback.sh <camera-ip>
set -eu

IP="${1:-}"
RC_BIN="/opt/usr/nx-ks/nx-rc/nx-remote-controller-daemon"
RC_BAK="$RC_BIN.bak.v1"

if [ -z "$IP" ]; then
    echo "Usage: $0 <camera-ip>"
    exit 1
fi

ssh -o ConnectTimeout=5 -o StrictHostKeyChecking=no "root@$IP" "
    if [ ! -f '$RC_BAK' ]; then echo 'No v1 backup found at $RC_BAK'; exit 1; fi
    killall -q nx-remote-controller-daemon || true
    sleep 1
    cp -pf '$RC_BAK' '$RC_BIN' && sync
    DISPLAY=:0 /opt/usr/nx-ks/nx-rc.sh >/dev/null 2>&1 </dev/null
    sleep 2
"
echo "Restored original v1 daemon on $IP."
