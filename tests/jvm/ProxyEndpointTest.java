package com.gushu.longvc;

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
