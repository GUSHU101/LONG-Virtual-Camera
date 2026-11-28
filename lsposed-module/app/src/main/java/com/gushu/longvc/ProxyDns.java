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

    boolean retryable(String outcome) {
        // The public resolver is attempted only after the system reports a DNS failure.
        // A subsequent bounded DoH probe can itself time out before returning an error.
        return "dns_failed".equals(outcome) || (this == CLOUDFLARE && "probe_timeout".equals(outcome));
    }

    String identifySuccess(String outcome) {
        return switch (outcome) {
            case "response", "verified", "downloaded" -> outcome + resultSuffix;
            default -> outcome;
        };
    }
}
