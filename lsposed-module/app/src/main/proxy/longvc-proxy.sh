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
OWNED4=owned.4
OWNED6=owned.6
READY=session.ready
MODE=session.managed
FENCE=stop.epoch
HEALTH_URL=health.url
HEALTH=health.state
START_FAILURE=start.failure
ROUTER_DNS=router-dns.ip
ROUTER_DNS_NETWORK=router-dns.network
ROUTER_DNS_PENDING=router-dns.pending
ROUTER_DNS_REBIND=router-dns.rebind
ROUTER_DNS_PROBE=router-dns-probe-@ROUTER_DNS_PROBE_SHA256@.dex
start_phase=''
DEFAULT_CHECK_URL=https://www.google.com/generate_204
BACKUP_CHECK_URL=https://1.1.1.1/cdn-cgi/trace
IFACE=lvcproxy0
TABLE=39761
RULE_START=8850
RULE_END=8860
CONFIG=active.json

fail() {
    if [ -n "${start_phase:-}" ] && [ "$1" != cancelled ]; then
        printf '%s %s %s\n' "$start_phase" "${2:-$1}" "$(date +%s)" > "$START_FAILURE.tmp" &&
            mv -f -- "$START_FAILURE.tmp" "$START_FAILURE" || true
    fi
    printf 'proxy=%s\n' "$1"
    exit 1
}

network() { timeout -k 0.2 0.8 "$@"; }
route_awk() {
    network awk -f /proc/self/fd/3 "$@" 3<<'LONGVC_AWK'
# LONGVC_ROUTE_CHECKER
LONGVC_AWK
}

firewall_awk() {
    network awk -v nft="${1:-0}" -f /proc/self/fd/3 3<<'LONGVC_FIREWALL_AWK'
# LONGVC_FIREWALL_CHECKER
LONGVC_FIREWALL_AWK
}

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
    if routes=$(network ip "$1" route show table "$TABLE" 2>&1); then
        printf '%s' "$routes"
    else
        case "$routes" in *'FIB table does not exist'*) return 0 ;; *) return 1 ;; esac
    fi
}

read_network() {
    rules4=$(network ip -4 rule show 2>/dev/null) && rules6=$(network ip -6 rule show 2>/dev/null) &&
        routes4=$(read_table -4) && routes6=$(read_table -6) && links=$(network ip -o link show 2>/dev/null) &&
        scoped4=$(scoped_rules -4 "$rules4") && scoped6=$(scoped_rules -6 "$rules6")
}

read_network_snapshot() {
    # Retry the whole read so one transient failure never mixes two snapshots.
    read_network || { sleep 0.15; read_network; }
}

scoped_rules() {
    normalized=$(printf '%s\n' "$2" | route_awk -v mode=rules -v family="${1#-}" \
        -v first="$RULE_START" -v last="$RULE_END" -v table="$TABLE" -v recovery="${3:-0}") || return 1
    printf '%s\n' "$normalized" | sort
}

auxiliary_rule() {
    printf '%s\n' "$1" | grep -E '^[0-9]+: from all oif lvcproxy0 lookup 39761$' || true
}

one_line() {
    [ -n "$1" ] && [ "$(printf '%s\n' "$1" | wc -l)" -eq 1 ]
}

initial_policy_status() {
    [ -z "$scoped4" ] || return 2
    [ -n "$scoped6" ] || return 1
    auxiliary=$(auxiliary_rule "$scoped6")
    [ "$scoped6" = "$auxiliary" ] && one_line "$auxiliary" || return 2
}

managed_session() {
    current_session && [ -f "$MODE" ] && [ "$(cat "$MODE")" = "$session" ]
}

expected_live_rules() {
    expected_rules "$1"
    if [ "$1" = -6 ] && managed_session; then
        auxiliary=$(auxiliary_rule "$2")
        one_line "$auxiliary" || return 1
        printf '%s\n' "$auxiliary"
    fi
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
    has_link || [ -n "$routes4$routes6$scoped4$scoped6" ]
}

points_to_tun() {
    printf '%s\n' "$1" | awk -v iface="$IFACE" '
        { for (i=1;i<NF;i++) if ($i=="dev" && $(i+1)==iface) found=1 }
        END { exit !found }
    '
}

route_digest() {
    { printf '%s\n' "$prefixes4" | sort; printf '\n'; printf '%s\n' "$prefixes6" | sort; } | sha256sum | cut -d ' ' -f 1
}

coverage() {
    printf '%s\n' "$2" | route_awk -v mode=coverage -v family="$1" -v iface="$IFACE" -v excluded="$3"
}

route_coverage() {
    has_link 1 &&
        prefixes4=$(coverage 4 "$routes4" '10.0.0.0/8 172.16.0.0/12 192.168.0.0/16 169.254.0.0/16 224.0.0.0/4 255.255.255.255/32') &&
        prefixes6=$(coverage 6 "$routes6" 'fc00::/7 fe80::/10 ff00::/8')
}

route_layout() {
    read_network && route_coverage &&
        live6=$(expected_live_rules -6 "$scoped6") &&
        [ "$scoped4" = "$(expected_rules -4)" ] && [ "$scoped6" = "$(printf '%s\n' "$live6" | sort)" ] &&
        points_to_tun "$(network ip -4 route get 198.51.100.1 2>/dev/null)" &&
        points_to_tun "$(network ip -4 route get 203.0.113.1 uid 10000 2>/dev/null)" &&
        points_to_tun "$(network ip -6 route get 2001:db8::1 2>/dev/null)" &&
        points_to_tun "$(network ip -6 route get 2600::1 uid 10000 2>/dev/null)"
}

route_ready() {
    current_session && [ -f "$READY" ] && [ "$(cat "$READY")" = "$session" ] &&
        [ -s "$OWNED4" ] && [ -s "$OWNED6" ] && [ -s "$ROUTES" ] && route_layout &&
        [ "$(cat "$OWNED4")" = "$scoped4" ] && [ "$(cat "$OWNED6")" = "$scoped6" ] &&
        [ "$(cat "$ROUTES")" = "$(route_digest)" ]
}

policy_overrides() {
    # Report potentially different routing for specific apps/marks outside the
    # sampled UIDs. The core's output-interface-only IPv6 rule is local to TUN.
    printf '%s\n' "$rules4" "$rules6" | awk -v first="$RULE_START" -v iface="$IFACE" -v table="$TABLE" '
        $1+0 > 0 && $1+0 < first {
            if (NF==7 && $4=="oif" && $5==iface && $6=="lookup" && $7==table) next
            suspect=1
        }
        END { exit !suspect }
    '
}

install_policy_rules() {
    for family in -4 -6; do
        rules=$(expected_rules "$family")
        # Older Android kernels consider the wildcard selector a duplicate if
        # a source-specific rule of the same priority was inserted first.
        if [ "$family" = -4 ]; then
            rules=$(printf '%s\n' "$rules" | awk ' /: not / {print; next} {rest=rest $0 "\n"} END {printf "%s", rest}')
        fi
        # Install the jump target before the selectors that reference it.
        network ip "$family" rule add pref "$RULE_END" nop >/dev/null 2>&1 || return 1
        while IFS= read -r rule; do
            priority=${rule%%:*}
            [ "$priority" != "$RULE_END" ] || continue
            cancelled && return 1
            set -- ${rule#*: }
            network ip "$family" rule add pref "$priority" "$@" >/dev/null 2>&1 || return 1
        done <<EOF
$rules
EOF
    done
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
    actual=$(scoped_rules "$family" "$2" 1) || return 1
    expected=$(expected_rules "$family")
    if [ -s "owned.${family#-}" ]; then
        recorded=$(cat "owned.${family#-}") || return 1
        if [ "$family" = -6 ] && managed_session; then
            owned_extra=$(auxiliary_rule "$recorded")
            one_line "$owned_extra" || return 1
            expected=$(printf '%s\n%s\n' "$expected" "$owned_extra" | sort)
        fi
        [ "$recorded" = "$expected" ] || return 1
    elif [ "$family" = -6 ] && managed_session; then
        owned_extra=$(auxiliary_rule "$actual")
    fi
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
            current=$(network ip "$family" rule show 2>/dev/null) || return 1
            fresh=$(scoped_rules "$family" "$current" 1) || return 1
            remaining=$(printf '%s\n' "$fresh" | awk -v key="$priority:" '$1==key')
            printf '%s\n' "$remaining" | grep -Fqx -- "$rule" || continue
            if printf '%s\n' "$remaining" | grep -Fvxq -- "$allowed"; then continue; fi
            [ "$(printf '%s\n' "$remaining" | sort -u)" = "$remaining" ] || continue
            # Split the allowlisted printable representation into ip arguments.
            set -- ${rule#*: }
            network ip "$family" rule del pref "$priority" "$@" >/dev/null 2>&1 || return 1
        done <<EOF
$observed
EOF
    done
    if [ "$family" = -6 ] && managed_session && [ -n "${owned_extra:-}" ]; then
        one_line "$owned_extra" || return 1
        priority=${owned_extra%%:*}
        case "$priority" in *[!0-9]*|'') return 1 ;; esac
        if printf '%s\n' "$actual" | grep -Fqx -- "$owned_extra"; then
            current=$(network ip -6 rule show 2>/dev/null) || return 1
            fresh=$(scoped_rules -6 "$current" 1) || return 1
            printf '%s\n' "$fresh" | grep -Fqx -- "$owned_extra" || return 0
            matches=$(printf '%s\n' "$current" | awk -v p="$priority" '$1+0 == p {count++} END { print count+0 }')
            [ "$matches" = 1 ] || return 1
            network ip -6 rule del pref "$priority" oif "$IFACE" lookup "$TABLE" >/dev/null 2>&1 || return 1
        fi
    fi
}

valid_router_dns() {
    printf '%s\n' "$1" | awk -F, '
        NR!=1 || NF<1 || NF>3 {exit 1}
        { for (i=1;i<=NF;i++) {
              if (seen[$i]++ || split($i, ip, "[.]")!=4) exit 1
              for (j=1;j<=4;j++) {
                  if (ip[j] !~ /^[0-9]+$/ || length(ip[j])>3 || ip[j]+0>255 ||
                      (length(ip[j])>1 && substr(ip[j],1,1)=="0")) exit 1
              }
              if (!(ip[1]==10 || (ip[1]==172 && ip[2]>=16 && ip[2]<=31) ||
                    (ip[1]==192 && ip[2]==168))) exit 1
          }
          valid=1 }
        END { if (!valid) exit 1 }
    '
}

router_dns_rule() (
    if [ "$1" = -I ]; then
        operation=$1
        shift
        set -- "$operation" OUTPUT 1 "$@"
    else
        operation=$1
        shift
        set -- "$operation" OUTPUT "$@"
    fi
    timeout -k 0.2 3 iptables -w 2 -t nat "$@" --dport 53 -m comment --comment longvc-router-dns-v1 \
        -j DNAT --to-destination 127.0.0.1:15353 >/dev/null 2>&1
)

router_dns_rules() (
    journal=${2:-$ROUTER_DNS}
    IFS= read -r targets < "$journal" || return 1
    [ "$targets" != none ] || return 0
    valid_router_dns "$targets" || return 1
    timeout -k 0.2 3 iptables -w 2 -t nat -S OUTPUT >/dev/null 2>&1 || return 1
    for address in $(printf '%s' "$targets" | tr , ' '); do
        case ",${3:-}," in *",$address,"*) continue ;; esac
        for transport in udp tcp; do
            existence=0
            router_dns_rule -C -p "$transport" -d "$address" || existence=$?
            [ "$existence" -le 1 ] || return 1
            case "$1:$existence" in
                check:1) return 1 ;;
                add:1)
                    cancelled && return 1
                    router_dns_rule -I -p "$transport" -d "$address" &&
                    router_dns_rule -C -p "$transport" -d "$address" || return 1
                    ;;
                remove:0)
                    router_dns_rule -D -p "$transport" -d "$address" || return 1
                    existence=0
                    router_dns_rule -C -p "$transport" -d "$address" || existence=$?
                    [ "$existence" = 1 ] || return 1
                    ;;
            esac
        done
    done
)

restore_router_dns() {
    if [ -f "$ROUTER_DNS_PENDING" ]; then router_dns_rules remove "$ROUTER_DNS_PENDING" || return 1; fi
    if [ -f "$ROUTER_DNS" ]; then router_dns_rules remove || return 1; fi
    rm -f -- "$ROUTER_DNS" "$ROUTER_DNS_NETWORK" "$ROUTER_DNS_PENDING" "$ROUTER_DNS_REBIND"
}

recover_router_dns_rebind() {
    [ -f "$ROUTER_DNS_PENDING" ] || return 0
    IFS= read -r current_targets < "$ROUTER_DNS" || return 1
    router_dns_rules remove "$ROUTER_DNS_PENDING" "$current_targets" &&
        rm -f -- "$ROUTER_DNS_PENDING"
}

rebind_router_dns() {
    new_targets=$1
    new_network=$2
    recover_router_dns_rebind || return 1
    printf '%s\n' "$new_targets" > "$ROUTER_DNS_PENDING.tmp" &&
        mv -f -- "$ROUTER_DNS_PENDING.tmp" "$ROUTER_DNS_PENDING" || return 1
    # A cancelled or failed handover leaves both sets recorded for cleanup.
    router_dns_rules add "$ROUTER_DNS_PENDING" && ! cancelled &&
        router_dns_rules remove "$ROUTER_DNS" "$new_targets" && ! cancelled || return 1
    mv -f -- "$ROUTER_DNS_PENDING" "$ROUTER_DNS" &&
        printf '%s\n' "$new_network" > "$ROUTER_DNS_NETWORK.tmp" &&
        mv -f -- "$ROUTER_DNS_NETWORK.tmp" "$ROUTER_DNS_NETWORK"
}

router_dns_reply() {
    if [ ! -f "$ROUTER_DNS_PROBE" ] || [ -L "$ROUTER_DNS_PROBE" ] ||
       [ "$(sha256sum "$ROUTER_DNS_PROBE" | cut -d ' ' -f 1)" != '@ROUTER_DNS_PROBE_SHA256@' ]; then
        reason=router_dns_probe_unavailable
        return 1
    fi
    dns_result=0
    CLASSPATH="$PWD/$ROUTER_DNS_PROBE" timeout -k 0.2 10 app_process /system/bin \
        com.gushu.longvc.RouterDnsProbe >/dev/null 2>&1 || dns_result=$?
    case "$dns_result" in
        0) return 0 ;;
        21) reason=router_dns_udp_failed ;;
        22) reason=router_dns_tcp_failed ;;
        23) reason=router_dns_both_failed ;;
        *) reason=router_dns_probe_unavailable ;;
    esac
    return 1
}

start_router_dns() {
    router_dns_network=${router_dns_network:-}
    if [ -n "$router_dns_network" ]; then
        printf '%s\n' "$router_dns_network" > "$ROUTER_DNS_NETWORK.tmp" &&
            mv -f -- "$ROUTER_DNS_NETWORK.tmp" "$ROUTER_DNS_NETWORK" || return 1
    fi
    # Record the target before installing either rule so recovery can handle a partial install.
    printf '%s\n' "$router_dns_address" > "$ROUTER_DNS.tmp" &&
        mv -f -- "$ROUTER_DNS.tmp" "$ROUTER_DNS" || return 1
    router_dns_rules add && printf '%s\n' "$token" > "$ROUTER_DNS_REBIND"
}

restore_routes() {
    read_network || return 1
    # A nonpersistent TUN and its routes disappear when the last owning FD closes.
    # Never delete an interface or flush a table on the basis of its name alone.
    if current_session && ! has_link; then
        cleanup_rules -4 "$rules4" && cleanup_rules -6 "$rules6" && read_network || return 1
    fi
    if has_routes; then return 1; fi
    rm -f -- "$STATE" "$SESSION" "$ROUTES" "$CONFIG" "$READY" "$MODE" "$OWNED4" "$OWNED6" "$HEALTH_URL" "$HEALTH" start.owner start.epoch \
        "$ROUTES.tmp" "$STATE.tmp" "$READY.tmp" "$OWNED4.tmp" "$OWNED6.tmp" \
        "$SESSION.tmp" "$HEALTH.tmp" probe.?????? probe.??????.result startup.??????
}

stop_core() {
    # Keep the local resolver alive if its redirection cannot be undone yet.
    restore_router_dns || return 1
    if running; then
        # Legacy auto-route cores remove an entire priority range on TERM.
        if ! current_session && read_network && has_link; then
            context=$(session_context) || return 1
            printf '%s legacy\n' "$context" > "$SESSION" || return 1
        fi
        if managed_session; then
            signal_core TERM
            count=0
            while running && [ "$count" -lt 12 ]; do
                sleep 0.15
                count=$((count + 1))
            done
        fi
        if running; then signal_core KILL; fi
        count=0
        while running && [ "$count" -lt 20 ]; do
            sleep 0.25
            count=$((count + 1))
        done
        if running; then
            timezone_restore || true
            locale_restore || true
            return 1
        fi
    fi
    route_result=0
    restore_routes || route_result=$?
    timezone_restore || true
    locale_restore || true
    return "$route_result"
}

signal_core() {
    owned_core "$pid" && [ "$(start_ticks "$pid")" = "$ticks" ] && kill "-$1" "$pid" 2>/dev/null || true
}

competing_proxy() {
    conflict_kind=unknown
    conflict_detail=''
    tunnels=$(network ip tuntap show 2>/dev/null) || return 2
    tunnel=$(printf '%s\n' "$tunnels" | awk -F ':' -v own="$IFACE" 'NF && $1 != own { print $1; exit }') || return 2
    if [ -n "$tunnel" ]; then
        conflict_kind=tun
        conflict_detail="tun $tunnel"
        return 1
    fi
    for dump in iptables-save ip6tables-save; do
        command -v "$dump" >/dev/null || return 2
        rules=$(network "$dump" 2>/dev/null) || return 2
        detail=$(printf '%s\n' "$rules" | firewall_awk) || return 2
        if [ -n "$detail" ]; then
            conflict_kind=redirect
            firewall_family=ipv4; [ "$dump" != ip6tables-save ] || firewall_family=ipv6
            conflict_detail="$firewall_family $detail"
            return 1
        fi
    done
    if command -v nft >/dev/null; then
        rules=$(network nft list ruleset 2>/dev/null) || return 2
        if detail=$(printf '%s\n' "$rules" | firewall_awk 1); then
            [ -z "$detail" ] || conflict_detail="nftables $detail"
        elif printf '%s\n' "$rules" | grep -Eq '[[:space:]](tproxy|redirect)([[:space:];]|$)'; then
            # Keep the conservative check for unrecognized ruleset structures.
            conflict_detail=nftables
        fi
        if [ -n "$conflict_detail" ]; then
            conflict_kind=redirect
            return 1
        fi
    elif [ -d /sys/module/nf_tables ]; then
        return 2
    fi
    conflict_kind=none
    return 0
}

valid_url() { case "$1" in http://*|https://*) return 0 ;; *) return 1 ;; esac; }

fetch_error() {
    case "$1:$2" in
        124:*|137:*|143:*) reason=probe_timeout ;;
        *x509:*|*'certificate verify'*) reason=tls_failed ;;
        *'authentication failed'*|*'status code 407'*|*'invalid credentials'*) reason=auth_failed ;;
        *'no such host'*|*'lookup '*|*'resolve domain'*|*'DNS query'*|*'name resolution'*) reason=dns_failed ;;
        *'i/o timeout'*|*'deadline exceeded'*|*'timed out'*) reason=probe_timeout ;;
        *) reason=connection_failed ;;
    esac
    return 1
}

fetch() {
    # Only the fixed diagnostic code leaves this process. Discard response bodies.
    if diagnostic=$(timeout 10 "$BIN" tools fetch -c "$1" -o "$2" -- "$3" 2>&1 >/dev/null); then
        return 0
    else
        fetch_error "$?" "$diagnostic"
    fi
}

monotonic_ms() { awk '{ split($1, t, "."); printf "%.0f\n", t[1]*1000 + t[2]*10 }' /proc/uptime; }

uptime_seconds() {
    read -r uptime ignored < /proc/uptime || return 1
    printf '%s\n' "${uptime%%.*}"
}

download_cancelled() { cancelled || { [ -n "$download_dir" ] && [ -f "$download_dir/cancelled" ]; }; }

download_transfer() {
    "$BIN" tools fetch -c "$probe" -o upstream -- "$address" </dev/null &
    child=$!
    while kill -0 "$child" 2>/dev/null; do
        stop_code=0
        if download_cancelled; then stop_code=125
        elif [ "$(monotonic_ms)" -ge "$deadline" ]; then stop_code=124
        fi
        if [ "$stop_code" -ne 0 ]; then
            kill -KILL "$child" 2>/dev/null || true
            wait "$child" 2>/dev/null || true
            return "$stop_code"
        fi
        sleep 0.15
    done
    wait "$child"
}

download_probe() {
    sample=8000000
    address="https://speed.cloudflare.com/__down?bytes=$sample"
    begin=$(monotonic_ms)
    deadline=$((begin + 15000))
    if (
        exec 9>&-
        set -o pipefail
        download_transfer 2> "$probe.error" |
            {
                dd bs=1 count=1 2>/dev/null
                monotonic_ms >&7
                head -c "$sample"
                monotonic_ms >&8
            } 7> "$probe.first" 8> "$probe.end" | wc -c > "$probe.bytes"
    ); then result=0; else result=$?; fi
    if download_cancelled || [ "$result" -eq 125 ]; then reason=cancelled; return 1; fi
    read -r end < "$probe.end" || end=0
    read -r bytes < "$probe.bytes" || bytes=0
    read -r first < "$probe.first" || first=0
    if [ "$bytes" = "$sample" ] && [ "$result" -eq 0 ] && [ "$first" -ge "$begin" ] && [ "$end" -gt "$first" ]; then
        printf '%s:%s\n' "$((first - begin))" "$((end - first))" > "$probe.ms"
    elif [ "$result" -eq 0 ] || [ "$bytes" = "$((sample + 1))" ]; then
        reason=download_invalid
        return 1
    else
        fetch_error "$result" "$(cat "$probe.error")"
    fi
}

location_probe() {
    if (
        set -o pipefail
        timeout -k 0.2 8 "$BIN" tools fetch -c "$probe" -o "$1" -- 'https://get.geojs.io/v1/ip/geo.json' \
            2> "$probe.error" | head -c 4097 > "$probe.body"
    ); then result=0; else result=$?; fi
    bytes=$(wc -c < "$probe.body")
    if [ "$bytes" -gt 4096 ] || { [ "$result" -eq 0 ] && [ "$bytes" -eq 0 ]; }; then
        reason=location_invalid
        return 1
    fi
    [ "$result" -eq 0 ] || fetch_error "$result" "$(cat "$probe.error")"
}

fence() {
    if [ -f "$FENCE" ]; then cat "$FENCE"; else echo initial; fi
}

cancelled() { [ "$(fence)" != "$operation_fence" ]; }

probe_with_cancellation() {
    # A bounded fetch subprocess may finish after cancellation, but it owns no TUN
    # or policy rules. The coordinator can release the lifecycle lock immediately.
    (
        # Close inside the subprocess. mksh can otherwise preserve a copy of
        # the descriptor while applying temporary redirections to a group.
        exec 9>&-
        reason=probe_failed
        if "$@"; then
            echo response
        else
            # A previous successful stage must never be reused by a bare
            # failure such as a truncated DNS reply or an unavailable socket.
            if [ "$reason" = response ]; then reason=probe_failed; fi
            echo "$reason"
        fi
    ) > "$probe.result" &
    probe_pid=$!
    while kill -0 "$probe_pid" 2>/dev/null; do
        if cancelled; then
            kill -KILL "$probe_pid" 2>/dev/null || true
            reason=cancelled
            return 1
        fi
        sleep 0.15
    done
    reason=$(cat "$probe.result")
    [ "$reason" = response ]
}

probe_startup_link() {
    checked_url=$1
    shift
    if probe_with_cancellation "$@" "$checked_url"; then return 0; fi
    [ "$checked_url" = "$DEFAULT_CHECK_URL" ] || return 1
    case "$reason" in
        dns_failed|connection_failed|probe_timeout) ;;
        *) return 1 ;;
    esac
    cancelled && { reason=cancelled; return 1; }
    checked_url=$BACKUP_CHECK_URL
    probe_with_cancellation "$@" "$checked_url"
}

check_config() {
    timeout -k 0.2 3 "$BIN" check -c "$CONFIG" >/dev/null 2>&1 || {
        case "$?" in 124|137|143) reason=config_timeout ;; *) reason=invalid_configuration ;; esac
        return 1
    }
}

write_tun_probe_config() {
    case "$1" in
        system) dns_server='{"type":"local","tag":"probe-dns"}' ;;
        https) dns_server='{"type":"https","tag":"probe-dns","server":"1.1.1.1","path":"/dns-query","detour":"tun-check","tls":{"enabled":true,"server_name":"cloudflare-dns.com"}}' ;;
        *) return 1 ;;
    esac
    printf '{"log":{"disabled":true},"dns":{"servers":[%s]},"route":{"default_domain_resolver":"probe-dns"},"outbounds":[{"type":"direct","tag":"tun-check","bind_interface":"lvcproxy0"}]}\n' "$dns_server" > "$probe"
}

tun_probe() {
    write_tun_probe_config system || { reason=io; return 1; }
    if fetch "$probe" tun-check "$1"; then return 0; fi
    # The backup target is an IP literal and already bypasses DNS.
    [ "$1" != "$BACKUP_CHECK_URL" ] || return 1
    case "$reason" in
        dns_failed|connection_failed|probe_timeout) ;;
        *) return 1 ;;
    esac
    cancelled && { reason=cancelled; return 1; }
    # A resolver may return an unusable address without a DNS error.
    # The HTTPS resolver and the request both stay on the verified interface.
    write_tun_probe_config https || { reason=io; return 1; }
    fetch "$probe" tun-check "$1"
}

location_tun_ready() {
    current_session && [ "$(cat start.epoch 2>/dev/null)" = "$operation_fence" ] && running && route_ready
}

fetch_tun_location() {
    write_tun_probe_config system || { reason=io; return 1; }
    if location_probe tun-check; then return 0; fi
    case "$reason" in
        dns_failed|connection_failed|probe_timeout) ;;
        *) return 1 ;;
    esac
    cancelled && { reason=cancelled; return 1; }
    location_tun_ready || { reason=location_route_changed; return 1; }
    write_tun_probe_config https || { reason=io; return 1; }
    location_probe tun-check
}

lookup_location() {
    case "$1" in
        tun|tun-sync)
            location_tun_ready || fail location_route_unverified
            location_session=$session
            if [ "$1" = tun-sync ]; then capture_region_options; fi
            fetched=0
            fetch_tun_location || fetched=1
            cancelled && fail cancelled
            location_tun_ready && [ "$session" = "$location_session" ] || fail location_route_changed
            if [ "$1" = tun-sync ]; then
                watch_session=$location_session
                if [ "$fetched" -eq 0 ]; then observed=ready; else observed=lookup_failed; fi
                apply_region_sample "$probe.body" "$observed" || fail busy
                cancelled && fail cancelled
                location_tun_ready && [ "$session" = "$location_session" ] || fail location_route_changed
            fi
            [ "$fetched" -eq 0 ] || fail "$reason"
            ;;
        profile)
            cat > "$probe"
            if current_session || running; then fail location_route_changed; fi
            location_probe upstream || fail "$reason"
            cancelled && fail cancelled
            if current_session || running; then fail location_route_changed; fi
            ;;
        *) fail invalid_configuration ;;
    esac
    encoded=$(base64 "$probe.body" | tr -d '\r\n')
    [ -n "$encoded" ] || fail location_invalid
    printf 'proxy_location=%s\nproxy=located\n' "$encoded"
}

health_state() {
    if [ -f "$HEALTH" ] && IFS=' ' read -r health_code health_time < "$HEALTH"; then
        case "$health_code" in
            healthy|health_dns_failed|health_probe_failed|health_conflict|health_conflict_unknown)
                printf 'proxy=%s\n' "$health_code"
                case "$health_time" in *[!0-9]*|'') ;; *) printf 'proxy_health_at=%s\n' "$health_time" ;; esac
                return
                ;;
        esac
    fi
    echo proxy=routed
}

record_health() {
    printf '%s %s\n' "$1" "$(date +%s)" > "$HEALTH.tmp" && mv -f -- "$HEALTH.tmp" "$HEALTH"
}

check_health_link() {
    # The caller releases session.lock before any request. A stop or node
    # switch can proceed while the check is waiting on a remote server.
    if [ -z "$1" ]; then return 0; fi
    dns_targets=$(cat "$ROUTER_DNS" 2>/dev/null || true)
    dns_network=$(cat "$ROUTER_DNS_NETWORK" 2>/dev/null || true)
    probe=$(mktemp health-probe.XXXXXX) || return 0
    if probe_with_cancellation tun_probe "$1"; then
        health_result=healthy
        if [ -n "$dns_targets" ] && [ "$dns_targets" != none ] && ! probe_with_cancellation router_dns_reply; then
            health_result=health_dns_failed
        fi
    elif [ "$reason" = dns_failed ]; then
        health_result=health_dns_failed
    else
        health_result=health_probe_failed
    fi
    rm -f -- "$probe" "$probe.result"
    exec 9>session.lock
    if flock -xn 8 8>&9 && ! cancelled && current_session && [ "$session" = "$2" ] &&
        [ "$dns_targets" = "$(cat "$ROUTER_DNS" 2>/dev/null || true)" ] &&
        [ "$dns_network" = "$(cat "$ROUTER_DNS_NETWORK" 2>/dev/null || true)" ] &&
        [ "$(cat "$READY" 2>/dev/null)" = "$2" ] && running; then
        record_health "$health_result" || true
    fi
}

# LONGVC_TIMEZONE_CONTROL

[ "$(id -u)" = 0 ] || fail no_root
action=${1:-}
if [ "$action" = fence ]; then fence; exit 0; fi
if [ "$action" = stop ]; then
    stop_fence=$(cat /proc/sys/kernel/random/uuid) || fail io
    fence_temp=$(mktemp fence.XXXXXX) || fail io
    printf '%s\n' "$stop_fence" > "$fence_temp" && mv -f -- "$fence_temp" "$FENCE" || fail io
fi
for tool in timeout flock ip awk sort sha256sum; do
    command -v "$tool" >/dev/null || fail unsupported
done
if [ "$action" = timezone-watch ]; then
    timezone_watch "${2:-}" "${3:-}"
    exit 0
fi
if [ "$action" = watch ]; then
    next_health=0
    health_tick=0
    recovery_attempt=0
    delay=3
    while current_session && [ "$session" = "$2" ]; do
        sleep "$delay"
        if [ -f start.owner ] && IFS=' ' read -r owner owner_ticks < start.owner &&
            [ -n "$owner_ticks" ] && [ "$(start_ticks "$owner")" = "$owner_ticks" ]; then continue; fi
        exec 9>session.lock
        if flock -xn 8 8>&9 && current_session && [ "$session" = "$2" ]; then
            requested=0
            if [ -f start.epoch ] && [ "$(fence)" != "$(cat start.epoch)" ]; then requested=1; fi
            if [ "$requested" = 1 ] || [ ! -f "$READY" ] || ! running; then
                if stop_core; then
                    if [ "$requested" = 1 ]; then rm -f -- last_recovery; else echo crash_recovered > last_recovery; fi
                    exit 0
                fi
                recovery_attempt=$((recovery_attempt + 1))
                if [ "$recovery_attempt" -ge 5 ]; then echo recovery_unverified > last_recovery; exit 0; fi
                echo recovery_retrying > last_recovery
                delay=$((1 << (recovery_attempt - 1)))
                exec 9>&-
                continue
            fi
            if [ "$next_health" -eq 0 ]; then
                operation_fence=$(cat start.epoch 2>/dev/null || fence)
                network_check=0
                competing_proxy || network_check=$?
                if ! route_ready; then
                    record_health route_unverified
                elif [ "$network_check" -eq 1 ]; then
                    record_health health_conflict
                elif [ "$network_check" -eq 2 ]; then
                    record_health health_conflict_unknown
                else
                    if [ -f "$ROUTER_DNS" ]; then
                        { recover_router_dns_rebind && router_dns_rules add; } || true
                    fi
                    if [ "$health_tick" -eq 0 ] && [ -s "$HEALTH_URL" ]; then
                        url=$(cat "$HEALTH_URL" 2>/dev/null || true)
                        exec 9>&-
                        check_health_link "$url" "$2"
                    elif [ -f "$HEALTH" ] && grep -Eq '^(route_unverified|health_conflict(_unknown)?) ' "$HEALTH"; then
                        rm -f -- "$HEALTH"
                    fi
                fi
                health_tick=$(((health_tick + 1) % 4))
            fi
            next_health=$(((next_health + 1) % 5))
        fi
        exec 9>&-
    done
    exit 0
fi

if [ "$action" != status ] && [ "$action" != location ]; then
    exec 9>session.lock
    # Explicit duplication lets Android mksh pass the lock descriptor to Toybox.
    case "$action" in
        # Region synchronization or another verified recovery may hold this lock.
        stop) timeout -k 0.2 16 flock -x 8 8>&9 || fail stop_pending ;;
        switch-stop) timeout -k 0.2 16 flock -x 8 8>&9 || fail busy ;;
        *) timeout -k 0.2 6 flock -x 8 8>&9 || fail busy ;;
    esac
fi
case "$action" in
    status)
        timezone_status
        if [ -f "$ROUTER_DNS" ] && current_session && [ "$(cat "$READY" 2>/dev/null)" = "$session" ]; then
            if [ "$(cat "$ROUTER_DNS_REBIND" 2>/dev/null)" = "$session" ]; then echo proxy_router_dns_rebind=ready; fi
            if [ -f "$ROUTER_DNS_PENDING" ] || ! router_dns_rules check; then echo proxy_router_dns=unverified
            elif [ "$(cat "$ROUTER_DNS" 2>/dev/null)" = none ]; then echo proxy_router_dns=standby
            else echo proxy_router_dns=forwarded
            fi
            if IFS= read -r router_targets < "$ROUTER_DNS" && valid_router_dns "$router_targets"; then
                printf 'proxy_router_dns_targets=%s\n' "$router_targets"
            fi
            if [ -f "$ROUTER_DNS_NETWORK" ] && IFS= read -r router_network < "$ROUTER_DNS_NETWORK"; then
                printf 'proxy_router_dns_network=%s\n' "$router_network"
            fi
        fi
        if [ "${2:-}" = blockers ] && [ -f "$START_FAILURE" ] &&
            IFS=' ' read -r failure_phase failure_code failure_time failure_extra < "$START_FAILURE" &&
            [ -z "$failure_extra" ]; then
            printf 'proxy_start_failure=%s %s %s\n' "$failure_phase" "$failure_code" "$failure_time"
        fi
        if current_session && [ -f start.epoch ] && [ "$(fence)" != "$(cat start.epoch 2>/dev/null)" ]; then
            recovery=$(cat last_recovery 2>/dev/null || true)
            case "$recovery" in recovery_retrying|recovery_unverified) echo "proxy=$recovery" ;; *) echo proxy=stop_pending ;; esac
            exit 0
        fi
        if running; then
            case "${2:-}" in
                session|blockers) if current_session; then printf 'proxy_session=%s\n' "$session"; fi ;;
            esac
            if route_ready; then
                if policy_overrides; then echo proxy_policy=partial; fi
                health_state
            else
                echo proxy=route_unverified
            fi
        else
            read_network_snapshot || fail route_unavailable
            recovery=$(cat last_recovery 2>/dev/null || true)
            case "$recovery" in recovery_retrying|recovery_unverified|crash_recovered) echo "proxy=$recovery"; exit 0 ;; esac
            if has_routes || current_session || [ -f "$ROUTER_DNS" ] || [ -f "$ROUTER_DNS_PENDING" ]; then
                echo proxy=residue
            else
                if [ "${2:-}" = blockers ]; then
                    competing_proxy || true
                    printf 'proxy_blocker=%s\n' "$conflict_kind"
                    if [ -n "$conflict_detail" ]; then printf 'proxy_blocker_detail=%s\n' "$conflict_detail"; fi
                fi
                echo proxy=stopped
            fi
        fi
        ;;
    start)
        timezone_recover_if_inactive || true
        operation_fence=${2:-$(fence)}
        cancelled && fail cancelled
        running && fail already_running
        restore_router_dns || fail recovery_unverified
        router_dns_address=${6:-}
        case "$router_dns_address" in
            ''|none) ;;
            *) valid_router_dns "$router_dns_address" || fail invalid_configuration ;;
        esac
        router_dns_network=${7:-}
        if [ -n "$router_dns_network" ]; then
            case "$router_dns_network" in *[!0-9]*) fail invalid_configuration ;; esac
            [ "${#router_dns_network}" -le 20 ] || fail invalid_configuration
        fi
        [ -c /dev/tun ] && command -v ip >/dev/null || fail unsupported
        read_network_snapshot || fail route_unavailable
        cancelled && fail cancelled
        has_routes && fail route_busy
        if competing_proxy; then :; elif [ "$?" -eq 1 ]; then fail "competing_$conflict_kind"; else fail conflict_unknown; fi
        cancelled && fail cancelled
        IFS= read -r url || fail invalid_configuration
        probe=$(mktemp probe.XXXXXX) || fail io
        startup=''
        trap 'rm -f -- "$CONFIG" "$probe" "$probe.result" ${startup:+"$startup"}' EXIT
        IFS= read -r upstream || fail invalid_configuration
        case "${4:-}" in
            ''|normal) ;;
            prechecked) [ -n "$url" ] && [ -z "$upstream" ] || fail invalid_configuration ;;
            *) fail invalid_configuration ;;
        esac
        token=${5:-}
        if [ -z "$token" ]; then
            token=$(cat /proc/sys/kernel/random/uuid) || fail io
        else
            printf '%s\n' "$token" | grep -Eq '^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$' || fail invalid_configuration
        fi
        cat > "$CONFIG"
        start_phase=config
        probe_with_cancellation check_config || fail "$reason"
        checked_url=$url
        if [ -n "$url" ]; then
            start_phase=upstream
            valid_url "$url" || fail invalid_configuration
            if [ "${4:-}" != prechecked ]; then
                printf '%s\n' "$upstream" > "$probe"
                unset upstream
                probe_startup_link "$url" fetch "$probe" upstream || fail "$reason"
            fi
        fi
        cancelled && fail cancelled
        start_phase=routes
        rm -f -- "$ROUTES" "$OWNED4" "$OWNED6" "$READY" last_recovery "$HEALTH" "$HEALTH_URL"
        context=$(session_context) || fail io
        printf '%s\n' "$token" > "$MODE" && printf '%s\n' "$operation_fence" > start.epoch || fail io
        printf '%s %s\n' "$context" "$token" > "$SESSION.tmp" && mv -f -- "$SESSION.tmp" "$SESSION" || fail io
        printf '%s %s\n' "$$" "$(start_ticks "$$")" > start.owner || fail io
        startup=$(mktemp startup.XXXXXX) || fail io
        nohup sh "$0" watch "$token" </dev/null 9>&- >/dev/null 2>&1 &
        nohup "$BIN" run -c "$CONFIG" </dev/null 9>&- >/dev/null 2>"$startup" &
        child=$!
        startup_begin=$(uptime_seconds) || { stop_core || fail recovery_unverified; fail io; }
        startup_deadline=$((startup_begin + 10))
        startup_failure=start_device_timeout
        policy_installed=0
        while [ "$(uptime_seconds)" -lt "$startup_deadline" ]; do
            if cancelled; then stop_core || fail recovery_unverified; fail cancelled; fi
            if ! kill -0 "$child" 2>/dev/null; then startup_failure=start_core_exited; break; fi
            if [ "$policy_installed" = 0 ] && owned_core "$child" && read_network && route_coverage; then
                initial_policy=0
                initial_policy_status || initial_policy=$?
                case "$initial_policy" in
                    0)
                        if [ -n "$router_dns_address" ]; then
                            start_phase=dns
                            # Verify the resolver before moving app traffic away from
                            # the router that issued the existing Fake-IP answers.
                            reason=router_dns_rules_failed
                            if { [ "$router_dns_address" != none ] && ! probe_with_cancellation router_dns_reply; } ||
                               ! start_router_dns; then
                                [ "$reason" != response ] || reason=router_dns_rules_failed
                                stop_core || fail recovery_unverified
                                cancelled && fail cancelled
                                fail router_dns_failed "$reason"
                            fi
                            start_phase=routes
                            # A cold DNS handshake should not consume the time
                            # available to install and verify Android policy rules.
                            route_start=$(uptime_seconds) || { stop_core || fail recovery_unverified; fail io; }
                            startup_deadline=$((route_start + 6))
                            if ! owned_core "$child" || ! read_network || ! route_coverage ||
                                ! initial_policy_status; then
                                startup_failure=start_route_timeout
                                break
                            fi
                        fi
                        if cancelled; then stop_core || fail recovery_unverified; fail cancelled; fi
                        if ! install_policy_rules; then startup_failure=start_policy_failed; break; fi
                        policy_installed=1
                        startup_failure=start_route_timeout
                        ;;
                    1)
                        # sing-tun installs this IPv6 output rule after bringing
                        # up the link and adding routes. Re-read the whole snapshot.
                        startup_failure=start_aux_timeout
                        ;;
                    *) startup_failure=start_rule_conflict; break ;;
                esac
            fi
            if [ "$policy_installed" = 1 ] && owned_core "$child" && route_layout; then
                ticks=$(start_ticks "$child")
                if [ -z "$ticks" ]; then startup_failure=start_core_exited; break; fi
                if ! { printf '%s %s\n' "$child" "$ticks" > "$STATE.tmp" && mv -f -- "$STATE.tmp" "$STATE" &&
                    printf '%s\n' "$scoped4" > "$OWNED4.tmp" && mv -f -- "$OWNED4.tmp" "$OWNED4" &&
                    printf '%s\n' "$scoped6" > "$OWNED6.tmp" && mv -f -- "$OWNED6.tmp" "$OWNED6" &&
                    route_digest > "$ROUTES.tmp" && mv -f -- "$ROUTES.tmp" "$ROUTES"; }; then
                    stop_core || fail recovery_unverified
                    fail io
                fi
                if [ -n "$url" ]; then
                    start_phase=tun
                    if ! probe_startup_link "$checked_url" tun_probe; then
                        cause=$reason
                        stop_core || fail recovery_unverified
                        cancelled && fail cancelled
                        fail tun_probe_failed "$cause"
                    fi
                    start_phase=routes
                    if ! route_layout || ! owned_core "$child"; then
                        stop_core || fail recovery_unverified
                        cancelled && fail cancelled
                        fail tun_probe_failed route_unverified
                    fi
                fi
                if cancelled; then stop_core || fail recovery_unverified; fail cancelled; fi
                if ! owned_core "$child" || [ "$(start_ticks "$child")" != "$ticks" ]; then
                    startup_failure=start_core_exited
                    break
                fi
                if [ "${3:-manual}" = monitor ] && [ -n "$checked_url" ]; then
                    printf '%s\n' "$checked_url" > "$HEALTH_URL" || { stop_core || fail recovery_unverified; fail io; }
                fi
                if cancelled; then stop_core || fail recovery_unverified; fail cancelled; fi
                if ! { printf '%s\n' "$token" > "$READY.tmp" && mv -f -- "$READY.tmp" "$READY"; }; then
                    stop_core || fail recovery_unverified
                    fail io
                fi
                rm -f -- "$START_FAILURE" || true
                start_timezone_watch
                printf 'proxy_session=%s\n' "$token"
                if [ -z "$url" ]; then echo proxy=routed
                elif [ "$checked_url" != "$url" ]; then echo proxy=verified_fallback
                else echo proxy=verified
                fi
                exit 0
            fi
            sleep 0.25
        done
        if [ "$startup_failure" = start_core_exited ] && grep -Eiq 'permission denied|operation not permitted' "$startup"; then
            startup_failure=permission_failed
        fi
        stop_core || fail recovery_unverified
        cancelled && fail cancelled
        fail "$startup_failure"
        ;;
    stop)
        stop_core || fail recovery_unverified
        rm -f -- last_recovery
        echo proxy=stopped
        ;;
    switch-stop)
        operation_fence=${2:-}
        cancelled && fail cancelled
        current_session && [ "$session" = "${3:-}" ] && running || fail switch_unavailable
        stop_core || fail recovery_unverified
        echo proxy=stopped
        ;;
    router-dns-rebind)
        operation_fence=${2:-}
        cancelled && fail cancelled
        current_session && [ "$session" = "${3:-}" ] && running && route_ready &&
            [ "$(cat start.epoch 2>/dev/null)" = "$operation_fence" ] &&
            [ "$(cat "$ROUTER_DNS_REBIND" 2>/dev/null)" = "$session" ] &&
            [ -s "$ROUTER_DNS" ] || fail router_dns_unavailable
        case "${5:-}" in ''|*[!0-9]*) fail invalid_configuration ;; esac
        [ "${#5}" -le 20 ] || fail invalid_configuration
        recorded_network=$(cat "$ROUTER_DNS_NETWORK" 2>/dev/null || echo legacy)
        [ "$recorded_network" = "${6:-}" ] || fail router_dns_unavailable
        if [ "${4:-}" != none ]; then valid_router_dns "${4:-}" || fail invalid_configuration; fi
        competing_proxy || fail router_dns_unavailable
        if [ "$4" != none ]; then
            probe=$(mktemp probe.XXXXXX) || fail io
            trap 'rm -f -- "$probe" "$probe.result"' EXIT
            probe_with_cancellation router_dns_reply || {
                cancelled && fail cancelled
                fail router_dns_rebind_failed
            }
        fi
        rebind_router_dns "$4" "$5" || {
            cancelled && fail cancelled
            recover_router_dns_rebind && router_dns_rules add || true
            fail router_dns_rebind_failed
        }
        echo proxy=router_dns_updated
        ;;
    timezone)
        case "${2:-}" in
            on)
                if [ ! -f "$TZ_SWITCH" ]; then
                    revision=$(cat /proc/sys/kernel/random/uuid) || fail timezone_apply_failed
                    printf '%s\n' "$revision" > "$TZ_SWITCH.tmp" &&
                        mv -f -- "$TZ_SWITCH.tmp" "$TZ_SWITCH" || fail timezone_apply_failed
                    timezone_state waiting
                fi
                start_timezone_watch
                echo proxy=timezone_on
                ;;
            off)
                rm -f -- "$TZ_SWITCH" || fail timezone_restore_failed
                timezone_restore || fail timezone_restore_failed
                rm -f -- "$TZ_STATUS"
                echo proxy=timezone_off
                ;;
            recover)
                timezone_recover_if_inactive || fail timezone_restore_failed
                echo proxy=timezone_checked
                ;;
            *) fail invalid_configuration ;;
        esac
        ;;
    locale)
        case "${2:-}" in
            on)
                if [ ! -f "$LOCALE_SWITCH" ]; then
                    revision=$(cat /proc/sys/kernel/random/uuid) || fail timezone_apply_failed
                    printf '%s\n' "$revision" > "$LOCALE_SWITCH.tmp" &&
                        mv -f -- "$LOCALE_SWITCH.tmp" "$LOCALE_SWITCH" || fail timezone_apply_failed
                    locale_state waiting
                fi
                start_timezone_watch
                echo proxy=timezone_on
                ;;
            off)
                rm -f -- "$LOCALE_SWITCH" || fail timezone_restore_failed
                locale_restore || fail timezone_restore_failed
                rm -f -- "$LOCALE_STATUS"
                echo proxy=timezone_off
                ;;
            *) fail invalid_configuration ;;
        esac
        ;;
    test|verify|download|location)
        if [ "$action" = test ] || [ "$action" = verify ]; then
            IFS= read -r url && valid_url "$url" || fail invalid_configuration
        fi
        probe=$(mktemp probe.XXXXXX) || fail io
        trap 'rm -f -- "$probe" "$probe.result" "$probe.bytes" "$probe.error" "$probe.first" "$probe.end" "$probe.ms" "$probe.body"' EXIT
        operation_fence=${2:-$(fence)}
        cancelled && fail cancelled
        if [ "$action" = verify ]; then
            running && route_ready || fail route_unverified
            if ! probe_with_cancellation tun_probe "$url" || ! route_ready || ! running; then
                cancelled && fail cancelled
                fail tun_probe_failed
            fi
            echo proxy=verified
        elif [ "$action" = download ]; then
            download_dir=''
            if [ -n "${3:-}" ]; then
                case "$3" in *[!0-9a-f-]*) fail invalid_configuration ;; esac
                [ "${#3}" -eq 36 ] || fail invalid_configuration
                download_dir="download-$3"
                [ -d "$download_dir" ] && [ ! -L "$download_dir" ] || fail invalid_configuration
            fi
            download_cancelled && fail cancelled
            cat > "$probe"
            download_probe || fail "$reason"
            download_cancelled && fail cancelled
            printf 'proxy_speed=%s\n' "$(cat "$probe.ms")"
            echo proxy=downloaded
        elif [ "$action" = location ]; then
            lookup_location "${3:-profile}"
        else
            cat > "$probe"
            if [ "${3:-}" = startup ]; then
                probe_startup_link "$url" fetch "$probe" upstream || fail "$reason"
                if [ "$checked_url" != "$url" ]; then echo proxy=response_fallback; exit 0; fi
            else
                probe_with_cancellation fetch "$probe" upstream "$url" || fail "$reason"
            fi
            echo proxy=response
        fi
        ;;
    *) fail invalid_action ;;
esac
