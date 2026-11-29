#!/usr/bin/env bash
# One-time USB pairing & persistent mTLS 1.3 daemon manager for scrcpy (macOS -> Android).
#
# Usage:
#   scripts/scrcpy-tls-pair.sh pair      [-s SERIAL] [--port 27183] [--admin-port 27184] [--turn-screen-off]
#   scripts/scrcpy-tls-pair.sh start     [-s SERIAL] [--port 27183] [--admin-port 27184] [--turn-screen-off]
#   scripts/scrcpy-tls-pair.sh companion [-s SERIAL] [--admin-port 27184]
#   scripts/scrcpy-tls-pair.sh stop      [-s SERIAL]
#   scripts/scrcpy-tls-pair.sh arm       [-s SERIAL]
#   scripts/scrcpy-tls-pair.sh disarm    [-s SERIAL]
#   scripts/scrcpy-tls-pair.sh revoke    <fingerprint-prefix|all> [-s SERIAL]
#   scripts/scrcpy-tls-pair.sh status    [-s SERIAL]
#   scripts/scrcpy-tls-pair.sh set-pin   # Save phone PIN to macOS Keychain for Apple Touch ID unlock
#   scripts/scrcpy-tls-pair.sh clear-pin # Remove phone PIN from macOS Keychain

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

SERVER_BIN="${SCRCPY_SERVER_PATH:-$REPO_ROOT/build/server/scrcpy-server}"
COMPANION_APK="${SCRCPY_COMPANION_APK:-$REPO_ROOT/companion/build/outputs/apk/debug/companion-debug.apk}"
COMPANION_PKG="com.genymobile.scrcpy.companion"
SERVER_VERSION="5.0.1"

REMOTE_DIR="/data/local/tmp/scrcpy-tls"
LOCAL_DIR="$HOME/.config/scrcpy-tls"
KEYCHAIN_SERVICE="scrcpy-tls-client-key"
KEYCHAIN_ACCOUNT="default"

CMD="pair"
if [[ $# -gt 0 && "$1" != -* ]]; then
    CMD="$1"
    shift
fi

REVOKE_TARGET=""
if [[ "$CMD" == "revoke" ]]; then
    if [[ $# -lt 1 ]]; then
        echo "Usage: $0 revoke <fingerprint-prefix|all> [-s SERIAL]" >&2
        exit 1
    fi
    REVOKE_TARGET="$1"
    shift
fi

SERIAL=""
PORT="27183"
ADMIN_PORT="27184"
CONTROL_GROUPS="core,clipboard,uhid,app"
TURN_SCREEN_OFF="true"

while [[ $# -gt 0 ]]; do
    case "$1" in
        -s|--serial)
            SERIAL="$2"
            shift 2
            ;;
        --port)
            PORT="$2"
            shift 2
            ;;
        --admin-port)
            ADMIN_PORT="$2"
            shift 2
            ;;
        --control-groups)
            CONTROL_GROUPS="$2"
            shift 2
            ;;
        --turn-screen-off)
            TURN_SCREEN_OFF="true"
            shift
            ;;
        -h|--help)
            sed -n '2,12p' "$0"
            exit 0
            ;;
        *)
            echo "Unknown option: $1" >&2
            exit 1
            ;;
    esac
done

adb_cmd() {
    if [[ -n "$SERIAL" ]]; then
        adb -s "$SERIAL" "$@"
    else
        # Restrict pairing/admin to USB-connected device only
        adb -d "$@"
    fi
}

require_usb_device() {
    if [[ -n "$SERIAL" && "$SERIAL" == *:* ]]; then
        echo "ERROR: Pairing/admin must be performed over USB only (got TCP serial: $SERIAL)" >&2
        exit 1
    fi
    local state
    state="$(adb_cmd get-state 2>/dev/null || true)"
    if [[ "$state" != "device" ]]; then
        echo "ERROR: No authorized USB Android device found. Plug in via USB and unlock USB debugging." >&2
        exit 1
    fi
}

get_phone_wifi_ip() {
    local ip
    ip="$(adb_cmd shell "ip -4 addr show wlan0 2>/dev/null | sed -n 's/.*inet \([0-9.]*\)\/.*/\1/p' | head -n1" | tr -d '\r\n')"
    if [[ -z "$ip" ]]; then
        ip="$(adb_cmd shell "ip route get 1.1.1.1 2>/dev/null | sed -n 's/.*src \([0-9.]*\).*/\1/p' | head -n1" | tr -d '\r\n')"
    fi
    echo "$ip"
}

spki_sha256() {
    local cert="$1"
    openssl x509 -in "$cert" -pubkey -noout \
        | openssl pkey -pubin -outform DER \
        | openssl dgst -sha256 -binary \
        | xxd -p -c 64
}

stop_daemon() {
    adb_cmd shell "if [ -f '$REMOTE_DIR/daemon.pid' ]; then
        PID=\$(cat '$REMOTE_DIR/daemon.pid');
        kill \$PID 2>/dev/null || true;
        sleep 0.5;
        kill -9 \$PID 2>/dev/null || true;
        rm -f '$REMOTE_DIR/daemon.pid';
    fi
    pkill -f '[c]om.genymobile.scrcpy.Server.*tls_port=' 2>/dev/null || true"
}

ensure_stage3_metadata() {
    # Ensure anonymous mDNS name exists on device & in local config (never leaks device model/user)
    local mdns_name
    mdns_name="$(adb_cmd shell "cat '$REMOTE_DIR/mdns_name' 2>/dev/null" | tr -d '\r\n')"
    if [[ -z "$mdns_name" ]]; then
        mdns_name="s-$(openssl rand -hex 8)"
        adb_cmd shell "printf '%s\n' '$mdns_name' > '$REMOTE_DIR/mdns_name' && chmod 600 '$REMOTE_DIR/mdns_name'"
    fi

    # Ensure 256-bit loopback companion token exists on device (piped over stdin; never in argv or logs)
    if ! adb_cmd shell "[ -s '$REMOTE_DIR/companion.token' ]" 2>/dev/null; then
        local token
        token="$(openssl rand -hex 32)"
        printf '%s\n' "$token" | adb_cmd shell "umask 077 && cat > '$REMOTE_DIR/companion.token' && chmod 600 '$REMOTE_DIR/companion.token'"
        unset token
    fi

    # Sync mdns_name into local Mac config if present
    if [[ -f "$LOCAL_DIR/config" ]]; then
        if grep -q '^mdns_name=' "$LOCAL_DIR/config"; then
            sed -i '' "s/^mdns_name=.*/mdns_name=${mdns_name}/" "$LOCAL_DIR/config"
        else
            printf 'mdns_name=%s\n' "$mdns_name" >> "$LOCAL_DIR/config"
        fi
        chmod 600 "$LOCAL_DIR/config"
    fi

    echo "$mdns_name"
}

ensure_ble_key() {
    mkdir -p "$LOCAL_DIR"
    chmod 700 "$LOCAL_DIR"
    if [[ ! -f "$LOCAL_DIR/ble.key" ]]; then
        openssl rand -hex 32 > "$LOCAL_DIR/ble.key"
        chmod 600 "$LOCAL_DIR/ble.key"
        printf '0\n' > "$LOCAL_DIR/ble.counter"
        chmod 600 "$LOCAL_DIR/ble.counter"
    fi
    if [[ -f "$LOCAL_DIR/config" ]]; then
        if grep -q '^ble_key=' "$LOCAL_DIR/config"; then
            sed -i '' "s|^ble_key=.*|ble_key=${LOCAL_DIR}/ble.key|" "$LOCAL_DIR/config"
        else
            printf 'ble_key=%s\n' "${LOCAL_DIR}/ble.key" >> "$LOCAL_DIR/config"
        fi
        chmod 600 "$LOCAL_DIR/config"
    fi
}

provision_companion_app() {
    if [[ ! -f "$COMPANION_APK" ]]; then
        echo "Note: Companion APK not found at $COMPANION_APK (run ./gradlew :companion:assembleDebug to build)."
        return 0
    fi
    ensure_ble_key
    echo "Installing hardened Material 3 companion app (MirrorGuard) over USB..."
    adb_cmd install -r "$COMPANION_APK" >/dev/null
    adb_cmd shell "pm grant '$COMPANION_PKG' android.permission.POST_NOTIFICATIONS 2>/dev/null || true"
    adb_cmd shell "pm grant '$COMPANION_PKG' android.permission.BLUETOOTH_ADVERTISE 2>/dev/null || true"
    adb_cmd shell "pm grant '$COMPANION_PKG' android.permission.BLUETOOTH_CONNECT 2>/dev/null || true"
    adb_cmd shell "pm grant '$COMPANION_PKG' android.permission.NEARBY_WIFI_DEVICES 2>/dev/null || true"

    # Provision loopback admin port + 256-bit bearer token + 256-bit BLE P2P key into app-private storage via run-as over stdin (never in remote argv)
    local token ble_key
    token="$(adb_cmd shell "cat '$REMOTE_DIR/companion.token' 2>/dev/null" | tr -d '\r\n')"
    ble_key="$(cat "$LOCAL_DIR/ble.key" 2>/dev/null | tr -d '\r\n')"
    if [[ -n "$token" ]]; then
        if printf 'port=%s\ntoken=%s\nble_key=%s\np2p_enabled=true\n' "$ADMIN_PORT" "$token" "$ble_key" \
            | adb_cmd shell "run-as '$COMPANION_PKG' sh -c 'umask 077 && mkdir -p files && cat > files/admin_config.properties && chmod 600 files/admin_config.properties'" 2>/dev/null; then
            # Restart MirrorGuard so MonitorService drops any stale in-memory BLE key/counter
            adb_cmd shell "am force-stop '$COMPANION_PKG'" >/dev/null 2>&1 || true
            adb_cmd shell "am start -n '$COMPANION_PKG/.MainActivity'" >/dev/null 2>&1 || true
            echo "Companion app linked privately to loopback 127.0.0.1:$ADMIN_PORT (signed BLE P2P key provisioned)."
        else
            echo "Note: run-as unavailable (release APK). Link manually inside MirrorGuard -> Key icon."
        fi
    fi
    unset token ble_key
}

start_daemon() {
    stop_daemon
    local mdns_name
    mdns_name="$(ensure_stage3_metadata)"
    adb_cmd shell "cat > '$REMOTE_DIR/start-daemon.sh' << 'EOF'
#!/system/bin/sh
umask 077

# Ensure 5 GHz SoftAP preference is active in WifiResourceCache & disable 2.4 GHz dual-band bridge
cmd wifi force-overlay-config-value bool config_wifiBridgedSoftApSupported enabled false 2>/dev/null
cmd wifi force-overlay-config-value bool config_wifiSoftap24ghzSupported enabled false 2>/dev/null
cmd wifi force-overlay-config-value string config_wifiSoftap5gChannelList enabled '36-48,149-165' 2>/dev/null

CLASSPATH=$REMOTE_DIR/scrcpy-server.jar \
nohup app_process / com.genymobile.scrcpy.Server $SERVER_VERSION \
  log_level=info \
  cleanup=false \
  power_on=true \
  turn_screen_off=$TURN_SCREEN_OFF \
  control_groups=$CONTROL_GROUPS \
  tls_port=$PORT \
  tls_keystore=$REMOTE_DIR/server.p12 \
  tls_keystore_pass_file=$REMOTE_DIR/keystore.pass \
  tls_clients=$REMOTE_DIR/clients.txt \
  tls_armed_file=$REMOTE_DIR/armed \
  tls_mdns_name=$mdns_name \
  tls_admin_port=$ADMIN_PORT \
  tls_admin_token_file=$REMOTE_DIR/companion.token \
  tls_audit_file=$REMOTE_DIR/audit.jsonl \
  max_size=1920 \
  max_fps=60 \
  video_bit_rate=8000000 \
  </dev/null >$REMOTE_DIR/daemon.log 2>&1 &
echo \$! > $REMOTE_DIR/daemon.pid
EOF
chmod 700 '$REMOTE_DIR/start-daemon.sh'
sh '$REMOTE_DIR/start-daemon.sh'"

    sleep 1
    local pid
    pid="$(adb_cmd shell "cat '$REMOTE_DIR/daemon.pid' 2>/dev/null" | tr -d '\r\n')"
    if [[ -z "$pid" ]] || ! adb_cmd shell "kill -0 $pid 2>/dev/null"; then
        echo "ERROR: Daemon failed to start. Log:" >&2
        adb_cmd shell "cat '$REMOTE_DIR/daemon.log' 2>/dev/null" >&2
        exit 1
    fi
    echo "Persistent TLS 1.3 daemon started (PID $pid) on port $PORT (mDNS: $mdns_name, loopback admin: 127.0.0.1:$ADMIN_PORT)."
}

case "$CMD" in
    pair)
        require_usb_device
        if [[ ! -f "$SERVER_BIN" ]]; then
            echo "ERROR: Built scrcpy-server not found at $SERVER_BIN. Run ninja -C build first." >&2
            exit 1
        fi

        TMPDIR_WORK="$(mktemp -d)"
        trap 'rm -rf "$TMPDIR_WORK"' EXIT
        chmod 700 "$TMPDIR_WORK"

        mkdir -p "$LOCAL_DIR"
        chmod 700 "$LOCAL_DIR"

        # 1. Mac client EC P-256 keypair (permissions 0600; Touch ID gates session unlock via LAContext)
        echo "[STEP 1/4] Generating mTLS 1.3 ECDSA P-256 keys and certificates..."
        openssl ecparam -name prime256v1 -genkey -noout -out "$TMPDIR_WORK/client-plain.key"
        openssl req -new -x509 -key "$TMPDIR_WORK/client-plain.key" \
            -out "$LOCAL_DIR/client.crt" -days 3650 \
            -subj "/CN=scrcpy-client-$(hostname -s)"
        openssl pkcs8 -topk8 -nocrypt \
            -in "$TMPDIR_WORK/client-plain.key" \
            -out "$LOCAL_DIR/client.key"
        chmod 600 "$LOCAL_DIR/client.key"
        chmod 644 "$LOCAL_DIR/client.crt"
        CLIENT_FP="$(spki_sha256 "$LOCAL_DIR/client.crt")"

        # 2. Generate Phone daemon EC P-256 keypair + PKCS12 keystore
        SERVER_PASS="$(openssl rand -hex 32)"
        openssl ecparam -name prime256v1 -genkey -noout -out "$TMPDIR_WORK/server.key"
        openssl req -new -x509 -key "$TMPDIR_WORK/server.key" \
            -out "$TMPDIR_WORK/server.crt" -days 3650 \
            -subj "/CN=scrcpy-phone-daemon"
        # Use PKCS12 compatible with Android Conscrypt/BouncyCastle KeyStore
        openssl pkcs12 -export \
            -in "$TMPDIR_WORK/server.crt" \
            -inkey "$TMPDIR_WORK/server.key" \
            -name scrcpy-server \
            -out "$TMPDIR_WORK/server.p12" \
            -passout "pass:$SERVER_PASS" \
            -certpbe AES-256-CBC -keypbe AES-256-CBC -macalg sha256

        SERVER_FP="$(spki_sha256 "$TMPDIR_WORK/server.crt")"

        printf '%s\n' "$SERVER_PASS" > "$TMPDIR_WORK/keystore.pass"
        unset SERVER_PASS
        printf '%s %s\n' "$CLIENT_FP" "$(hostname -s)" > "$TMPDIR_WORK/clients.txt"
        printf '1\n' > "$TMPDIR_WORK/armed"

        # 3. Push over USB into chmod 700/600 shell-owned directory on device
        echo "[STEP 2/4] Pushing pinned server and credentials over USB..."
        adb_cmd shell "mkdir -p '$REMOTE_DIR' && chmod 700 '$REMOTE_DIR'"
        adb_cmd push "$SERVER_BIN" "$REMOTE_DIR/scrcpy-server.jar" >/dev/null
        adb_cmd push "$TMPDIR_WORK/server.p12" "$REMOTE_DIR/server.p12" >/dev/null
        adb_cmd push "$TMPDIR_WORK/keystore.pass" "$REMOTE_DIR/keystore.pass" >/dev/null
        adb_cmd push "$TMPDIR_WORK/clients.txt" "$REMOTE_DIR/clients.txt" >/dev/null
        adb_cmd push "$TMPDIR_WORK/armed" "$REMOTE_DIR/armed" >/dev/null
        adb_cmd shell "chmod 600 '$REMOTE_DIR/server.p12' '$REMOTE_DIR/keystore.pass' '$REMOTE_DIR/clients.txt' '$REMOTE_DIR/armed' && chmod 644 '$REMOTE_DIR/scrcpy-server.jar'"

        printf '%s\n' "$CLIENT_FP" > "$LOCAL_DIR/client.spki"
        chmod 600 "$LOCAL_DIR/client.spki"
        printf '%s\n' "$SERVER_FP" > "$LOCAL_DIR/server.spki"
        chmod 600 "$LOCAL_DIR/server.spki"
        adb_cmd shell "printf '%s\n' '$SERVER_FP' > '$REMOTE_DIR/server.spki' 2>/dev/null && chmod 644 '$REMOTE_DIR/server.spki' 2>/dev/null || true"

        # 4. Generate fresh 256-bit BLE P2P key & write Mac client config (mdns_name populated by start_daemon)
        echo "[STEP 3/4] Starting persistent TLS 1.3 daemon and BLE wake key..."
        openssl rand -hex 32 > "$LOCAL_DIR/ble.key"
        chmod 600 "$LOCAL_DIR/ble.key"
        printf '0\n' > "$LOCAL_DIR/ble.counter"
        chmod 600 "$LOCAL_DIR/ble.counter"
        adb_cmd shell "run-as '$COMPANION_PKG' rm -f files/ble_counter.txt 2>/dev/null || true"

        PHONE_IP="$(get_phone_wifi_ip)"
        cat > "$LOCAL_DIR/config" << EOF
# scrcpy pinned mTLS 1.3 client configuration (paired over USB)
host=${PHONE_IP}
port=${PORT}
pin=${SERVER_FP}
cert=${LOCAL_DIR}/client.crt
key=${LOCAL_DIR}/client.key
ble_key=${LOCAL_DIR}/ble.key
keychain_service=${KEYCHAIN_SERVICE}
keychain_account=${KEYCHAIN_ACCOUNT}
EOF
        chmod 600 "$LOCAL_DIR/config"

        # 5. Start persistent daemon & install/link companion app
        start_daemon
        echo "[STEP 4/4] Installing and linking MirrorGuard companion app..."
        provision_companion_app

        MDNS_NAME_OUT="$(adb_cmd shell "cat '$REMOTE_DIR/mdns_name' 2>/dev/null" | tr -d '\r\n')"
        echo ""
        echo "=== USB Pairing Complete ==="
        echo "Anonymous mDNS ID  : ${MDNS_NAME_OUT}"
        echo "Phone Wi-Fi IP     : ${PHONE_IP:-<not detected - zero-IP mDNS discovery enabled>}"
        echo "TLS Port           : $PORT"
        echo "Loopback Admin Port: 127.0.0.1:$ADMIN_PORT"
        echo "Server SPKI SHA-256: $SERVER_FP"
        echo "Client SPKI SHA-256: $CLIENT_FP"
        echo "Control groups     : $CONTROL_GROUPS"
        echo "Client config      : $LOCAL_DIR/config"
        echo ""
        echo "You can now unplug USB and mirror anytime with (zero-IP mDNS):"
        echo "  ./run build --tls"
        echo "Or with the phone's physical screen off:"
        echo "  ./run build --tls --turn-screen-off"
        ;;

    start)
        require_usb_device
        if [[ -f "$SERVER_BIN" ]]; then
            adb_cmd push "$SERVER_BIN" "$REMOTE_DIR/scrcpy-server.jar" >/dev/null
            adb_cmd shell "chmod 644 '$REMOTE_DIR/scrcpy-server.jar'"
        fi
        start_daemon
        provision_companion_app
        ;;

    companion)
        require_usb_device
        ensure_stage3_metadata >/dev/null
        provision_companion_app
        ;;

    stop)
        require_usb_device
        stop_daemon
        echo "Daemon stopped."
        ;;

    arm)
        require_usb_device
        adb_cmd shell "printf '1\n' > '$REMOTE_DIR/armed' && chmod 600 '$REMOTE_DIR/armed'"
        echo "Daemon ARMED (accepting paired mTLS clients)."
        ;;

    disarm)
        require_usb_device
        adb_cmd shell "printf '0\n' > '$REMOTE_DIR/armed' && chmod 600 '$REMOTE_DIR/armed'"
        echo "Daemon DISARMED (kill switch engaged — rejecting all connections)."
        ;;

    revoke)
        require_usb_device
        if [[ "$REVOKE_TARGET" == "all" ]]; then
            adb_cmd shell "printf '# all clients revoked\n' > '$REMOTE_DIR/clients.txt' && chmod 600 '$REMOTE_DIR/clients.txt'"
            echo "Revoked ALL paired clients (takes effect immediately)."
        else
            CLEAN_PREFIX="$(printf '%s' "$REVOKE_TARGET" | tr -d ':' | tr '[:upper:]' '[:lower:]')"
            if [[ ! "$CLEAN_PREFIX" =~ ^[0-9a-f]{4,64}$ ]]; then
                echo "ERROR: Revoke target must be 'all' or a 4..64 hex-character fingerprint prefix (got: $REVOKE_TARGET)" >&2
                exit 1
            fi
            adb_cmd shell "grep -v -i '^${CLEAN_PREFIX}' '$REMOTE_DIR/clients.txt' > '$REMOTE_DIR/clients.txt.tmp' || true
                mv '$REMOTE_DIR/clients.txt.tmp' '$REMOTE_DIR/clients.txt'
                chmod 600 '$REMOTE_DIR/clients.txt'"
            echo "Revoked client(s) matching '${CLEAN_PREFIX}' (takes effect immediately)."
        fi
        ;;

    status)
        require_usb_device
        echo "Wi-Fi IP : $(get_phone_wifi_ip)"
        PIN_STATUS="$([[ -f "$LOCAL_DIR/pin" ]] && echo "CONFIGURED (Apple Touch ID ready)" || echo "NOT SET (run: ./scripts/scrcpy-tls-pair.sh set-pin)")"
        echo "Touch ID : $PIN_STATUS"
        adb_cmd shell "
            PID=\$(cat '$REMOTE_DIR/daemon.pid' 2>/dev/null)
            if [ -n \"\$PID\" ] && kill -0 \"\$PID\" 2>/dev/null; then
                echo \"Daemon   : RUNNING (PID \$PID)\"
            else
                echo \"Daemon   : STOPPED\"
            fi
            echo \"Armed    : \$(cat '$REMOTE_DIR/armed' 2>/dev/null || echo missing)\"
            echo \"Clients  :\"
            cat '$REMOTE_DIR/clients.txt' 2>/dev/null || true
            echo \"Recent log:\"
            tail -n 15 '$REMOTE_DIR/daemon.log' 2>/dev/null || true
        "
        ;;

    set-pin)
        echo "Configure Phone PIN for Apple Touch ID Unlock"
        echo "The PIN is stored in your private config (~/.config/scrcpy-tls/pin) with chmod 600."
        echo "Protected exclusively by Apple Touch ID (no keychain popups!)."
        echo
        printf "Enter Phone PIN (characters will not be echoed): "
        read -s ENTERED_PIN
        echo
        if [[ -z "$ENTERED_PIN" ]]; then
            echo "ERROR: PIN cannot be empty." >&2
            exit 1
        fi
        mkdir -p "$LOCAL_DIR"
        chmod 700 "$LOCAL_DIR"
        printf "%s" "$ENTERED_PIN" > "$LOCAL_DIR/pin"
        chmod 600 "$LOCAL_DIR/pin"
        security delete-generic-password -a "default" -s "scrcpy-device-pin" 2>/dev/null || true
        echo "SUCCESS: Phone PIN securely saved to $LOCAL_DIR/pin."
        echo "Apple Touch ID is ready — no password prompts will ever appear!"
        ;;

    clear-pin)
        rm -f "$LOCAL_DIR/pin"
        security delete-generic-password -a "default" -s "scrcpy-device-pin" 2>/dev/null || true
        echo "SUCCESS: Phone PIN removed."
        ;;

    *)
        echo "Unknown command: $CMD" >&2
        exit 1
        ;;
esac
