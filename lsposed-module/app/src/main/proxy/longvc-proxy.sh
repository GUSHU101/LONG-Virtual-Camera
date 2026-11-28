#!/system/bin/sh
set -eu
export PATH=/system/bin:/system/xbin
export LC_ALL=C
umask 077
cd /data/cr/proxy
BIN=/data/cr/proxy/sing-box
STATE=core.pid
SESSION=session.id
ROUTES=routes.sha256
IFACE=lvcproxy0
TABLE=39761
RULE_START=8850
RULE_END=8860
CONFIG=active.json

fail() { printf 'proxy=%s\n' "$1"; exit 1; }

start_ticks() {
    sed 's/^.*) //' "/proc/$1/stat" 2>/dev/null | awk '{ if ($1 != "Z") print $20 }'
}

owned_core() {
    case "$1" in ''|*[!0-9]*|0|1) return 1 ;; esac
    [ "$(readlink "/proc/$1/exe" 2>/dev/null)" = "$BIN" ] &&
        [ "$(readlink "/proc/$1/ns/net" 2>/dev/null)" = "$(readlink /proc/self/ns/net)" ] &&
        [ "$(tr '\000' '\n' < "/proc/$1/cmdline" 2>/dev/null)" = "$(printf '%s\nrun\n-c\n%s' "$BIN" "$CONFIG")" ]
}

running() {
    if [ -f "$STATE" ] && IFS=' ' read -r pid ticks < "$STATE" && owned_core "$pid"; then
        [ -n "$ticks" ] && [ "$(start_ticks "$pid")" = "$ticks" ] && return 0
    fi
    for entry in /proc/[0-9]*/comm; do
        # Discovery is restricted to this module's executable and startup arguments.
        IFS= read -r name 2>/dev/null < "$entry" || continue
        [ "$name" = sing-box ] || continue
        pid=${entry%/comm}
        pid=${pid##*/}
        if owned_core "$pid"; then
            ticks=$(start_ticks "$pid")
            [ -n "$ticks" ] && return 0
        fi
    done
    return 1
}

read_table() {
    if routes=$(ip "$1" route show table "$TABLE" 2>&1); then
        printf '%s' "$routes"
    else
        case "$routes" in *'FIB table does not exist'*) return 0 ;; *) return 1 ;; esac
    fi
}

read_network() {
    rules4=$(ip -4 rule show 2>/dev/null) && rules6=$(ip -6 rule show 2>/dev/null) &&
        routes4=$(read_table -4) && routes6=$(read_table -6) && links=$(ip -o link show 2>/dev/null)
}

scoped_rules() {
    printf '%s\n' "$1" | awk -v first="$RULE_START" -v last="$RULE_END" -v table="$TABLE" '
        NF {
            owned=($1+0 >= first && $1+0 <= last)
            for (i=2;i<NF;i++) if ($i=="lookup" && $(i+1)==table) owned=1
            if (owned) { $1=$1; print }
        }
    ' | sort
}

# Android rule signatures for the pinned sing-tun build and the module's fixed dual-stack profile.
expected_rules() {
    if [ "$1" = -4 ]; then
        printf '%s\n' '8850: from all iif lvcproxy0 goto 8860' \
            '8851: from 0.0.0.0 iif lo lookup 39761' \
            '8851: from 172.30.93.0/30 iif lo lookup 39761' \
            '8851: not from all iif lo lookup 39761' '8860: from all nop'
    else
        printf '%s\n' '8850: from fd00:3976:1::/126 iif lo lookup 39761' \
            '8851: from 8000::/1 iif lo goto 8860' '8851: from ::/1 iif lo goto 8860' \
            '8851: from all iif lvcproxy0 goto 8860' '8852: from all lookup 39761' '8860: from all nop'
    fi
}

has_link() {
    printf '%s\n' "$links" | awk -F ': ' -v iface="$IFACE" -v up="${1:-0}" '
        ($2==iface || index($2,iface "@")==1) && (!up || $3 ~ /[<,]UP[,>]/) { found=1 }
        END { exit !found }
    '
}

has_routes() {
    has_link || [ -n "$routes4$routes6$(scoped_rules "$rules4")$(scoped_rules "$rules6")" ]
}

points_to_tun() {
    printf '%s\n' "$1" | awk -v iface="$IFACE" '
        { for (i=1;i<NF;i++) if ($i=="dev" && $(i+1)==iface) found=1 }
        END { exit !found }
    '
}

route_digest() {
    { printf '%s\n' "$routes4" | sort; printf '\n'; printf '%s\n' "$routes6" | sort; } | sha256sum | cut -d ' ' -f 1
}

route_ready() {
    read_network && has_link 1 && points_to_tun "$routes4" && points_to_tun "$routes6" &&
        [ "$(scoped_rules "$rules4")" = "$(expected_rules -4)" ] &&
        [ "$(scoped_rules "$rules6")" = "$(expected_rules -6)" ] &&
        points_to_tun "$(ip -4 route get 198.51.100.1 2>/dev/null)" &&
        points_to_tun "$(ip -4 route get 203.0.113.1 2>/dev/null)" &&
        points_to_tun "$(ip -6 route get 2001:db8::1 2>/dev/null)" &&
        points_to_tun "$(ip -6 route get 2600::1 2>/dev/null)" &&
        { [ ! -f "$ROUTES" ] || [ "$(cat "$ROUTES")" = "$(route_digest)" ]; }
}

session_context() {
    boot=$(cat /proc/sys/kernel/random/boot_id) && netns=$(readlink /proc/self/ns/net) &&
        printf '%s %s' "$boot" "$netns"
}

current_session() {
    [ -f "$SESSION" ] && IFS=' ' read -r boot netns session < "$SESSION" &&
        [ -n "$session" ] && [ "$boot $netns" = "$(session_context)" ]
}

cleanup_rules() {
    # Gate each deletion on the complete set at that priority. The kernel can
    # match fewer attributes on rule deletion than ip printed on enumeration.
    family=$1
    # ip adds these annotations after the TUN and the goto target disappear.
    actual=$(scoped_rules "$2" | sed -e 's/ \[detached\]//g' -e 's/ \[unresolved\]//g')
    expected=$(expected_rules "$family")
    for priority in 8850 8851 8852 8860; do
        observed=$(printf '%s\n' "$actual" | awk -v key="$priority:" '$1==key')
        [ -n "$observed" ] || continue
        allowed=$(printf '%s\n' "$expected" | awk -v key="$priority:" '$1==key')
        safe=1
        while IFS= read -r rule; do
            printf '%s\n' "$allowed" | grep -Fqx -- "$rule" || safe=0
        done <<EOF
$observed
EOF
        [ "$safe" = 1 ] || continue
        [ "$(printf '%s\n' "$observed" | sort -u)" = "$observed" ] || continue
        while IFS= read -r rule; do
            # Split the allowlisted printable representation into ip arguments.
            set -- ${rule#*: }
            ip "$family" rule del pref "$priority" "$@" >/dev/null 2>&1 || return 1
        done <<EOF
$observed
EOF
    done
}

restore_routes() {
    read_network || return 1
    # A nonpersistent TUN and its routes disappear when the last owning FD closes.
    # Never delete an interface or flush a table on the basis of its name alone.
    if current_session && ! has_link; then
        cleanup_rules -4 "$rules4" && cleanup_rules -6 "$rules6" && read_network || return 1
    fi
    if has_routes; then return 1; fi
    rm -f -- "$STATE" "$SESSION" "$ROUTES" "$CONFIG" "$ROUTES.tmp" "$STATE.tmp"
}

stop_core() {
    if running; then
        # The pinned core's TERM handler removes all rules in its priority range.
        # Use our scoped recovery after closing the owned TUN, including for upgrades.
        if ! current_session && read_network && has_link; then
            context=$(session_context) || return 1
            printf '%s legacy\n' "$context" > "$SESSION" || return 1
        fi
        owned_core "$pid" && [ "$(start_ticks "$pid")" = "$ticks" ] && kill -KILL "$pid" 2>/dev/null || true
        count=0
        while running && [ "$count" -lt 20 ]; do
            sleep 0.25
            count=$((count + 1))
        done
        running && return 1
    fi
    restore_routes
}

competing_proxy() {
    # Inspect only. Keep Android netd's normal interface and mark rules intact.
    tunnels=$(ip tuntap show 2>/dev/null) || tunnels=''
    [ -n "$tunnels" ] && return 0
    for dump in iptables-save ip6tables-save; do
        command -v "$dump" >/dev/null || continue
        rules=$($dump -t mangle 2>/dev/null) || continue
        printf '%s\n' "$rules" | grep -Eq ' -j TPROXY( |$)' && return 0
    done
    return 1
}

valid_url() { case "$1" in http://*|https://*) return 0 ;; *) return 1 ;; esac; }

fetch() {
    # Only the fixed diagnostic code leaves this process. Discard response bodies.
    if diagnostic=$(timeout 10 "$BIN" tools fetch -c "$1" -o "$2" -- "$3" 2>&1 >/dev/null); then
        return 0
    else
        result=$?
        case "$result:$diagnostic" in
            124:*|143:*) reason=timeout ;;
            *x509:*|*'certificate verify'*) reason=tls_failed ;;
            *'authentication failed'*|*'status code 407'*|*'invalid credentials'*) reason=auth_failed ;;
            *'no such host'*|*'lookup '*|*'resolve domain'*) reason=dns_failed ;;
            *) reason=connection_failed ;;
        esac
        return 1
    fi
}

tun_probe() {
    printf '%s\n' '{"log":{"disabled":true},"dns":{"servers":[{"type":"local","tag":"system"}]},"route":{"default_domain_resolver":"system"},"outbounds":[{"type":"direct","tag":"tun-check","bind_interface":"lvcproxy0"}]}' > "$probe"
    fetch "$probe" tun-check "$1"
}

[ "$(id -u)" = 0 ] || fail no_root
action=${1:-}
if [ "$action" = watch ]; then
    # Wait for the owning coordinator to release the lock before inspecting its journal.
    while current_session && [ "$session" = "$2" ]; do
        sleep 3
        running && continue
        exec 9>session.lock
        if timeout 6 flock -x 8 8>&9 && current_session && [ "$session" = "$2" ] && ! running; then
            if restore_routes; then echo crash_recovered > last_recovery; else echo recovery_unverified > last_recovery; fi
            exit 0
        fi
        exec 9>&-
    done
    exit 0
fi

exec 9>session.lock
# Explicit duplication lets Android mksh pass the lock descriptor to Toybox.
command -v timeout >/dev/null && command -v flock >/dev/null || fail unsupported
timeout 6 flock -x 8 8>&9 || fail busy
rm -f -- probe.?????? startup.??????
case "$action" in
    status)
        if running; then
            if route_ready; then echo proxy=routed; else echo proxy=route_unverified; fi
        else
            read_network || fail route_unavailable
            if current_session && ! has_link && restore_routes; then
                echo crash_recovered > last_recovery
                echo proxy=crash_recovered
            elif has_routes; then
                echo proxy=residue
            elif [ -f last_recovery ] && [ "$(cat last_recovery)" = crash_recovered ]; then
                echo proxy=crash_recovered
            else
                echo proxy=stopped
            fi
        fi
        ;;
    start)
        running && fail already_running
        [ -c /dev/tun ] && command -v ip >/dev/null || fail unsupported
        read_network || fail route_unavailable
        has_routes && fail route_busy
        competing_proxy && fail competing_proxy
        IFS= read -r url || fail invalid_configuration
        probe=$(mktemp probe.XXXXXX) || fail io
        startup=''
        trap 'rm -f -- "$CONFIG" "$probe" ${startup:+"$startup"}' EXIT
        IFS= read -r upstream || fail invalid_configuration
        cat > "$CONFIG"
        "$BIN" check -c "$CONFIG" >/dev/null 2>&1 || fail invalid_configuration
        if [ -n "$url" ]; then
            valid_url "$url" || fail invalid_configuration
            printf '%s\n' "$upstream" > "$probe"
            unset upstream
            fetch "$probe" upstream "$url" || fail "$reason"
        fi
        rm -f -- "$ROUTES" last_recovery
        context=$(session_context) || fail io
        token=$(cat /proc/sys/kernel/random/uuid) || fail io
        printf '%s %s\n' "$context" "$token" > "$SESSION.tmp" && mv -f -- "$SESSION.tmp" "$SESSION" || fail io
        startup=$(mktemp startup.XXXXXX) || fail io
        nohup sh "$0" watch "$token" </dev/null 9>&- >/dev/null 2>&1 &
        nohup "$BIN" run -c "$CONFIG" </dev/null 9>&- >/dev/null 2>"$startup" &
        child=$!
        count=0
        while [ "$count" -lt 32 ]; do
            if owned_core "$child" && route_ready; then
                ticks=$(start_ticks "$child")
                [ -n "$ticks" ] || break
                if ! { printf '%s %s\n' "$child" "$ticks" > "$STATE.tmp" && mv -f -- "$STATE.tmp" "$STATE" &&
                    route_digest > "$ROUTES.tmp" && mv -f -- "$ROUTES.tmp" "$ROUTES"; }; then
                    stop_core || fail recovery_unverified
                    fail io
                fi
                if [ -n "$url" ]; then
                    if tun_probe "$url" && route_ready && owned_core "$child"; then echo proxy=verified; exit 0; fi
                    stop_core || fail recovery_unverified
                    fail tun_probe_failed
                fi
                echo proxy=routed
                exit 0
            fi
            kill -0 "$child" 2>/dev/null || break
            sleep 0.25
            count=$((count + 1))
        done
        startup_failure=start_failed
        if grep -Eiq 'permission denied|operation not permitted' "$startup"; then
            startup_failure=permission_failed
        fi
        stop_core || fail recovery_unverified
        fail "$startup_failure"
        ;;
    stop)
        stop_core || fail recovery_unverified
        rm -f -- last_recovery
        echo proxy=stopped
        ;;
    test|verify)
        IFS= read -r url && valid_url "$url" || fail invalid_configuration
        probe=$(mktemp probe.XXXXXX) || fail io
        trap 'rm -f -- "$probe"' EXIT
        if [ "$action" = verify ]; then
            running && route_ready || fail route_unverified
            tun_probe "$url" && route_ready && running || fail tun_probe_failed
            echo proxy=verified
        else
            cat > "$probe"
            fetch "$probe" upstream "$url" || fail "$reason"
            echo proxy=response
        fi
        ;;
    *) fail invalid_action ;;
esac
