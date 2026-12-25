#!/bin/sh
# ==============================================================================
# NX500 Reframe Minimal Companion Pack — Clean Uninstaller (MITNC-1.0)
# Can be triggered from SD card (copy uninstall/* to SD root) or run over SSH.
# ==============================================================================
set -u

CARD="/mnt/mmc"
DST="/opt/usr/nx-ks"
LOG="$CARD/nx-ks/companion-uninstall.log"

mkdir -p "$CARD/nx-ks" 2>/dev/null
log() {
    printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo 'boot')" "$*" >> "$LOG" 2>/dev/null
}

log "=== Reframe Companion Pack uninstall start ==="

# Safety check: refuse to wipe a full Metol install
if [ -f "$DST/keyscan" ] || [ -f "$DST/lut.sh" ]; then
    log "ABORT: full Metol installation detected; use Metol's own uninstaller instead"
    rm -f "$CARD/info.tg" "$CARD/nx_cs.adj" "$CARD/uninstall-companion.sh"
    sync
    exit 1
fi

killall -q nx-remote-controller-daemon 2>/dev/null
killall -q nx-hist 2>/dev/null
killall -q nx-eshutter-sound 2>/dev/null
sleep 1

# Restore stock /usr/sbin/bluetoothd BEFORE stopping dropbear (safe when run over SSH)
if [ -x /usr/sbin/bluetoothd.orig ]; then
    if mount -o remount,rw / 2>>"$LOG"; then
        mv -f /usr/sbin/bluetoothd.orig /usr/sbin/bluetoothd 2>>"$LOG"
        chmod 755 /usr/sbin/bluetoothd 2>/dev/null
        sync
        mount -o remount,ro / 2>/dev/null
        log "Restored stock /usr/sbin/bluetoothd"
    else
        log "ERROR: failed to remount rootfs rw"
    fi
fi

# Clean SD trigger files if run via SD card
killall dfmsd 2>/dev/null
rm -f "$CARD/info.tg" "$CARD/nx_cs.adj" "$CARD/uninstall-companion.sh"

# Remove companion files from internal storage (SD /mnt/mmc/DCIM and /mnt/mmc/nx-ks state untouched)
rm -rf "$DST"

log "Uninstall completed; stopping SSH and rebooting"
sync; sync; sync
if [ -x /usr/bin/setsid ]; then
    /usr/bin/setsid /bin/sh -c 'sleep 1; killall -q dropbear 2>/dev/null; sync; reboot' >/dev/null 2>&1 </dev/null &
else
    killall -q dropbear 2>/dev/null
    reboot
fi
