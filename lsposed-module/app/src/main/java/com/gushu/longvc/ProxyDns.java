package com.gushu.longvc;

enum ProxyDns {
    AUTO("", "", ""), SYSTEM("", "", ""),
    CLOUDFLARE("1.1.1.1", "cloudflare-dns.com", "_cloudflare"),
    GOOGLE("8.8.8.8", "dns.google", "_google");

    final String address;
    final String tlsName;
    private final String resultSuffix;

    ProxyDns(String address, String tlsName, String resultSuffix) {
        this.address = address;
        this.tlsName = tlsName;
        this.resultSuffix = resultSuffix;
    }

    ProxyDns[] attempts(boolean hostname, boolean probe) {
        if (!hostname) return new ProxyDns[]{SYSTEM};
        if (this != AUTO) return new ProxyDns[]{this};
        return probe ? new ProxyDns[]{SYSTEM, CLOUDFLARE, GOOGLE} : new ProxyDns[]{SYSTEM};
    }

    static boolean retryable(String outcome) {
        // A resolver can stall or return an address that cannot be reached.
        // Authentication, certificate and controller errors are terminal.
        return "dns_failed".equals(outcome) || "probe_timeout".equals(outcome)
                || "connection_failed".equals(outcome);
    }

    String identifySuccess(String outcome) {
        return switch (outcome) {
            case "response", "verified", "downloaded" -> outcome + resultSuffix;
            default -> outcome;
        };
    }
}
