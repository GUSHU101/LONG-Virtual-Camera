# Walk user chains from hooks in the same iptables-save table. An orphaned
# chain cannot classify traffic, even if it still contains a redirect rule.
function chain_key(table, chain) { return table SUBSEP chain }
function malformed() { bad = 1; exit }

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
            edge[++edges] = destination
            next_edge[edges] = first_edge[key]
            first_edge[key] = edges
        } else if (target == "TPROXY" || (target == "REDIRECT" && !(key in redirects))) {
            redirects[key] = target
        }
        break
    }
    next
}

{ malformed() }

END {
    if (bad || table != "") exit 2
    for (head = 1; head <= tail; head++) {
        key = queue[head]
        if (key in redirects) {
            target = redirects[key]
            detail = chain_tables[key] " " hooks[key] " " chains[key] " " target
            if (target == "TPROXY") { print detail; exit }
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
