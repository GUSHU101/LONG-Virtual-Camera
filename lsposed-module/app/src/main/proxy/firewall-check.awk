# Walk user chains from hooks in the same iptables-save table. An orphaned
# chain cannot classify traffic, even if it still contains a redirect rule.
function chain_key(table, chain) { return table SUBSEP chain }
function malformed() { bad = 1; exit }

function add_edge(from, to) {
    edge[++edges] = to
    next_edge[edges] = first_edge[from]
    first_edge[from] = edges
}

function read_nft(raw,    line, fields, n, key, i, base) {
    line = raw
    gsub(/"([^"\\]|\\.)*"/, "@quoted", line)
    sub(/#.*/, "", line)
    sub(/^[[:space:]]+/, "", line)
    sub(/[[:space:]]+$/, "", line)
    if (line == "") return
    n = split(line, fields, " ")
    if (table == "") {
        if (n != 4 || fields[1] != "table" || fields[3] == "@quoted" || fields[4] != "{") malformed()
        table = fields[2] " " fields[3]
        return
    }
    if (line == "}") {
        if (nft_chain != "") nft_chain = ""
        else if (nft_block) nft_block = 0
        else table = ""
        return
    }
    if (nft_chain == "" && !nft_block) {
        if (n != 3 || fields[3] != "{") malformed()
        if (fields[1] != "chain") {
            nft_block = 1
            return
        }
        if (fields[2] == "@quoted") malformed()
        nft_chain = fields[2]
        key = chain_key(table, nft_chain)
        if (key in chains) malformed()
        chains[key] = nft_chain
        chain_tables[key] = table
        return
    }
    if (nft_block) {
        if (line ~ /(^|[[:space:]])(jump|goto)[[:space:]]/) nft_ambiguous = 1
        return
    }
    key = chain_key(table, nft_chain)
    base = fields[1] == "type" && fields[3] == "hook"
    if (base && !(key in hooks)) {
        hooks[key] = nft_chain
        queue[++tail] = key
    }
    gsub(/[{};,]/, " ", line)
    n = split(line, fields, " ")
    for (i = 1; i <= n; i++) {
        if (fields[i] == "vmap") nft_ambiguous = 1
        if (fields[i] == "jump" || fields[i] == "goto") {
            if (i == n || fields[i + 1] == "@quoted") malformed()
            add_edge(key, chain_key(table, fields[++i]))
        } else if (fields[i] == "tproxy" || (fields[i] == "redirect" && !(key in redirects))) {
            redirects[key] = fields[i]
        }
    }
}

nft { read_nft($0); next }

/^[[:space:]]*($|#)/ { next }

$1 ~ /^\*[[:alnum:]_]+$/ && NF == 1 {
    if (table != "") malformed()
    table = substr($1, 2)
    if (tables[table]++) malformed()
    table_hooks = 0
    next
}

$1 == "COMMIT" && NF == 1 {
    if (table == "" || !table_hooks) malformed()
    table = ""
    next
}

$1 ~ /^:[[:graph:]]+$/ && NF == 3 {
    if (table == "" || $3 !~ /^\[[0-9]+:[0-9]+\]$/ || $2 !~ /^(-|ACCEPT|DROP)$/) malformed()
    name = substr($1, 2)
    key = chain_key(table, name)
    if (key in chains) malformed()
    chains[key] = name
    chain_tables[key] = table
    if ($2 != "-") {
        table_hooks++
        hooks[key] = name
        queue[++tail] = key
    }
    next
}

$1 == "-A" && NF >= 2 {
    key = chain_key(table, $2)
    if (table == "" || !(key in chains)) malformed()
    # iptables-save quotes arguments with whitespace, including comments.
    # Do not interpret a jump mentioned in a quoted option value as a target.
    rule = $0
    gsub(/"([^"\\]|\\.)*"/, "@", rule)
    if (rule ~ /"/) malformed()
    count = split(rule, words, " ")
    for (i = 3; i <= count; i++) {
        option = words[i]
        if (option == "--comment") { i++; continue }
        if (option != "-j" && option != "--jump" && option != "-g" && option != "--goto") continue
        if (i == count || words[i + 1] == "@") malformed()
        target = words[i + 1]
        destination = chain_key(table, target)
        if (destination in chains) {
            add_edge(key, destination)
        } else if (target == "TPROXY" || (target == "REDIRECT" && !(key in redirects))) {
            redirects[key] = target
        }
        break
    }
    next
}

{ malformed() }

END {
    if (bad || table != "" || nft_ambiguous) exit 2
    for (head = 1; head <= tail; head++) {
        key = queue[head]
        if (key in redirects) {
            target = redirects[key]
            detail = chain_tables[key] " " hooks[key] " " chains[key] " " target
            if (target == "TPROXY" || target == "tproxy") { print detail; exit }
            if (fallback == "") fallback = detail
        }
        for (i = first_edge[key]; i; i = next_edge[i]) {
            destination = edge[i]
            if (!(destination in hooks)) {
                hooks[destination] = hooks[key]
                queue[++tail] = destination
            }
        }
    }
    if (fallback != "") print fallback
}
