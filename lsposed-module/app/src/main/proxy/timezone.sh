# This file is embedded in the controller. All settings writes are made under
# session.lock. Network lookups run without the lock.
TZ_SWITCH=timezone.enabled
TZ_LEASE=timezone.lease
TZ_STATUS=timezone.state
LOCALE_SWITCH=locale.enabled
LOCALE_LEASE=locale.lease
LOCALE_STATUS=locale.state
LOCALE_DEX=region-locale-@REGION_LOCALE_SHA256@.dex

timezone_id_safe() {
    case "$1" in ''|*[!A-Za-z0-9_+/-]*|/*|*/|*//*) return 1 ;; esac
    [ "${#1}" -lt 40 ]
}

timezone_from_location() {
    # GeoJS returns one flat JSON object. Parse quoted strings before reading
    # field names so a string value cannot masquerade as a timezone field.
    awk -v wanted="${2:-timezone}" '
        function space() { sub(/^[[:space:]]+/, "", rest) }
        function take(c) {
            space()
            if (substr(rest, 1, 1) != c) return 0
            rest = substr(rest, 2)
            return 1
        }
        function quoted() {
            space()
            if (!match(rest, /^"([^"\\[:cntrl:]]|\\["\\\/bfnrt]|\\u[0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F])*"/)) return 0
            val = substr(rest, 2, RLENGTH - 2)
            rest = substr(rest, RLENGTH + 1)
            return 1
        }
        function number(s) { return s ~ /^-?[0-9]+(\.[0-9]+)?([eE][+-]?[0-9]+)?$/ }
        { rest = rest $0 "\n" }
        END {
            if (!take("{")) exit 1
            while (1) {
                if (!quoted()) exit 1
                key = val
                if (!take(":")) exit 1
                is_string = quoted()
                if (!is_string) {
                    if (!match(rest, /^[-+0-9.eE]+|^true|^false|^null/)) exit 1
                    val = substr(rest, 1, RLENGTH)
                    rest = substr(rest, RLENGTH + 1)
                    if (!number(val) && val != "true" && val != "false" && val != "null") exit 1
                }
                if (key == "latitude" || key == "longitude" || key == wanted) {
                    if (key in fields || (key == wanted && !is_string)) exit 1
                    fields[key] = val
                }
                if (take("}")) break
                if (!take(",")) exit 1
            }
            space()
            lat = fields["latitude"]; lon = fields["longitude"]; tz = fields[wanted]
            gsub(/\\\//, "/", tz)
            if (rest != "" || !number(lat) || !number(lon) || lat + 0 < -90 || lat + 0 > 90 ||
                lon + 0 < -180 || lon + 0 > 180) exit 1
            if (wanted == "country_code" && tz !~ /^[A-Z][A-Z]$/) exit 1
            if (wanted == "timezone" && tz !~ /^[A-Za-z0-9_+\/-]+$/) exit 1
            print tz
        }' "$1"
}

timezone_known_id() {
    timezone_id_safe "$1" || return 1
    for db in /apex/com.android.tzdata/etc/tz/tzdata /data/misc/zoneinfo/current/tzdata /system/usr/share/zoneinfo/tzdata; do
        [ -r "$db" ] || continue
        # Android tzdata stores big-endian index offsets at bytes 12 and 16.
        # Each 52-byte entry starts with a 40-byte NUL-terminated Olson ID.
        od -An -v -t u1 -N 262144 "$db" 2>/dev/null | awk -v target="$1" '
            BEGIN { n = -1 }
            {
                for (i = 1; i <= NF; i++) {
                    n++
                    b = $i
                    if (n < 6) magic = magic sprintf("%c", b)
                    if (n >= 12 && n < 16) first = first * 256 + b
                    if (n >= 16 && n < 20) end = end * 256 + b
                    if (n == 19 && (magic != "tzdata" || first < 24 || end <= first ||
                        end > 262144 || (end - first) % 52 != 0)) exit
                    if (n < 24 || n < first) continue
                    if (n >= end) exit
                    off = (n - first) % 52
                    if (off == 0) { id = ""; terminated = 0 }
                    if (off < 40 && b == 0) terminated = 1
                    if (off < 40 && !terminated) id = id sprintf("%c", b)
                    if (off == 39 && terminated && id == target) { found = 1; exit }
                }
            }
            END { exit !found }
        ' && return 0
        # Use the first installed database. A fallback must not revive an ID
        # removed from the active database.
        return 1
    done
    return 1
}

timezone_state() {
    printf '%s\n' "$1" > "$TZ_STATUS.tmp" && mv -f -- "$TZ_STATUS.tmp" "$TZ_STATUS"
}

locale_state() {
    printf '%s\n' "$1" > "$LOCALE_STATUS.tmp" && mv -f -- "$LOCALE_STATUS.tmp" "$LOCALE_STATUS"
}

locale_list_safe() {
    case "$1" in ''|*[!A-Za-z0-9,-]*) return 1 ;; esac
    [ "${#1}" -le 4096 ]
}

locale_command() {
    [ -f "$LOCALE_DEX" ] && [ ! -L "$LOCALE_DEX" ] || return 1
    [ "$(sha256sum "$LOCALE_DEX" | cut -d ' ' -f 1)" = '@REGION_LOCALE_SHA256@' ] || return 1
    CLASSPATH="$PWD/$LOCALE_DEX" timeout -k 0.2 5 app_process /system/bin com.gushu.longvc.proxy.RegionLocale "$@" 2>/dev/null
}

locale_read_lease() {
    IFS=' ' read -r locale_token locale_original locale_previous locale_applied extra < "$LOCALE_LEASE" &&
        [ -n "$locale_token" ] && [ -z "$extra" ] &&
        locale_list_safe "$locale_original" && locale_list_safe "$locale_previous" && locale_list_safe "$locale_applied"
}

locale_restore() {
    [ -f "$LOCALE_LEASE" ] || return 0
    if ! locale_read_lease || ! locale_current=$(locale_command get); then
        locale_state restore_failed
        return 1
    fi
    if [ "$locale_current" != "$locale_applied" ] && [ "$locale_current" != "$locale_previous" ] &&
        [ "$locale_current" != "$locale_original" ]; then
        rm -f -- "$LOCALE_LEASE" "$LOCALE_SWITCH"
        locale_state manual
        return 0
    fi
    if [ "$locale_current" != "$locale_original" ] && ! locale_command restore "$locale_original" >/dev/null; then
        locale_state restore_failed
        return 1
    fi
    rm -f -- "$LOCALE_LEASE" "$LOCALE_STATUS"
}

locale_apply() {
    locale_target=$1
    locale_current=$(locale_command get) && locale_list_safe "$locale_current" || return 1
    if [ -f "$LOCALE_LEASE" ]; then
        locale_read_lease && [ "$locale_token" = "$watch_session" ] || return 1
        if [ "$locale_current" != "$locale_applied" ]; then
            rm -f -- "$LOCALE_LEASE" "$LOCALE_SWITCH"
            locale_state manual
            return 0
        fi
    else
        locale_original=$locale_current
    fi
    if [ "${locale_current%%,*}" = "$locale_target" ] && [ -f "$LOCALE_LEASE" ]; then
        locale_state applied
        return
    fi
    # Keep the original fallbacks across exit changes.
    locale_requested=$locale_target
    for old_tag in $(printf '%s\n' "$locale_original" | tr ',' ' '); do
        [ "$old_tag" = "$locale_target" ] || locale_requested="$locale_requested,$old_tag"
    done
    printf '%s %s %s %s\n' "$watch_session" "$locale_original" "$locale_current" "$locale_requested" > "$LOCALE_LEASE.tmp" &&
        mv -f -- "$LOCALE_LEASE.tmp" "$LOCALE_LEASE" || return 1
    if [ "$locale_current" = "$locale_requested" ] || locale_command restore "$locale_requested" >/dev/null; then
        locale_state applied
    else
        locale_restore || return 1
        return 1
    fi
}

timezone_read_lease() {
    IFS=' ' read -r tz_token tz_original_auto tz_original tz_previous tz_applied extra < "$TZ_LEASE" &&
        [ -z "$extra" ] && [ -n "$tz_token" ] &&
        { [ "$tz_original_auto" = 0 ] || [ "$tz_original_auto" = 1 ] || [ "$tz_original_auto" = null ]; } &&
        timezone_id_safe "$tz_original" && timezone_id_safe "$tz_previous" && timezone_id_safe "$tz_applied"
}

timezone_read_system() {
    tz_current=$(getprop persist.sys.timezone) || return 1
    tz_auto=$(timeout -k 0.2 3 settings get global auto_time_zone) || return 1
    timezone_id_safe "$tz_current" &&
        { [ "$tz_auto" = 0 ] || [ "$tz_auto" = 1 ] || [ "$tz_auto" = null ]; }
}

timezone_set_id() {
    timeout -k 0.2 3 cmd alarm set-timezone "$1" >/dev/null 2>&1 &&
        [ "$(getprop persist.sys.timezone)" = "$1" ]
}

timezone_restore() {
    [ -f "$TZ_LEASE" ] || return 0
    timezone_read_lease && timezone_read_system || { timezone_state restore_failed; return 1; }
    # A manual change made after the lease took effect belongs to the user.
    if [ "$tz_auto" != 0 ] || { [ "$tz_current" != "$tz_applied" ] &&
        [ "$tz_current" != "$tz_previous" ] && [ "$tz_current" != "$tz_original" ]; }; then
        rm -f -- "$TZ_LEASE" "$TZ_SWITCH"
        timezone_state manual
        return 0
    fi
    if [ "$tz_current" != "$tz_original" ]; then
        timezone_known_id "$tz_original" && timezone_set_id "$tz_original" ||
            { timezone_state restore_failed; return 1; }
    fi
    if [ "$tz_original_auto" = null ]; then
        timeout -k 0.2 3 settings delete global auto_time_zone >/dev/null ||
            { timezone_state restore_failed; return 1; }
    elif [ "$tz_auto" != "$tz_original_auto" ]; then
        timeout -k 0.2 3 settings put global auto_time_zone "$tz_original_auto" ||
            { timezone_state restore_failed; return 1; }
    fi
    [ "$(timeout -k 0.2 3 settings get global auto_time_zone)" = "$tz_original_auto" ] ||
        { timezone_state restore_failed; return 1; }
    rm -f -- "$TZ_LEASE" "$TZ_STATUS"
}

timezone_apply() {
    target_zone=$1
    timezone_read_system || return 1
    if [ -f "$TZ_LEASE" ]; then
        timezone_read_lease || return 1
        [ "$tz_token" = "$watch_session" ] || return 1
        if [ "$tz_auto" != 0 ] || [ "$tz_current" != "$tz_applied" ]; then
            rm -f -- "$TZ_LEASE" "$TZ_SWITCH"
            timezone_state manual
            return 0
        fi
        if [ "$tz_current" = "$target_zone" ]; then timezone_state applied; return; fi
    else
        tz_original=$tz_current
        tz_original_auto=$tz_auto
    fi
    # Journal before changing either Android setting. It also covers failures
    # between disabling automatic detection and applying the new zone.
    printf '%s %s %s %s %s\n' "$watch_session" "$tz_original_auto" "$tz_original" \
        "$tz_current" "$target_zone" > "$TZ_LEASE.tmp" &&
        mv -f -- "$TZ_LEASE.tmp" "$TZ_LEASE" || return 1
    if { [ "$tz_auto" = 0 ] || timeout -k 0.2 3 settings put global auto_time_zone 0; } &&
        [ "$(timeout -k 0.2 3 settings get global auto_time_zone)" = 0 ] &&
        { [ "$tz_current" = "$target_zone" ] || timezone_set_id "$target_zone"; }; then
        timezone_state applied
    else
        timezone_restore || return 1
        return 1
    fi
}

timezone_watch_active() {
    ! cancelled && current_session && [ "$session" = "$watch_session" ] &&
        [ "$(cat "$READY" 2>/dev/null)" = "$watch_session" ] && running
}

capture_region_options() {
    timezone_revision=$(cat "$TZ_SWITCH" 2>/dev/null || true)
    locale_revision=$(cat "$LOCALE_SWITCH" 2>/dev/null || true)
}

timezone_refresh() (
    capture_region_options
    [ -n "$timezone_revision$locale_revision" ] || exit 0
    probe=$(mktemp timezone-probe.XXXXXX) || exit 1
    trap 'rm -f -- "$probe" "$probe.body" "$probe.error"' EXIT
    if ! location_tun_ready; then observed=waiting
    elif fetch_tun_location; then observed=ready
    else observed=lookup_failed
    fi
    apply_region_sample "$probe.body" "$observed"
)

apply_region_sample() (
    [ -n "$timezone_revision$locale_revision" ] || exit 0
    sample=$1
    observed=$2
    zone=''
    language=''
    if [ "$observed" = ready ]; then
        if [ -n "$timezone_revision" ]; then
            candidate=$(timezone_from_location "$sample") || candidate=''
            if timezone_known_id "$candidate"; then zone=$candidate; fi
        fi
        if [ -n "$locale_revision" ]; then
            country=$(timezone_from_location "$sample" country_code) || country=''
            if [ -n "$country" ]; then language=$(locale_command resolve "$country") || language=''; fi
        fi
    fi
    exec 9>session.lock
    timeout -k 0.2 8 flock -x 8 8>&9 || exit 1
    timezone_watch_active || exit 0
    if [ "$observed" = ready ] && ! location_tun_ready; then observed=waiting; fi
    if [ -n "$timezone_revision" ] && [ "$(cat "$TZ_SWITCH" 2>/dev/null)" = "$timezone_revision" ]; then
        if [ "$observed" != ready ]; then timezone_state "$observed"
        elif [ -z "$zone" ]; then timezone_state unavailable
        elif ! timezone_apply "$zone"; then
            [ "$(cat "$TZ_STATUS" 2>/dev/null)" = restore_failed ] || timezone_state apply_failed
        fi
    fi
    if [ -n "$locale_revision" ] && [ "$(cat "$LOCALE_SWITCH" 2>/dev/null)" = "$locale_revision" ]; then
        if [ "$observed" != ready ]; then locale_state "$observed"
        elif [ -z "$language" ]; then locale_state unavailable
        elif ! locale_apply "$language"; then
            [ "$(cat "$LOCALE_STATUS" 2>/dev/null)" = restore_failed ] || locale_state apply_failed
        fi
    fi
)

timezone_recover_if_inactive() {
    failed=0
    if [ -f "$TZ_LEASE" ] && { [ ! -f "$TZ_SWITCH" ] || ! current_session || ! running; }; then
        timezone_restore || failed=1
    fi
    if [ -f "$LOCALE_LEASE" ] && { [ ! -f "$LOCALE_SWITCH" ] || ! current_session || ! running; }; then
        locale_restore || failed=1
    fi
    return "$failed"
}

timezone_watch() {
    watch_session=$1
    operation_fence=$2
    case "$watch_session" in ''|*[!0-9a-f-]*) return 1 ;; esac
    lock="timezone-watch.$watch_session"
    exec 7>"$lock"
    # Hold the lock for the watcher lifetime, including cancellable wait ticks.
    flock -xn 6 6>&7 || return 0
    next_lookup=0
    previous_options=''
    while timezone_watch_active; do
        uptime=$(uptime_seconds) || break
        options="$(cat "$TZ_SWITCH" 2>/dev/null || true):$(cat "$LOCALE_SWITCH" 2>/dev/null || true)"
        if [ "$options" != ':' ] && { [ "$options" != "$previous_options" ] || [ "$uptime" -ge "$next_lookup" ]; }; then
            timezone_refresh || true
            next_lookup=$((uptime + 90))
        fi
        previous_options=$options
        sleep 3
    done
    exec 9>session.lock
    if timeout -k 0.2 8 flock -x 8 8>&9; then timezone_recover_if_inactive || true; fi
    rm -f -- "$lock"
}

start_timezone_watch() {
    { [ -f "$TZ_SWITCH" ] || [ -f "$LOCALE_SWITCH" ]; } &&
        current_session && [ -f start.epoch ] && running || return 0
    epoch=$(cat start.epoch)
    nohup sh "$0" timezone-watch "$session" "$epoch" </dev/null 9>&- >/dev/null 2>&1 &
}

timezone_status() {
    if [ -f "$LOCALE_SWITCH" ]; then echo proxy_locale_enabled=1; fi
    locale_status=$(cat "$LOCALE_STATUS" 2>/dev/null || true)
    if [ -f "$LOCALE_LEASE" ] && { [ ! -f "$LOCALE_SWITCH" ] || ! current_session || ! running; }; then
        locale_status=restore_failed
        echo proxy_timezone_recovery_needed=1
    fi
    case "$locale_status" in
        applied|waiting|lookup_failed|unavailable|apply_failed|restore_failed|manual)
            printf 'proxy_locale_state=%s\n' "$locale_status" ;;
    esac
    if [ "$locale_status" = applied ]; then
        locale_tag=$(getprop persist.sys.locale)
        if locale_list_safe "$locale_tag"; then printf 'proxy_locale_id=%s\n' "$locale_tag"; fi
    fi
    if [ -f "$TZ_SWITCH" ]; then echo proxy_timezone_enabled=1; fi
    state=$(cat "$TZ_STATUS" 2>/dev/null || true)
    if [ -f "$TZ_LEASE" ] && { [ ! -f "$TZ_SWITCH" ] || ! current_session || ! running; }; then
        state=restore_failed
        echo proxy_timezone_recovery_needed=1
    fi
    case "$state" in
        applied|waiting|lookup_failed|unavailable|apply_failed|restore_failed|manual)
            printf 'proxy_timezone_state=%s\n' "$state" ;;
    esac
    if [ -f "$TZ_LEASE" ] && timezone_read_lease &&
        [ "$(getprop persist.sys.timezone)" = "$tz_applied" ]; then
        printf 'proxy_timezone_id=%s\n' "$tz_applied"
    fi
}
