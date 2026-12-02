#!/usr/bin/env bash
set -euo pipefail

source lsposed-module/app/src/main/proxy/timezone.sh
fixture=$(mktemp -d)
trap 'rm -rf -- "$fixture"' EXIT
cd "$fixture"

printf '%s\n' '{"city":"Quoted \"timezone\": \"Fake/Zone\"","latitude":"37.4","longitude":-121.9,"timezone":"America/Los_Angeles","accuracy":5}' > geo.json
[[ $(timezone_from_location geo.json) == America/Los_Angeles ]]
printf '%s\n' '{"latitude":37.4,"longitude":"-121.9","timezone":"America\/Los_Angeles"}' > geo.json
[[ $(timezone_from_location geo.json) == America/Los_Angeles ]]
for invalid in \
    '{"latitude":"37.4","longitude":"-121.9","timezone":"Asia/Tokyo","timezone":"UTC"}' \
    '{"latitude":941,"longitude":-121.9,"timezone":"Asia/Tokyo"}' \
    '{"latitude":37,"longitude":-181,"timezone":"Asia/Tokyo"}' \
    '{"latitude":37,"longitude":-121,"timezone":"Asia/Tokyo;ls"}' \
    '{"latitude":37,"longitude":-121,"timezone":"Asia/Tokyo"} {"timezone":"UTC"}'; do
    printf '%s\n' "$invalid" > geo.json
    if timezone_from_location geo.json; then exit 1; fi
done

timeout() { shift 3; "$@"; }
getprop() { cat system.zone; }
settings() {
    case "$1" in
        get) cat system.auto ;;
        put) printf '%s\n' "$4" > system.auto ;;
        delete) echo null > system.auto ;;
        *) return 1 ;;
    esac
}
cmd() {
    [[ $1 == alarm && $2 == set-timezone ]] || return 1
    [[ $3 != "${fail_zone:-}" ]] || return 1
    printf '%s\n' "$3" > system.zone
}
timezone_known_id() {
    [[ $1 == Asia/Shanghai || $1 == America/Los_Angeles || $1 == Asia/Tokyo ]]
}

echo Asia/Shanghai > system.zone
echo 1 > system.auto
watch_session=abc
timezone_apply America/Los_Angeles
[[ $(cat system.zone) == America/Los_Angeles && $(cat system.auto) == 0 ]]
timezone_apply Asia/Tokyo
[[ $(cat system.zone) == Asia/Tokyo ]]
timezone_restore
[[ $(cat system.zone) == Asia/Shanghai && $(cat system.auto) == 1 && ! -f "$TZ_LEASE" ]]

echo null > system.auto
fail_zone=Asia/Tokyo
if timezone_apply Asia/Tokyo; then exit 1; fi
[[ $(cat system.zone) == Asia/Shanghai && $(cat system.auto) == null && ! -f "$TZ_LEASE" ]]
fail_zone=''
timezone_apply America/Los_Angeles
echo opt-in > "$TZ_SWITCH"
echo Asia/Tokyo > system.zone
timezone_apply America/Los_Angeles
[[ $(cat system.zone) == Asia/Tokyo && ! -f "$TZ_LEASE" && ! -f "$TZ_SWITCH" ]]

current_session() { return 1; }
timezone_apply America/Los_Angeles
timezone_recover_if_inactive
[[ $(cat system.zone) == Asia/Tokyo && $(cat system.auto) == 0 && ! -f "$TZ_LEASE" ]]

READY=session.ready
echo abc > "$READY"
echo opt-in > "$TZ_SWITCH"
watch_revision=opt-in
current_session() { session=abc; }
running() { return 0; }
flock() { return 0; }
cancelled() { [[ -e stopped ]]; }
location_tun_ready() { ! cancelled; }
fetch_tun_location() {
    printf '%s\n' '{"latitude":37,"longitude":-121,"timezone":"America/Los_Angeles","country_code":"US"}' > "$probe.body"
    if [[ ${cut_route:-0} == 1 ]]; then : > stopped; fi
}
cut_route=1
timezone_refresh
[[ $(cat system.zone) == Asia/Tokyo && ! -f "$TZ_LEASE" ]]
rm -f stopped
cut_route=0
timezone_refresh
[[ $(cat system.zone) == America/Los_Angeles ]]
timezone_restore
[[ $(cat system.zone) == Asia/Tokyo ]]

locale_command() {
    case "$1" in
        get) cat system.locale ;;
        resolve) [[ $2 == US ]] && echo en-US ;;
        restore) printf '%s\n' "$2" > system.locale ;;
    esac
}
echo zh-Hans-CN,ja-JP > system.locale
echo locale-opt-in > "$LOCALE_SWITCH"
timezone_refresh
[[ $(cat system.locale) == en-US,zh-Hans-CN,ja-JP ]]
locale_apply ja-JP
[[ $(cat system.locale) == ja-JP,zh-Hans-CN ]]
locale_restore
[[ $(cat system.locale) == zh-Hans-CN,ja-JP ]]
locale_apply en-US
echo fr-FR > system.locale
locale_restore
[[ $(cat system.locale) == fr-FR && ! -f "$LOCALE_SWITCH" && ! -f "$LOCALE_LEASE" ]]
echo en-US,zh-Hans-CN > system.locale
echo initial > "$LOCALE_SWITCH"
locale_apply en-US
[[ -f "$LOCALE_LEASE" && $(cat system.locale) == en-US,zh-Hans-CN ]]
echo zh-Hans-CN,en-US > system.locale
locale_apply en-US
[[ $(cat system.locale) == zh-Hans-CN,en-US && ! -f "$LOCALE_SWITCH" && ! -f "$LOCALE_LEASE" ]]

echo opt-in > "$LOCALE_SWITCH"
capture_region_options
echo reenabled > "$LOCALE_SWITCH"
apply_region_sample geo.json lookup_failed
[[ $(cat "$LOCALE_STATUS") == manual ]]
capture_region_options
probe=manual
fetch_tun_location
apply_region_sample "$probe.body" ready
[[ $(cat system.locale) == en-US,zh-Hans-CN ]]
locale_restore
[[ $(cat system.locale) == zh-Hans-CN,en-US ]]
echo 'Proxy timezone parsing, original setting restoration, and manual overrides passed'
