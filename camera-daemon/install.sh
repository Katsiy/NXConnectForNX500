#!/bin/sh
# Safe installer for nx-remote-controller-daemon v2 on Samsung NX500 / NX1 (over SSH 22).
# Automatically backs up the original v1 binary to .bak.v1 before replacing.
# Usage: ./install.sh <camera-ip> [path/to/nx-remote-controller-daemon-v2]
set -eu

IP="${1:-}"
BIN="${2:-./nx-remote-controller-daemon-v2}"
RC_DIR="/opt/usr/nx-ks/nx-rc"
RC_BIN="$RC_DIR/nx-remote-controller-daemon"
RC_BAK="$RC_BIN.bak.v1"
RC_TMP="$RC_BIN.v2.tmp"

if [ -z "$IP" ] || [ ! -f "$BIN" ]; then
    echo "Usage: $0 <camera-ip> [path/to/nx-remote-controller-daemon-v2]"
    exit 1
fi

echo "Checking camera $IP..."
ARCH=$(ssh -o ConnectTimeout=5 -o StrictHostKeyChecking=no "root@$IP" "uname -m")
if [ "$ARCH" != "armv7l" ]; then
    echo "Refusing to install: unexpected camera arch '$ARCH' (expected armv7l)"
    exit 1
fi

echo "Uploading $BIN to $IP:$RC_TMP..."
ssh -o ConnectTimeout=5 -o StrictHostKeyChecking=no "root@$IP" \
    "cat > '$RC_TMP' && chmod 755 '$RC_TMP' && sync" < "$BIN"

echo "Backing up original v1 (if not backed up) and activating v2..."
ssh -o ConnectTimeout=5 -o StrictHostKeyChecking=no "root@$IP" "
    if [ ! -f '$RC_BIN' ]; then echo 'Original daemon not found at $RC_BIN'; rm -f '$RC_TMP'; exit 1; fi
    if [ ! -f '$RC_BAK' ]; then cp -p '$RC_BIN' '$RC_BAK'; fi
    killall -q nx-remote-controller-daemon || true
    sleep 1
    mv -f '$RC_TMP' '$RC_BIN' && sync
    DISPLAY=:0 /opt/usr/nx-ks/nx-rc.sh >/dev/null 2>&1 </dev/null
    sleep 2
"

echo "Verifying /api/v1/caps..."
curl -fsS --max-time 5 "http://$IP/api/v1/caps"
echo ""
echo "Done! Original v1 backup is preserved at $RC_BAK"
