# Compare route coverage as a binary prefix tree and normalize policy rule attributes.
function binary(n, width,    s,i) {
    for (i = 0; i < width; i++) { s = (n % 2) s; n = int(n / 2) }
    return s
}

function hexword(s,    i,n,c) {
    if (s !~ /^[[:xdigit:]]+$/ || length(s) > 4) return -1
    for (i = 1; i <= length(s); i++) {
        c = index("0123456789abcdef", substr(tolower(s), i, 1)) - 1
        n = n * 16 + c
    }
    return n
}

function v6part(s,    chunks,n,i,word,result) {
    if (s == "") return ""
    n = split(s, chunks, ":")
    for (i = 1; i <= n; i++) {
        word = hexword(chunks[i])
        if (word < 0) return "!"
        result = result binary(word, 16)
    }
    return result
}

function prefix(cidr,    parts,n,width,address,halves,words,i,bits,left,right,size) {
    width = family == 4 ? 32 : 128
    if (cidr == "default") return ""
    n = split(cidr, parts, "/")
    if (n > 2 || (n == 2 && (parts[2] !~ /^[0-9]+$/ || parts[2] + 0 > width))) return "!"
    size = n == 2 ? parts[2] + 0 : width
    address = parts[1]
    if (family == 4) {
        if (split(address, words, /\./) != 4) return "!"
        for (i = 1; i <= 4; i++) {
            if (words[i] !~ /^[0-9]+$/ || words[i] + 0 > 255) return "!"
            bits = bits binary(words[i], 8)
        }
    } else {
        n = split(address, halves, /::/)
        left = v6part(halves[1]); right = v6part(halves[2])
        if (n > 2 || left == "!" || right == "!") return "!"
        bits = left right
        if (n == 2 && length(bits) < width) {
            while (length(left right) < width) left = left "0"
            bits = left right
        }
    }
    if (length(bits) != width || substr(bits, size + 1) ~ /1/) return "!"
    return substr(bits, 1, size)
}

function cover(bits,    i,key) {
    if (bits == "!" || (bits in branches)) return 0
    for (i = 0; i <= length(bits); i++) {
        key = substr(bits, 1, i)
        if (key in leaves) return 0
        branches[key] = 1
    }
    leaves[bits] = 1
    return 1
}

BEGIN {
    if (mode == "coverage") {
        count = split(excluded, list, " ")
        for (i = 1; i <= count; i++) if (!cover(prefix(list[i]))) bad = 1
    }
}

mode == "coverage" && NF {
    # Reject extra route types, gateways and route selectors. AutoRoute emits
    # only ordinary unicast routes through this interface (apart from metadata).
    destination = $1
    device = ""
    for (i = 2; i <= NF; i++) {
        key = $i
        if (key == "dev" && device == "" && i < NF) device = $(++i)
        else if (key == "proto" || key == "scope" || key == "metric" || key == "pref") i++
        else bad = 1
    }
    bits = prefix(destination)
    if (device != iface || !cover(bits)) bad = 1
    installed[bits] = 1
    routes++
}

mode == "rules" && NF {
    priority = $1 + 0
    relevant = priority >= first && priority <= last
    for (i = 2; i < NF; i++) if (($i == "lookup" || $i == "table") && $(i + 1) == table) relevant = 1
    if (!relevant) next
    if (recovery) {
        gsub(/ \[detached\]| \[unresolved\]/, "")
    }
    inverse = ""; source = "all"; input = ""; output = ""; action = ""; value = ""; valid = 1; source_seen = 0
    for (i = 2; i <= NF; i++) {
        key = $i
        if (key == "not" && inverse == "") { inverse = "not "; continue }
        if (key == "nop" && action == "") { action = key; continue }
        if (i == NF) { valid = 0; break }
        if (key == "from" && !source_seen++) source = $(++i)
        else if (key == "iif" && input == "") input = $(++i)
        else if (key == "oif" && output == "") output = $(++i)
        else if ((key == "lookup" || key == "table" || key == "goto") && action == "") {
            action = key == "table" ? "lookup" : key
            value = $(++i)
        } else { valid = 0; break }
    }
    if (source == "0.0.0.0/32") source = "0.0.0.0"
    if (source == "0.0.0.0/0" || source == "::/0") source = "all"
    if (family == 6 && source != "all") {
        network = prefix(source)
        if (network == prefix("fd00:3976:1::/126")) source = "fd00:3976:1::/126"
        else if (network == "0") source = "::/1"
        else if (network == "1") source = "8000::/1"
    }
    if (!valid || action == "") { $1 = $1; print; next }
    printf "%d: %sfrom %s%s%s %s%s\n", priority, inverse, source, (input == "" ? "" : " iif " input), (output == "" ? "" : " oif " output), action, (value == "" ? "" : " " value)
}

END {
    if (mode == "coverage") {
        for (node in branches) {
            if (!(node in leaves) && (!((node "0") in branches) || !((node "1") in branches))) bad = 1
        }
        if (!bad) for (node in installed) printf "%s\n", node
        exit (bad || !routes)
    }
}
