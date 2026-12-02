package com.gushu.longvc;

import java.util.Arrays;

public final class ProxyEndpointTest {
    public static void main(String[] args) {
        check("gateway.example:1080:account-01:literal+secret:tail", "", "gateway.example", 1080,
                "account-01", "literal+secret:tail");
        check("socks5://account%2Btest:my%40secret%3A1@[2001:db8::5]:1081", "socks5", "2001:db8::5", 1081,
                "account+test", "my@secret:1");
        check("https://proxy.example/", "https", "proxy.example", 443, "", "");
        check("[2001:db8::1]:1080", "", "2001:db8::1", 1080, "", "");
        require(ProxyEndpoint.parse("2001:db8::1") == null, "Bare IPv6 must remain a host");
        require(ProxyEndpoint.parse("gateway.example") == null, "A plain host must keep manual fields");
        for (String invalid : new String[]{"proxy.example:65536:account:secret", "proxy.example:0",
                "proxy.example:1080:account", "proxy.example:1080::secret", "https://proxy.example/path",
                "https://account:pass%0Aline@proxy.example", "ftp://account:secret@proxy.example"}) {
            try {
                ProxyEndpoint.parse(invalid);
                throw new AssertionError("Invalid endpoint accepted");
            } catch (IllegalArgumentException expected) {
                require(!expected.toString().contains(invalid), "Parse error exposed the full input");
            }
        }
        require(ProxyEndpoint.isIpLiteral("127.0.0.1") && ProxyEndpoint.isIpLiteral("2001:db8::1"),
                "IP literals must bypass gateway DNS");
        require(!ProxyEndpoint.isIpLiteral("1.2.3.999") && !ProxyEndpoint.isIpLiteral("test.example"),
                "An invalid IPv4 address or a domain must be treated as a hostname");
        require(ProxyEndpoint.canUseAutomaticDoh("proxy.example.com.")
                && !ProxyEndpoint.canUseAutomaticDoh("gateway.local.")
                && !ProxyEndpoint.canUseAutomaticDoh("gateway.home.arpa")
                && !ProxyEndpoint.canUseAutomaticDoh("gateway"), "Local names must not be sent to automatic public DNS");
        require(Arrays.equals(ProxyDns.AUTO.attempts(true, true),
                new ProxyDns[]{ProxyDns.SYSTEM, ProxyDns.CLOUDFLARE, ProxyDns.GOOGLE}), "Resolver order");
        require(Arrays.equals(ProxyDns.AUTO.attempts(true, false), new ProxyDns[]{ProxyDns.SYSTEM}), "Preflight disabled");
        require(Arrays.equals(ProxyDns.AUTO.attempts(true, true, ProxyDns.GOOGLE),
                new ProxyDns[]{ProxyDns.GOOGLE, ProxyDns.SYSTEM, ProxyDns.CLOUDFLARE}), "Known working resolver first");
        require(Arrays.equals(ProxyDns.CLOUDFLARE.attempts(true, true, ProxyDns.GOOGLE),
                new ProxyDns[]{ProxyDns.CLOUDFLARE}), "Explicit resolver retained");
        require(Arrays.equals(ProxyDns.GOOGLE.attempts(false, true), new ProxyDns[]{ProxyDns.SYSTEM}), "Literal override");
        require(ProxyDns.retryable("dns_failed") && ProxyDns.retryable("probe_timeout")
                && ProxyDns.retryable("connection_failed") && !ProxyDns.retryable("timeout")
                && !ProxyDns.retryable("auth_failed") && !ProxyDns.retryable("tls_failed"),
                "Fallback must not hide upstream errors or retry an uncertain mutation");
        require("verified_google".equals(ProxyDns.GOOGLE.identifySuccess("verified"))
                && "downloaded_cloudflare".equals(ProxyDns.CLOUDFLARE.identifySuccess("downloaded"))
                && "routed".equals(ProxyDns.GOOGLE.identifySuccess("routed")), "Resolver result must reflect verification");
    }

    private static void check(String text, String scheme, String host, int port, String user, String password) {
        ProxyEndpoint endpoint = ProxyEndpoint.parse(text);
        require(endpoint != null && endpoint.scheme().equals(scheme) && endpoint.host().equals(host)
                && endpoint.port() == port && endpoint.user().equals(user) && endpoint.password().equals(password),
                "Unexpected parsed fields");
        if (!password.isEmpty()) require(!endpoint.toString().contains(password), "String conversion exposed the password");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
