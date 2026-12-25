#!/bin/sh
# ==============================================================================
# NX500 Reframe Minimal Companion Pack — Boot Initializer (MITNC-1.0)
# Invoked asynchronously by /usr/sbin/bluetoothd wrapper on boot.
# ==============================================================================
export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
export DISPLAY=":0"
export USER="root"
export LOGNAME="root"

DST="/opt/usr/nx-ks"
DB="$DST/dropbear"
LOG="/tmp/nx-companion.log"

# Single-instance guard
LOCK="/tmp/nx-companion-init.lock"
if [ -f "$LOCK" ]; then
    old_pid=$(cat "$LOCK" 2>/dev/null)
    if [ -n "$old_pid" ] && [ -d "/proc/$old_pid" ]; then
        exit 0
    fi
fi
echo $$ > "$LOCK"

# Wait if HEVC video recording is currently active
while /usr/bin/st pmu show 2>/dev/null | grep -q 'hevc.*ON'; do
    sleep 1
done

# 1. Start dropbear SSH server on port 22
if [ -f "$DB/dropbear" ]; then
    chmod 755 "$DB/dropbear" "$DB/dropbearkey" "$DB/sftp-server" 2>/dev/null
    if [ ! -f "$DB/dropbear_ed25519_host_key" ] && [ -x "$DB/dropbearkey" ]; then
        "$DB/dropbearkey" -t ed25519 -f "$DB/dropbear_ed25519_host_key" >/dev/null 2>&1
    fi
    if [ -f "$DB/authorized_keys" ]; then
        mkdir -p /root/.ssh 2>/dev/null
        cp -f "$DB/authorized_keys" /root/.ssh/authorized_keys 2>/dev/null
        chmod 700 /root/.ssh 2>/dev/null
        chmod 600 /root/.ssh/authorized_keys 2>/dev/null
    fi
    # Check if dropbear is already running without relying on BusyBox pidof or `ps w`
    dropbear_running() {
        for _c in /proc/[0-9]*/cmdline; do
            [ -r "$_c" ] || continue
            _arg0=$(tr '\000' '\n' < "$_c" 2>/dev/null | sed -n '1p')
            case "$_arg0" in
                */dropbear|dropbear) return 0 ;;
            esac
        done
        return 1
    }
    if ! dropbear_running; then
        DB_AUTH="-B"
        if [ -f "$DB/pubkey_only" ] && [ -s "$DB/authorized_keys" ]; then
            DB_AUTH="-s -g"
        fi
        # shellcheck disable=SC2086
        /usr/bin/setsid "$DB/dropbear" -F $DB_AUTH -p 22 \
            -r "$DB/dropbear_ed25519_host_key" >>/tmp/db.log 2>&1 </dev/null &
    fi
fi

# 2. Start nx-remote-controller-daemon v2 on port 80
if [ -x "$DST/nx-rc.sh" ]; then
    "$DST/nx-rc.sh" >>"$LOG" 2>&1 </dev/null
fi

# 3. Restore optional audible e-shutter if user enabled it
if [ -f /mnt/mmc/nx-ks/eshutter_sound.on ] && [ -x "$DST/eshutter_sound.sh" ]; then
    "$DST/eshutter_sound.sh" >>"$LOG" 2>&1 </dev/null
fi

# 4. Restore optional live histogram overlay if user enabled it
if [ -f /mnt/mmc/nx-ks/hist.on ] && [ -x "$DST/hist.sh" ]; then
    "$DST/hist.sh" >>"$LOG" 2>&1 </dev/null
fi

rm -f "$LOCK"
exit 0
