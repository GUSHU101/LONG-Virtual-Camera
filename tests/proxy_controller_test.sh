#!/usr/bin/env bash
set -euo pipefail

root=$(mktemp -d)
trap 'if [[ -n ${fixture_pid:-} ]]; then kill "$fixture_pid" 2>/dev/null || true; fi; rm -rf -- "$root"' EXIT
mkdir "$root/bin"
launcher=lsposed-module/app/src/main/proxy/longvc-proxy.sh
sed -e "s|/data/cr/proxy|$root|g" \
    -e "s|^export PATH=.*|export PATH=\"$root/bin:\$PATH\"|" "$launcher" > "$root/control.sh"

cat > "$root/bin/id" <<'SH'
#!/bin/sh
echo 0
SH
cat > "$root/bin/ip" <<'SH'
#!/bin/sh
case "$*" in
    '-4 rule show')
        [ "${NETWORK:-}" != unavailable ] || exit 13
        [ "${NETWORK:-}" != rule ] || echo '8854: from all lookup main'
        [ ! -f "$FIXTURE/rules4" ] || cat "$FIXTURE/rules4"
        ;;
    '-6 rule show')
        echo '0: from all lookup local'
        [ ! -f "$FIXTURE/rules6" ] || cat "$FIXTURE/rules6"
        ;;
    '-4 route show table 39761')
        [ "${NETWORK:-}" != route ] || echo 'default dev another-tun'
        case "${NETWORK:-}" in ready|shadowed|down) echo 'default dev lvcproxy0' ;; esac
        ;;
    '-6 route show table 39761')
        case "${NETWORK:-}" in ready|shadowed|down) echo 'default dev lvcproxy0'; exit 0 ;; esac
        echo 'Error: ipv6: FIB table does not exist.' >&2
        exit 2
        ;;
    '-o link show')
        [ "${NETWORK:-}" != link ] || echo '7: lvcproxy0: <UP> mtu 1400'
        case "${NETWORK:-}" in
            ready|shadowed) echo '7: lvcproxy0: <UP,LOWER_UP> mtu 1400' ;;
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
    *) exit 2 ;;
esac
SH
chmod +x "$root/bin/id" "$root/bin/ip"
bash -n "$launcher"
export FIXTURE="$root"
control() { bash "$root/control.sh" "$@"; }

[[ $(control status) == proxy=stopped ]]
[[ $(control stop) == proxy=stopped ]]
[[ $(NETWORK=unavailable control status || true) == proxy=route_unavailable ]]
for state in rule route link; do
    [[ $(NETWORK=$state control status) == proxy=residue ]]
    [[ $(NETWORK=$state control stop || true) == proxy=recovery_unverified ]]
done

exec 9>"$root/session.lock"
flock -x 8 8>&9
[[ $(control status 9>&- || true) == proxy=busy ]]
exec 9>&-
[[ $(control status) == proxy=stopped ]]

# Execute real process ownership checks against an isolated, inert executable.
cat > "$root/fixture.c" <<'C'
#include <unistd.h>
int main(void) {
    for (;;) pause();
}
C
cc "$root/fixture.c" -o "$root/sing-box"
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
# Retain no core.pid, as in the reported failure. Ignore any stale PID marker.
[[ $(NETWORK=ready control status) == proxy=routed ]]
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
echo 'Proxy status, PID discovery, scoped recovery, route conflicts and lock contention passed'
