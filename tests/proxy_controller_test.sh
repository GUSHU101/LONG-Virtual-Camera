#!/usr/bin/env bash
set -euo pipefail

root=$(mktemp -d)
trap 'if [[ -n ${fixture_pid:-} ]]; then kill "$fixture_pid" 2>/dev/null || true; fi; rm -rf -- "$root"' EXIT
mkdir "$root/bin"
launcher=lsposed-module/app/src/main/proxy/longvc-proxy.sh
sed -e "s|/data/cr/proxy|$root|g" \
    -e 's|/dev/tun|/dev/null|' \
    -e "s|^export PATH=.*|export PATH=\"$root/bin:\$PATH\"|" "$launcher" | \
    sed -e '/# LONGVC_ROUTE_CHECKER/r lsposed-module/app/src/main/proxy/route-check.awk' \
        -e '/# LONGVC_ROUTE_CHECKER/d' \
        -e '/# LONGVC_FIREWALL_CHECKER/r lsposed-module/app/src/main/proxy/firewall-check.awk' \
        -e '/# LONGVC_FIREWALL_CHECKER/d' \
        -e '/# LONGVC_TIMEZONE_CONTROL/r lsposed-module/app/src/main/proxy/timezone.sh' \
        -e '/# LONGVC_TIMEZONE_CONTROL/d' > "$root/control.sh"

cat > "$root/bin/id" <<'SH'
#!/bin/sh
echo 0
SH
cat > "$root/bin/ip" <<'SH'
#!/bin/sh
case "$*" in
    '-4 rule show')
        [ "${NETWORK:-}" != unavailable ] || exit 13
        if [ "${NETWORK:-}" = transient ] && [ ! -e "$FIXTURE/netlink-retried" ]; then
            : > "$FIXTURE/netlink-retried"
            exit 13
        fi
        [ ! -f "$FIXTURE/netlink-failed" ] || exit 13
        [ "${NETWORK:-}" != rule ] || echo '8854: from all lookup main'
        [ ! -f "$FIXTURE/rules4" ] || cat "$FIXTURE/rules4"
        ;;
    '-6 rule show')
        echo '0: from all lookup local'
        [ ! -f "$FIXTURE/rules6" ] || cat "$FIXTURE/rules6"
        ;;
    '-4 route show table 39761')
        [ "${NETWORK:-}" != route ] || echo 'default dev another-tun'
        case "${NETWORK:-}" in
            ready|shadowed|down) cat "$FIXTURE/coverage4" ;;
            partial) head -n 1 "$FIXTURE/coverage4" ;;
        esac
        ;;
    '-6 route show table 39761')
        case "${NETWORK:-}" in ready|shadowed|down|partial) cat "$FIXTURE/coverage6"; exit 0 ;; esac
        echo 'Error: ipv6: FIB table does not exist.' >&2
        exit 2
        ;;
    '-o link show')
        [ "${NETWORK:-}" != link ] || echo '7: lvcproxy0: <UP> mtu 1400'
        case "${NETWORK:-}" in
            ready|shadowed|partial) echo '7: lvcproxy0: <UP,LOWER_UP> mtu 1400' ;;
            down) echo '7: lvcproxy0: <LOWER_UP> mtu 1400' ;;
        esac
        ;;
    '-4 route get '*|'-6 route get '*)
        if [ "${NETWORK:-}" = shadowed ] && [ "$4" = 203.0.113.1 ]; then
            echo "$4 dev eth0"
        else
            echo "$4 dev lvcproxy0"
        fi
        ;;
    '-4 rule del pref '*|'-6 rule del pref '*)
        family=$1
        priority=$5
        shift 5
        source="$FIXTURE/rules${family#-}"
        awk -v line="$priority: $*" '{ raw=$0; gsub(/ \[detached\]| \[unresolved\]/, ""); if ($0!=line) print raw }' "$source" > "$source.tmp"
        mv "$source.tmp" "$source"
        ;;
    'tuntap show')
        [ "${NETWORK:-}" != unreadable_firewall ] || exit 13
        if [ "${NETWORK:-}" = foreign_tun ]; then echo 'vpn-test: tun'; fi
        ;;
    *) exit 2 ;;
esac
SH
chmod +x "$root/bin/id" "$root/bin/ip"
cat > "$root/bin/iptables-save" <<'SH'
#!/bin/sh
case "${NETWORK:-}" in
    unreadable_tables) exit 13 ;;
    redirect|redirect6)
        case "$NETWORK:${0##*/}" in redirect:iptables-save|redirect6:ip6tables-save) ;; *) exit 0 ;; esac
        cat <<'RULES'
*mangle
:PREROUTING ACCEPT [0:0]
:relay - [0:0]
:box-external - [0:0]
-A PREROUTING -j relay
-A relay -g box-external
-A box-external -j TPROXY --on-port 31001
COMMIT
RULES
        ;;
    orphan|comment|incomplete)
        cat <<'RULES'
*nat
:OUTPUT ACCEPT [0:0]
:detached - [0:0]
-A detached -p tcp -j REDIRECT --to-ports 31001
RULES
        if [ "$NETWORK" = comment ]; then
            printf '%s\n' '-A OUTPUT -m comment --comment "mentions -j TPROXY and \"quoted\" text" -j ACCEPT'
        fi
        if [ "$NETWORK" != incomplete ]; then echo COMMIT; fi
        ;;
esac
SH
cp "$root/bin/iptables-save" "$root/bin/ip6tables-save"
cat > "$root/bin/nft" <<'SH'
#!/bin/sh
[ -z "${NFT_RULES:-}" ] || printf '%s\n' "$NFT_RULES"
SH
chmod +x "$root/bin/iptables-save" "$root/bin/ip6tables-save" "$root/bin/nft"
cat > "$root/bin/iptables" <<'SH'
#!/bin/sh
action=$5
case "$action" in
    -S) exit 0 ;;
    -I) shift 6; [ "$1" = 1 ] || exit 2; shift ;;
    -C|-D) shift 6 ;;
    *) exit 2 ;;
esac
[ "$1" = -p ] && [ "$3" = -d ] || exit 2
case "$4" in 192.168.1.1|192.168.1.2|192.168.1.3) ;; *) exit 2 ;; esac
rule="$FIXTURE/router-rule.$4.$2"
case "$action" in
    -I) [ "${FAIL_ROUTER_TCP:-}:$2" != 1:tcp ] || exit 2; : > "$rule" ;;
    -C) [ -f "$rule" ] ;;
    -D) rm -f "$rule" ;;
esac
SH
chmod +x "$root/bin/iptables"
bash -n "$launcher"
export FIXTURE="$root"
control() { bash "$root/control.sh" "$@"; }

(
    source <(sed '/^action=/,$d' "$root/control.sh")
    operation_fence=$(fence)
    probe="$FIXTURE/probe-result"
    reason=response
    if probe_with_cancellation false; then exit 1; fi
    [[ $reason == probe_failed ]]
    probe_with_cancellation true
    [[ $reason == response ]]
)

(
    source <(sed '/^action=/,$d' "$root/control.sh")
    router_dns_address=192.168.1.1,192.168.1.2
    router_dns_network=432902426637
    token=test-session
    operation_fence=$(fence)
    ! valid_router_dns 192.168.999.1
    ! valid_router_dns 1.1.1.1
    ! valid_router_dns 192.168.01.1
    ! valid_router_dns 192.168.1.1,192.168.1.1
    ! valid_router_dns 192.168.1.1,192.168.1.2,192.168.1.3,192.168.1.4
    valid_router_dns "$router_dns_address"
    (
        router_dns_address=none
        start_router_dns
        [[ $(cat "$ROUTER_DNS") == none && $(cat "$ROUTER_DNS_REBIND") == "$token" ]]
        ! compgen -G 'router-rule.*' >/dev/null
        restore_router_dns
    )
    if FAIL_ROUTER_TCP=1 start_router_dns; then exit 1; fi
    [[ -f "$ROUTER_DNS" && -f router-rule.192.168.1.1.udp && ! -f router-rule.192.168.1.1.tcp ]]
    restore_router_dns
    [[ ! -e "$ROUTER_DNS" && ! -e "$ROUTER_DNS_NETWORK" && ! -e router-rule.192.168.1.1.udp ]]
    start_router_dns
    [[ $(cat "$ROUTER_DNS_NETWORK") == "$router_dns_network" ]]
    router_dns_rules check
    rm router-rule.192.168.1.2.tcp
    if router_dns_rules check; then exit 1; fi
    router_dns_rules add
    router_dns_rules check
    if FAIL_ROUTER_TCP=1 rebind_router_dns 192.168.1.2,192.168.1.3 510000000000; then exit 1; fi
    [[ -f router-rule.192.168.1.3.udp && -f "$ROUTER_DNS_PENDING" ]]
    recover_router_dns_rebind
    router_dns_rules check
    [[ ! -e router-rule.192.168.1.3.udp && ! -e "$ROUTER_DNS_PENDING" ]]
    rebind_router_dns 192.168.1.2,192.168.1.3 510000000000
    [[ $(cat "$ROUTER_DNS_NETWORK") == 510000000000 ]]
    [[ ! -e router-rule.192.168.1.1.udp && ! -e router-rule.192.168.1.1.tcp ]]
    [[ -f router-rule.192.168.1.2.tcp && -f router-rule.192.168.1.3.tcp ]]
    rebind_router_dns none 520000000000
    [[ $(cat "$ROUTER_DNS") == none && $(cat "$ROUTER_DNS_NETWORK") == 520000000000 ]]
    ! compgen -G 'router-rule.*' >/dev/null
    rebind_router_dns 192.168.1.1 530000000000
    restore_router_dns
    [[ ! -e "$ROUTER_DNS" && ! -e "$ROUTER_DNS_NETWORK" && ! -e "$ROUTER_DNS_PENDING" ]]
    ! compgen -G 'router-rule.*' >/dev/null
)

initial_policy_snapshot() (
    source <(sed '/^action=/,$d' "$root/control.sh")
    scoped4=$1
    scoped6=$2
    initial_policy_status
)

# Routes can be fully populated while sing-tun's IPv6 output rule is still pending.
ipv6_aux='32765: from all oif lvcproxy0 lookup 39761'
[[ $(initial_policy_snapshot '' '' || printf '%s' "$?") == 1 ]]
initial_policy_snapshot '' "$ipv6_aux"
[[ $(initial_policy_snapshot '8850: from all lookup main' '' || printf '%s' "$?") == 2 ]]
[[ $(initial_policy_snapshot '' "$ipv6_aux"$'\n8850: from all lookup main' || printf '%s' "$?") == 2 ]]

[[ $(control status) == proxy=stopped ]]
[[ $(control stop) == proxy=stopped ]]
[[ $(NETWORK=unavailable control status || true) == proxy=route_unavailable ]]
[[ $(NETWORK=transient control status) == proxy=stopped ]]
[[ $(NETWORK=unreadable_firewall control start </dev/null || true) == proxy=conflict_unknown ]]
[[ $(NETWORK=unreadable_tables control start </dev/null || true) == proxy=conflict_unknown ]]
[[ $(NETWORK=redirect control start </dev/null || true) == proxy=competing_redirect ]]
[[ $(NETWORK=redirect6 control start </dev/null || true) == proxy=competing_redirect ]]
[[ $(NETWORK=foreign_tun control start </dev/null || true) == proxy=competing_tun ]]
[[ $(NETWORK=redirect control status blockers) == $'proxy_blocker=redirect\nproxy_blocker_detail=ipv4 mangle PREROUTING box-external TPROXY\nproxy=stopped' ]]
[[ $(NETWORK=redirect6 control status blockers) == $'proxy_blocker=redirect\nproxy_blocker_detail=ipv6 mangle PREROUTING box-external TPROXY\nproxy=stopped' ]]
nft_fixture() {
    printf 'table inet fixture {\n chain output {\n  type nat hook output priority dstnat; policy accept;\n  %s\n }\n chain orphan {\n  tcp dport 8888 redirect to :18080\n }\n}\n' "$1"
}
[[ $(NFT_RULES="$(nft_fixture 'counter')" control status blockers) == $'proxy_blocker=none\nproxy=stopped' ]]
[[ $(NFT_RULES="$(nft_fixture 'jump orphan')" control status blockers) == $'proxy_blocker=redirect\nproxy_blocker_detail=nftables inet fixture output orphan redirect\nproxy=stopped' ]]
[[ $(NETWORK=foreign_tun control status blockers) == $'proxy_blocker=tun\nproxy_blocker_detail=tun vpn-test\nproxy=stopped' ]]
[[ $(NETWORK=unreadable_tables control status blockers) == $'proxy_blocker=unknown\nproxy=stopped' ]]
[[ $(NETWORK=incomplete control start </dev/null || true) == proxy=conflict_unknown ]]
for state in orphan comment; do
    [[ $(NETWORK=$state control status blockers) == $'proxy_blocker=none\nproxy=stopped' ]]
    [[ $(NETWORK=$state control start </dev/null || true) == proxy=invalid_configuration ]]
done
[[ $(control status blockers) == $'proxy_blocker=none\nproxy=stopped' ]]
for state in rule route link; do
    [[ $(NETWORK=$state control status) == proxy=residue ]]
    [[ $(NETWORK=$state control stop || true) == proxy=recovery_unverified ]]
done

exec 9>"$root/session.lock"
flock -x 8 8>&9
[[ $(control status 9>&- || true) == proxy=stopped ]]
[[ $(control start 9>&- </dev/null || true) == proxy=busy ]]
exec 9>&-
[[ $(control status) == proxy=stopped ]]

# Execute real process ownership checks against an isolated, inert executable.
cat > "$root/fixture.c" <<'C'
#include <string.h>
#include <stdlib.h>
#include <stdio.h>
#include <unistd.h>
int main(int argc, char **argv) {
    if (argc > 1 && !strcmp(argv[1], "check")) {
        if (getenv("STALL_CHECK")) {
            FILE *flag = fopen("check-stalled", "w");
            if (flag) fclose(flag);
            sleep(9);
        }
        return 0;
    }
    if (argc > 1 && !strcmp(argv[1], "tools")) {
        const char *startup_probe = getenv("STARTUP_PROBE");
        if (startup_probe) {
            if (!strcmp(argv[argc - 1], "https://1.1.1.1/cdn-cgi/trace")) return 0;
            fputs(!strcmp(startup_probe, "auth") ? "authentication failed\n" : "dial tcp: i/o timeout\n", stderr);
            return 1;
        }
        if (getenv("START_PROBE_TIMEOUT")) {
            fputs("dial tcp: i/o timeout\n", stderr);
            return 1;
        }
        if (!strcmp(argv[argc - 1], "http://192.0.2.1/health")) {
            FILE *flag = fopen("health-fetch-started", "w");
            if (!flag) return 1;
            fclose(flag);
            for (int i = 0; i < 180; i++) {
                if (!access("health-fetch-release", F_OK)) return 0;
                usleep(25000);
            }
            return 1;
        }
        const char *location = getenv("LOCATION_CASE");
        if (location && !strcmp(argv[argc - 1], "https://get.geojs.io/v1/ip/geo.json")) {
            if (!strcmp(location, "tun") || !strcmp(location, "tun-changed")) {
                char config[1024];
                FILE *probe = argc == 9 ? fopen(argv[4], "r") : NULL;
                if (!probe || !fgets(config, sizeof(config), probe)) return 2;
                fclose(probe);
                if (strcmp(argv[6], "tun-check") || !strstr(config, "\"bind_interface\":\"lvcproxy0\"") ||
                    !strstr(config, "\"detour\":\"tun-check\"")) return 2;
                if (!strcmp(location, "tun-changed")) {
                    FILE *epoch = fopen("start.epoch", "w");
                    if (!epoch) return 2;
                    fputs("changed\n", epoch);
                    fclose(epoch);
                }
            }
            if (!strcmp(location, "oversized")) {
                for (int i = 0; i < 5000; i++) putchar('x');
            } else if (!strcmp(location, "valid") || !strcmp(location, "tun") || !strcmp(location, "tun-changed")) {
                puts("{\"latitude\":\"37.4056\",\"longitude\":\"-122.0775\"}");
            }
            return 0;
        }
        const char *sample = getenv("SPEED_CASE");
        if (sample && !strcmp(argv[argc - 1], "https://speed.cloudflare.com/__down?bytes=8000000")) {
            if (!strcmp(sample, "stall")) {
                FILE *flag = fopen("speed-pid", "w");
                if (!flag) return 1;
                fprintf(flag, "%ld\n", (long)getpid());
                fclose(flag);
                sleep(9);
                return 1;
            }
            if (!strcmp(sample, "denied")) {
                fputs("authentication failed\n", stderr);
                return 1;
            }
            size_t size = !strcmp(sample, "short") ? 1024 : !strcmp(sample, "long") ? 8000001 : 8000000;
            static const char body[8192];
            putchar(0);
            fflush(stdout);
            usleep(50000);
            for (size_t left = size - 1; left > 0;) {
                size_t count = left < sizeof(body) ? left : sizeof(body);
                if (fwrite(body, 1, count, stdout) != count) return 1;
                left -= count;
            }
            return 0;
        }
        FILE *flag = fopen("fetch-stalled", "w");
        if (flag) fclose(flag);
        sleep(8);
        return 1;
    }
    for (;;) pause();
}
C
cc "$root/fixture.c" -o "$root/sing-box"
location=$(printf '{}' | LOCATION_CASE=valid control location)
expected=$(printf '%s\n' '{"latitude":"37.4056","longitude":"-122.0775"}' | base64 -w0)
[[ $location == "proxy_location=$expected"$'\n'proxy=located ]]
[[ $(printf '{}' | LOCATION_CASE=oversized control location || true) == proxy=location_invalid ]]
[[ $(printf '{}' | LOCATION_CASE=empty control location || true) == proxy=location_invalid ]]
[[ $(LOCATION_CASE=tun control location "$(control fence)" tun || true) == proxy=location_route_unverified ]]
speed_result=$(printf '{}' | SPEED_CASE=full control download)
[[ $speed_result =~ ^proxy_speed=[0-9]+:[1-9][0-9]*$'\n'proxy=downloaded$ ]]
[[ $(printf '{}' | SPEED_CASE=short control download || true) == proxy=download_invalid ]]
[[ $(printf '{}' | SPEED_CASE=long control download || true) == proxy=download_invalid ]]
[[ $(printf '{}' | SPEED_CASE=denied control download || true) == proxy=auth_failed ]]
[[ $(control status) == proxy=stopped ]]
[[ $(printf 'http://192.0.2.1/\n{}\n{}\n' | START_PROBE_TIMEOUT=1 control start || true) == proxy=probe_timeout ]]
failure_status=$(control status blockers)
[[ $failure_status =~ ^proxy_start_failure=upstream\ probe_timeout\ [0-9]+$'\n'proxy_blocker=none$'\n'proxy=stopped$ ]]
rm "$root/start.failure"
fence=$(control fence)
default_probe='https://www.google.com/generate_204'
[[ $(printf '%s\n{}\n' "$default_probe" | STARTUP_PROBE=timeout control test "$fence" startup) == proxy=response_fallback ]]
[[ $(printf '%s\n{}\n' "$default_probe" | STARTUP_PROBE=timeout control test "$fence" || true) == proxy=probe_timeout ]]
[[ $(printf '%s\n{}\n' "$default_probe" | STARTUP_PROBE=auth control test "$fence" startup || true) == proxy=auth_failed ]]
[[ $(printf 'https://example.com/\n{}\n' | STARTUP_PROBE=timeout control test "$fence" startup || true) == proxy=probe_timeout ]]
[[ $(printf '%s\n{}\n{}\n' "$default_probe" | control start "$fence" manual prechecked || true) == proxy=invalid_configuration ]]
[[ $(printf '\n\n{}\n' | control start "$fence" manual normal bad-session || true) == proxy=invalid_configuration ]]
"$root/sing-box" run -c active.json &
fixture_pid=$!
for ((i = 0; i < 20; i++)); do
    [[ $(readlink "/proc/$fixture_pid/exe") == "$root/sing-box" ]] && break
    sleep 0.05
done
cat > "$root/rules4" <<'RULES'
8850: from all iif lvcproxy0 goto 8860
8851: from 0.0.0.0 iif lo lookup 39761
8851: from 172.30.93.0/30 iif lo lookup 39761
8851: not from all iif lo lookup 39761
8860: from all nop
RULES
cat > "$root/rules6" <<'RULES'
8850: from fd00:3976:1::/126 iif lo lookup 39761
8851: from 8000::/1 iif lo goto 8860
8851: from ::/1 iif lo goto 8860
8851: from all iif lvcproxy0 goto 8860
8852: from all lookup 39761
8860: from all nop
RULES
printf '%s %s test-session\n' "$(cat /proc/sys/kernel/random/boot_id)" "$(readlink /proc/self/ns/net)" > "$root/session.id"
python3 - "$root" <<'PY'
import ipaddress
from pathlib import Path
import re
import sys

base = Path(sys.argv[1])
profile = Path('lsposed-module/app/src/main/java/com/gushu/longvc/ProxyProfile.java').read_text(encoding='utf-8')
block = profile.split('"route_exclude_address"', 1)[1].split('"mtu"', 1)[0]
excluded = list(map(ipaddress.ip_network, re.findall(r'\.put\("([.:a-f0-9/]+)"\)', block)))
hash_input = []
for family, default in [(4, '0.0.0.0/0'), (6, '::/0')]:
    prefixes = [ipaddress.ip_network(default)]
    for item in excluded:
        if item.version == family:
            prefixes = [entry for network in prefixes for entry in
                        (network.address_exclude(item) if item.subnet_of(network) else [network])]
    routes = sorted(f'{prefix} dev lvcproxy0\n' for prefix in prefixes)
    (base / f'coverage{family}').write_text(''.join(routes), encoding='ascii')
    hash_input.extend(sorted(f'{int(prefix.network_address):0{prefix.max_prefixlen}b}'[:prefix.prefixlen] + '\n'
                             for prefix in prefixes))
    if family == 4:
        hash_input.append('\n')
(base / 'digest-input').write_text(''.join(hash_input), encoding='ascii')
PY
cp "$root/rules4" "$root/owned.4"
cp "$root/rules6" "$root/owned.6"
sha256sum "$root/digest-input" | cut -d ' ' -f 1 > "$root/routes.sha256"
# Retain no core.pid, as in the reported failure. Ignore any stale PID marker.
[[ $(NETWORK=ready control status) == proxy=route_unverified ]]
printf '%s\n' test-session > "$root/session.ready"
[[ $(NETWORK=ready control status) == proxy=routed ]]
fence=$(control fence)
printf 'stale\n' > "$root/start.epoch"
[[ $(NETWORK=ready control status) == proxy=stop_pending ]]
printf 'recovery_retrying\n' > "$root/last_recovery"
[[ $(NETWORK=ready control status) == proxy=recovery_retrying ]]
rm "$root/start.epoch" "$root/last_recovery"
printf '%s\n' "$fence" > "$root/start.epoch"
[[ $(NETWORK=ready control status session) == $'proxy_session=test-session\nproxy=routed' ]]
[[ $(NETWORK=ready control switch-stop "$fence" other-session || true) == proxy=switch_unavailable ]]
[[ $(NETWORK=ready control switch-stop stale test-session || true) == proxy=cancelled ]]
[[ $(NETWORK=ready control status) == proxy=routed ]]
[[ $(NETWORK=ready LOCATION_CASE=tun control location "$fence" tun) == "proxy_location=$expected"$'\n'proxy=located ]]
[[ $(printf '{}' | NETWORK=ready LOCATION_CASE=valid control location "$fence" profile || true) == proxy=location_route_changed ]]
[[ $(NETWORK=partial LOCATION_CASE=tun control location "$fence" tun || true) == proxy=location_route_unverified ]]
[[ $(NETWORK=ready LOCATION_CASE=tun-changed control location "$fence" tun || true) == proxy=location_route_changed ]]
printf '%s\n' "$fence" > "$root/start.epoch"
ticket=ed7f0a27-a9ff-4f14-b62e-52d52bfea0a5
mkdir "$root/download-$ticket"
touch "$root/download-$ticket/cancelled"
[[ $(printf '{}' | SPEED_CASE=stall control download "$fence" "$ticket" || true) == proxy=cancelled ]]
[[ ! -e "$root/speed-pid" ]]
rm "$root/download-$ticket/cancelled"
printf '{}' | SPEED_CASE=stall control download "$fence" "$ticket" > "$root/speed-result" &
speed_task=$!
for ((i = 0; i < 40; i++)); do
    [[ -s "$root/speed-pid" ]] && break
    sleep 0.05
done
speed_pid=$(cat "$root/speed-pid")
[[ $(NETWORK=ready control status) == proxy=routed ]]
touch "$root/download-$ticket/cancelled"
wait "$speed_task" || true
[[ $(cat "$root/speed-result") == proxy=cancelled ]]
! kill -0 "$speed_pid" 2>/dev/null
[[ $(control fence) == "$fence" ]]
[[ $(NETWORK=ready control status) == proxy=routed ]]
printf 'http://192.0.2.1/health\n' > "$root/health.url"
NETWORK=ready control watch test-session &
health_task=$!
for ((i = 0; i < 110; i++)); do
    [[ -f "$root/health-fetch-started" ]] && break
    sleep 0.05
done
[[ -f "$root/health-fetch-started" ]]
exec 9>"$root/session.lock"
flock -xn 8 8>&9
cp "$root/session.id" "$root/original-session"
sed -i 's/test-session/new-session/' "$root/session.id"
printf 'new-session\n' > "$root/session.ready"
exec 9>&-
touch "$root/health-fetch-release"
wait "$health_task"
[[ ! -e "$root/health.state" ]]
mv "$root/original-session" "$root/session.id"
printf 'test-session\n' > "$root/session.ready"
rm "$root/health.url"
printf 'corrupted\n' > "$root/owned.4"
[[ $(NETWORK=ready control status) == proxy=route_unverified ]]
cp "$root/rules4" "$root/owned.4"
printf '1000: from all uidrange 10275-10275 lookup main\n' >> "$root/rules4"
[[ $(NETWORK=ready control status) == $'proxy_policy=partial\nproxy=routed' ]]
sed -i '$d' "$root/rules4"
[[ $(NETWORK=partial control status) == proxy=route_unverified ]]
sed -i 's/from 0\.0\.0\.0 iif/from 0.0.0.0\/32 iif/' "$root/rules4"
[[ $(NETWORK=ready control status) == proxy=routed ]]
sed -i 's/from 0\.0\.0\.0\/32 iif/from 0.0.0.0 iif/' "$root/rules4"
[[ $(NETWORK=shadowed control status) == proxy=route_unverified ]]
[[ $(NETWORK=down control status) == proxy=route_unverified ]]
printf '8854: from all lookup main\n' >> "$root/rules4"
[[ $(NETWORK=ready control status) == proxy=route_unverified ]]
[[ $(control stop || true) == proxy=recovery_unverified ]]
wait "$fixture_pid" 2>/dev/null || true
fixture_pid=''
[[ $(cat "$root/rules4") == '8854: from all lookup main' ]]
[[ ! -s "$root/rules6" ]]
: > "$root/rules4"
[[ $(control stop) == proxy=stopped ]]
old_fence=$(control fence)
{ printf 'http://192.0.2.1/\n{}\n{}\n'; } | control start "$old_fence" > "$root/start-result" &
start_task=$!
for ((i = 0; i < 40; i++)); do
    [[ -f "$root/fetch-stalled" ]] && break
    sleep 0.05
done
[[ -f "$root/fetch-stalled" ]]
[[ $(control stop) == proxy=stopped ]]
wait "$start_task" 2>/dev/null || true
[[ $(cat "$root/start-result") == proxy=cancelled ]]
[[ $(control start "$old_fence" </dev/null || true) == proxy=cancelled ]]
old_fence=$(control fence)
printf '\n\n{}\n' | STALL_CHECK=1 control start "$old_fence" > "$root/check-result" &
start_task=$!
for ((i = 0; i < 40; i++)); do
    [[ -f "$root/check-stalled" ]] && break
    sleep 0.05
done
[[ -f "$root/check-stalled" ]]
[[ $(control stop) == proxy=stopped ]]
wait "$start_task" 2>/dev/null || true
[[ $(cat "$root/check-result") == proxy=cancelled ]]

printf '%s %s retry-session\n' "$(cat /proc/sys/kernel/random/boot_id)" "$(readlink /proc/self/ns/net)" > "$root/session.id"
printf '%s\n' '8860: from all nop' > "$root/rules4"
: > "$root/netlink-failed"
control watch retry-session >/dev/null 2>&1 &
watcher=$!
for ((i = 0; i < 80; i++)); do
    [[ -f "$root/last_recovery" ]] && break
    sleep 0.05
done
[[ $(cat "$root/last_recovery") == recovery_retrying ]]
rm -f "$root/netlink-failed"
wait "$watcher"
[[ $(control status) == proxy=crash_recovered ]]
[[ ! -s "$root/rules4" ]]
echo 'Coverage, ownership, conflicts, cancellation and deferred crash recovery passed'
