#!/bin/sh
# ==============================================================================
# NX500 Reframe Minimal Companion Pack — SD Auto-Installer (MITNC-1.0)
#
# Installs ONLY:
#   - dropbear (SSH port 22)
#   - nx-remote-controller-daemon v2 (HTTP port 80: 20fps MJPEG, SSE, RAW thumb,
#     OSD mirror, remote control, custom shutter sound API)
#   - nx-hist (real-time live histogram overlay)
#   - nx-eshutter-sound (audible electronic shutter with custom sound override)
#
# Zero-conflict guarantees for NX500 Reframe:
#   - NEVER modifies /usr/bin/wlan.sh, connmand, net-config, mobileap-agent,
#     di-camera-app, st, /lib/modules/*, /lib/firmware/mrvl/*, or /usr/lib/nx500-gallery/.
#   - NEVER installs keyscan, mod_gui, lut.sh, filmlab, or telnetd.
#   - Aborts safely if full Metol (/opt/usr/nx-ks/keyscan or lut.sh) is present.
# ==============================================================================
set -u

CARD="/mnt/mmc"
SRC="$CARD/reframe-companion"
DST="/opt/usr/nx-ks"
LOG="$CARD/nx-ks/companion-install.log"

mkdir -p "$CARD/nx-ks" 2>/dev/null
log() {
    printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo 'boot')" "$*" >> "$LOG" 2>/dev/null
}

cleanup_triggers() {
    killall dfmsd 2>/dev/null
    rm -f "$CARD/info.tg" "$CARD/nx_cs.adj" "$CARD/install-companion.sh"
    sync; sync
}

log "=== Reframe Companion Pack install start ==="

# 1. Verify NX500 1.12
if ! grep -q '^NX500$' /etc/version.info 2>/dev/null || ! grep -q '^1\.12$' /etc/version.info 2>/dev/null; then
    log "ABORT: unsupported camera/firmware (requires NX500 1.12)"
    cleanup_triggers
    exit 1
fi

# 2. Verify payload directory on SD
if [ ! -d "$SRC" ] || [ ! -f "$SRC/companion-init.sh" ] || [ ! -f "$SRC/nx-rc/nx-remote-controller-daemon" ]; then
    log "ABORT: missing $SRC payload on SD card"
    cleanup_triggers
    exit 1
fi

# 3. Refuse to overwrite an existing full Metol installation
if [ -f "$DST/keyscan" ] || [ -f "$DST/lut.sh" ]; then
    log "ABORT: full Metol installation detected ($DST/keyscan or lut.sh); companion pack is unnecessary"
    cleanup_triggers
    exit 0
fi

# 4. Stop any running companion processes before updating files
killall -q nx-remote-controller-daemon 2>/dev/null
killall -q nx-hist 2>/dev/null
killall -q nx-eshutter-sound 2>/dev/null
sleep 1

# 5. Install /usr/sbin/bluetoothd boot hook once (preserving stock bluetoothd.orig)
if [ ! -x /usr/sbin/bluetoothd.orig ]; then
    if ! mount -o remount,rw / 2>>"$LOG"; then
        log "ERROR: failed to remount rootfs rw"
        cleanup_triggers
        exit 1
    fi
    if ! mv /usr/sbin/bluetoothd /usr/sbin/bluetoothd.orig 2>>"$LOG"; then
        mount -o remount,ro / 2>/dev/null
        log "ERROR: failed to backup /usr/sbin/bluetoothd"
        cleanup_triggers
        exit 1
    fi
    cat > /usr/sbin/bluetoothd.new << 'EOF'
#!/bin/sh
if [ -x /opt/usr/nx-ks/companion-init.sh ]; then
    /opt/usr/nx-ks/companion-init.sh >/dev/null 2>&1 </dev/null &
fi
exec /usr/sbin/bluetoothd.orig "$@"
EOF
    chmod 755 /usr/sbin/bluetoothd.new
    mv -f /usr/sbin/bluetoothd.new /usr/sbin/bluetoothd
    sync
    mount -o remount,ro / 2>/dev/null
    log "Installed /usr/sbin/bluetoothd wrapper (stock preserved at bluetoothd.orig)"
else
    log "Boot hook already present (/usr/sbin/bluetoothd.orig); performing incremental update"
fi

# 6. Copy companion payload to /opt/usr/nx-ks (write .tmp + chmod + mv to avoid ETXTBSY)
install_exec() {
    _src="$1"
    _dst="$2"
    cp -f "$_src" "${_dst}.tmp"
    chmod 755 "${_dst}.tmp"
    mv -f "${_dst}.tmp" "$_dst"
}

mkdir -p "$DST/dropbear" "$DST/nx-rc/web_root" 2>/dev/null
for s in companion-init.sh nx-rc.sh eshutter_sound.sh off_eshutter_sound.sh hist.sh off_hist.sh; do
    install_exec "$SRC/$s" "$DST/$s"
done
[ -f "$SRC/uninstall-companion.sh" ] && install_exec "$SRC/uninstall-companion.sh" "$DST/uninstall-companion.sh"

install_exec "$SRC/nx-rc/nx-remote-controller-daemon" "$DST/nx-rc/nx-remote-controller-daemon"
[ -f "$SRC/nx-hist" ]           && install_exec "$SRC/nx-hist"           "$DST/nx-hist"
[ -f "$SRC/nx-eshutter-sound" ] && install_exec "$SRC/nx-eshutter-sound" "$DST/nx-eshutter-sound"

for f in dropbear dropbearkey sftp-server; do
    [ -f "$SRC/dropbear/$f" ] && install_exec "$SRC/dropbear/$f" "$DST/dropbear/$f"
done
if [ -f "$SRC/dropbear/authorized_keys" ] && [ ! -f "$DST/dropbear/authorized_keys" ]; then
    cp -f "$SRC/dropbear/authorized_keys" "$DST/dropbear/authorized_keys"
fi

# Write Reframe Companion Pack fingerprint marker for v2 daemon /api/v1/caps
printf 'reframe-companion-v1.2.0\n' > "$DST/.reframe-companion"

log "Install completed successfully; cleaning SD triggers and rebooting"
cleanup_triggers
sync; sync; sync
reboot
